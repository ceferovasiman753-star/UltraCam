package com.ultracam.app

import android.graphics.Bitmap
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Как яркость пикселя 0..255 превращается в число для модели: real = p * a + b. */
class ValueMap(val name: String, val a: Float, val b: Float) {
    companion object {
        val R01 = ValueMap("0–1", 1f / 255f, 0f)
        val R255 = ValueMap("0–255", 1f, 0f)
        val RM11 = ValueMap("−1…1", 2f / 255f, -1f)
        val ALL = listOf(R01, R255, RM11)
    }
}

/**
 * ИИ-плагин: любая .tflite модель суперразрешения (ESRGAN / Real-ESRGAN и т.п.)
 * с ФИКСИРОВАННЫМ входом [1, H, W, 3] (float32 или uint8) и выходом [1, H*k, W*k, 3].
 * Картинка режется на тайлы с перекрытием, каждый тайл гоняется через модель, потом всё склеивается.
 *
 * 2.3: диапазон входа/выхода (0–1, 0–255, −1…1) подбирается САМ на тестовой картинке,
 * uint8-модели переводятся через их параметры квантования, округление вместо отбрасывания.
 */
class TfliteUpscaler private constructor(
    private val itp: Interpreter,
    private val tileW: Int,
    private val tileH: Int,
    val scale: Int,
    private val inType: DataType,
    private val outType: DataType,
    private val inQ: FloatArray,
    private val outQ: FloatArray,
    private var inMap: ValueMap,
    private var outMap: ValueMap
) {
    /** Сообщение после проверки модели (пусто — всё хорошо). */
    var note: String = ""
        private set

    /** Ошибка проверки на тестовой картинке (среднеквадратичная, в уровнях 0..255). */
    var calibError: Float = -1f
        private set

    val description: String
        get() = "×$scale, тайл ${tileW}×$tileH, вход ${inMap.name}" + (if (note.isNotEmpty()) " ($note)" else "")

    private val inBuf: ByteBuffer = ByteBuffer
        .allocateDirect(tileW * tileH * 3 * (if (inType == DataType.FLOAT32) 4 else 1))
        .order(ByteOrder.nativeOrder())
    private val outBuf: ByteBuffer = ByteBuffer
        .allocateDirect(tileW * scale * tileH * scale * 3 * (if (outType == DataType.FLOAT32) 4 else 1))
        .order(ByteOrder.nativeOrder())
    private val inF = inBuf.asFloatBuffer()
    private val outF = outBuf.asFloatBuffer()

    fun close() {
        try { itp.close() } catch (_: Throwable) {}
    }

    // ---------------------------------------------------------------
    // перевод пикселей <-> числа модели
    // ---------------------------------------------------------------
    private fun encodeByte(p: Int, m: ValueMap): Byte {
        if (inQ[0] <= 0f) return p.toByte()          // нет параметров квантования — сырые байты
        val real = p * m.a + m.b
        return (real / inQ[0] + inQ[1]).roundToInt().coerceIn(0, 255).toByte()
    }

    private fun fillInput(px: IntArray, m: ValueMap) {
        val n = tileW * tileH
        var k = 0
        if (inType == DataType.FLOAT32) {
            for (i in 0 until n) {
                val p = px[i]
                inF.put(k++, ((p shr 16) and 0xFF) * m.a + m.b)
                inF.put(k++, ((p shr 8) and 0xFF) * m.a + m.b)
                inF.put(k++, (p and 0xFF) * m.a + m.b)
            }
        } else {
            for (i in 0 until n) {
                val p = px[i]
                inBuf.put(k++, encodeByte((p shr 16) and 0xFF, m))
                inBuf.put(k++, encodeByte((p shr 8) and 0xFF, m))
                inBuf.put(k++, encodeByte(p and 0xFF, m))
            }
        }
    }

    private fun run() {
        inBuf.rewind()
        outBuf.rewind()
        itp.run(inBuf, outBuf)
    }

    /** Число выхода с индексом i → яркость 0..255. */
    private fun decode(i: Int, m: ValueMap): Int {
        if (outType != DataType.FLOAT32 && outQ[0] <= 0f) return outBuf.get(i).toInt() and 0xFF
        val real = if (outType == DataType.FLOAT32) outF.get(i)
        else ((outBuf.get(i).toInt() and 0xFF) - outQ[1]) * outQ[0]
        val v = (real - m.b) / m.a
        return if (v.isNaN()) 0 else v.roundToInt().coerceIn(0, 255)
    }

    // ---------------------------------------------------------------
    // самопроверка: подбираем диапазон так, чтобы выход, уменьшенный обратно, совпал со входом
    // ---------------------------------------------------------------
    private fun makeTestPatch(w: Int, h: Int): IntArray {
        val px = IntArray(w * h)
        var seed = 7
        for (y in 0 until h) {
            for (x in 0 until w) {
                val fx = x.toFloat() / w
                val fy = y.toFloat() / h
                var r = 50f + 160f * fx
                var g = 50f + 160f * fy
                var b = 200f - 140f * (fx + fy) / 2f
                val dx = fx - 0.5f
                val dy = fy - 0.5f
                if (dx * dx + dy * dy < 0.04f) { r = 225f; g = 190f; b = 70f }
                if (fx > 0.10f && fx < 0.30f && fy > 0.60f && fy < 0.85f) { r = 40f; g = 45f; b = 60f }
                seed = seed * 1664525 + 1013904223
                val nz = ((seed ushr 24) - 128) / 128f * 5f
                val rr = (r + nz).roundToInt().coerceIn(0, 255)
                val gg = (g + nz).roundToInt().coerceIn(0, 255)
                val bb = (b + nz).roundToInt().coerceIn(0, 255)
                px[y * w + x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
        }
        return px
    }

    private fun downscaleError(test: IntArray, om: ValueMap): Float {
        val outW = tileW * scale
        val margin = max(2, min(tileW, tileH) / 8)
        val k = scale * scale
        var se = 0.0
        var cnt = 0
        for (y in margin until tileH - margin) {
            for (x in margin until tileW - margin) {
                var r = 0
                var g = 0
                var b = 0
                for (dy in 0 until scale) {
                    for (dx in 0 until scale) {
                        val o = ((y * scale + dy) * outW + x * scale + dx) * 3
                        r += decode(o, om)
                        g += decode(o + 1, om)
                        b += decode(o + 2, om)
                    }
                }
                val p = test[y * tileW + x]
                val er = r.toFloat() / k - ((p shr 16) and 0xFF)
                val eg = g.toFloat() / k - ((p shr 8) and 0xFF)
                val eb = b.toFloat() / k - (p and 0xFF)
                se += er * er + eg * eg + eb * eb
                cnt += 3
            }
        }
        return if (cnt == 0) Float.MAX_VALUE else sqrt(se / cnt).toFloat()
    }

    private fun calibrate() {
        val test = makeTestPatch(tileW, tileH)
        var bestErr = Float.MAX_VALUE
        var bestIn = inMap
        var bestOut = outMap
        for (im in ValueMap.ALL) {
            fillInput(test, im)
            run()
            for (om in ValueMap.ALL) {
                val e = downscaleError(test, om)
                if (e < bestErr) {
                    bestErr = e
                    bestIn = im
                    bestOut = om
                }
            }
            if (bestErr < 8f) break
        }
        inMap = bestIn
        outMap = bestOut
        calibError = bestErr
        note = when {
            bestErr > 30f -> "⚠ модель искажает цвета, возможно это не апскейлер"
            bestIn !== bestOut -> "вход ${bestIn.name}, выход ${bestOut.name}"
            else -> "авто"
        }
    }

    fun setManualNote() {
        note = "вручную"
    }

    // ---------------------------------------------------------------
    // сам апскейл
    // ---------------------------------------------------------------
    @Synchronized
    fun upscale(src: Bitmap, progress: (Int) -> Unit): Bitmap {
        val w = src.width
        val h = src.height
        val srcPx = IntArray(w * h)
        src.getPixels(srcPx, 0, w, 0, 0, w, h)
        val out = Bitmap.createBitmap(w * scale, h * scale, Bitmap.Config.ARGB_8888)

        val pad = max(2, min(tileW, tileH) / 8)
        val stepX = tileW - 2 * pad
        val stepY = tileH - 2 * pad
        val outW = tileW * scale
        val tilePx = IntArray(tileW * tileH)

        val total = ((w + stepX - 1) / stepX) * ((h + stepY - 1) / stepY)
        var done = 0
        var y0 = 0
        while (y0 < h) {
            var x0 = 0
            while (x0 < w) {
                for (ty in 0 until tileH) {
                    val sy = (y0 - pad + ty).coerceIn(0, h - 1)
                    for (tx in 0 until tileW) {
                        val sx = (x0 - pad + tx).coerceIn(0, w - 1)
                        tilePx[ty * tileW + tx] = srcPx[sy * w + sx]
                    }
                }
                fillInput(tilePx, inMap)
                run()

                val bw = min(stepX, w - x0)
                val bh = min(stepY, h - y0)
                val ow = bw * scale
                val oh = bh * scale
                val block = IntArray(ow * oh)
                for (oy in 0 until oh) {
                    val ty = pad * scale + oy
                    for (ox in 0 until ow) {
                        val tx = pad * scale + ox
                        val o = (ty * outW + tx) * 3
                        val r = decode(o, outMap)
                        val g = decode(o + 1, outMap)
                        val b = decode(o + 2, outMap)
                        block[oy * ow + ox] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                out.setPixels(block, 0, ow, x0 * scale, y0 * scale, ow, oh)
                done++
                progress(done * 100 / total)
                x0 += stepX
            }
            y0 += stepY
        }
        return out
    }

    companion object {
        /**
         * @param rangeMode 0 — авто (подбирается на тестовой картинке), 1 — 0–1, 2 — 0–255, 3 — −1…1
         * @param calibrate false — только проверить, что модель подходит (без прогона)
         * Возвращает (модель или null, сообщение).
         */
        fun load(file: File, rangeMode: Int, calibrate: Boolean = true): Pair<TfliteUpscaler?, String> {
            var itp: Interpreter? = null
            try {
                itp = Interpreter(file, Interpreter.Options().apply { setNumThreads(4) })
                val si = itp.getInputTensor(0).shape()
                val so = itp.getOutputTensor(0).shape()
                val inType = itp.getInputTensor(0).dataType()
                val outType = itp.getOutputTensor(0).dataType()
                fun okType(t: DataType) = t == DataType.FLOAT32 || t == DataType.UINT8

                if (si.size != 4 || so.size != 4 || si[3] != 3 || so[3] != 3 ||
                    si[1] <= 0 || si[2] <= 0 || !okType(inType) || !okType(outType)
                ) {
                    itp.close()
                    return Pair(null, "Модель не подходит: нужен вход [1,H,W,3] фиксированного размера")
                }
                val sc = so[1] / si[1]
                if (sc < 2 || so[2] / si[2] != sc) {
                    itp.close()
                    return Pair(null, "Модель не увеличивает картинку (нужен масштаб ×2 и больше)")
                }
                val iq = itp.getInputTensor(0).quantizationParams()
                val oq = itp.getOutputTensor(0).quantizationParams()
                val m0 = when (rangeMode) {
                    2 -> ValueMap.R255
                    3 -> ValueMap.RM11
                    else -> ValueMap.R01
                }
                val up = TfliteUpscaler(
                    itp, si[2], si[1], sc, inType, outType,
                    floatArrayOf(iq.scale, iq.zeroPoint.toFloat()),
                    floatArrayOf(oq.scale, oq.zeroPoint.toFloat()),
                    m0, m0
                )
                if (rangeMode == 0) {
                    if (calibrate) up.calibrate()
                } else {
                    up.setManualNote()
                }
                return Pair(up, "OK")
            } catch (e: Throwable) {
                try { itp?.close() } catch (_: Throwable) {}
                return Pair(null, "Ошибка загрузки модели: ${e.message}")
            }
        }
    }
}
