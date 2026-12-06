package com.ultracam.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Live Photo = обычное фото + короткий видеоклип (≈1.5 с ДО и ≈1.5 с ПОСЛЕ нажатия).
 * Хранится как «Motion Photo» (формат Google): JPEG, к концу которого приклеен mp4,
 * а в XMP-метаданных JPEG записано, где начинается видео. Такие файлы понимают
 * Google Фото, Samsung Gallery и другие галереи, а UltraCam проигрывает их сам.
 */
object LiveCfg {
    const val BEFORE_NS = 1_500_000_000L
    const val AFTER_NS = 1_500_000_000L
    const val MIN_GAP_NS = 66_000_000L        // не чаще ~15 кадров/с — легко для бюджетного железа
    const val KEEP_NS = BEFORE_NS + 400_000_000L
    const val MAX_FRAMES = 90
    const val LONG_SIDE = 960                  // длинная сторона клипа
}

/** Кольцевой буфер кадров из ImageAnalysis: хранит последние ~2 с как маленькие JPEG. */
class LiveBuffer : ImageAnalysis.Analyzer {

    class Frame(val tNs: Long, val jpeg: ByteArray)

    private val frames = ArrayList<Frame>()
    private var pinFrom = 0L
    private var pinTo = 0L
    private var lastNs = 0L

    @Volatile
    var active = true

    @Synchronized
    fun clear() {
        frames.clear()
        pinFrom = 0L
        pinTo = 0L
    }

    override fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtimeNanos()
            if (!active || now - lastNs < LiveCfg.MIN_GAP_NS) return
            lastNs = now
            var bmp = image.toBitmap()
            val rot = image.imageInfo.rotationDegrees
            if (rot != 0) {
                val m = Matrix()
                m.postRotate(rot.toFloat())
                val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (r !== bmp) bmp.recycle()
                bmp = r
            }
            val bos = ByteArrayOutputStream(96 * 1024)
            bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos)
            bmp.recycle()
            push(Frame(now, bos.toByteArray()))
        } catch (_: Throwable) {
        } finally {
            image.close()
        }
    }

    @Synchronized
    private fun push(f: Frame) {
        if (pinFrom > 0L && f.tNs > pinTo) return     // после окна клипа кадры не нужны
        frames.add(f)
        val keepFrom = if (pinFrom > 0L) pinFrom else f.tNs - LiveCfg.KEEP_NS
        while (frames.isNotEmpty() && frames[0].tNs < keepFrom) frames.removeAt(0)
        while (frames.size > LiveCfg.MAX_FRAMES + 20) frames.removeAt(0)
    }

    /** Нажали затвор: закрепляем кадры «до» и начинаем копить «после». */
    @Synchronized
    fun pin(tShutter: Long) {
        pinFrom = tShutter - LiveCfg.BEFORE_NS
        pinTo = tShutter + LiveCfg.AFTER_NS
    }

    @Synchronized
    fun unpin() {
        pinFrom = 0L
        pinTo = 0L
    }

    /** Ждёт, пока наберётся «после», и отдаёт кадры клипа [t−1.5 с .. t+1.5 с]. */
    suspend fun awaitClip(tShutter: Long): List<Frame> {
        val waitMs = (tShutter + LiveCfg.AFTER_NS - SystemClock.elapsedRealtimeNanos()) / 1_000_000L
        if (waitMs > 0) delay(waitMs + 100)
        return takeClip(tShutter)
    }

    @Synchronized
    private fun takeClip(t: Long): List<Frame> {
        val from = t - LiveCfg.BEFORE_NS
        val to = t + LiveCfg.AFTER_NS
        val l = ArrayList<Frame>()
        for (f in frames) if (f.tNs in from..to) l.add(f)
        unpin()
        while (l.size > LiveCfg.MAX_FRAMES) l.removeAt(l.size / 2)   // слишком много — прореживаем середину
        return l
    }
}

/** Кодирует кадры в H.264 mp4 (в фоне, один кадр за раз: память почти не растёт). */
object LiveEncoder {

    private fun round16(v: Int): Int = max(16, (v / 16) * 16)

    /**
     * @param aspect  соотношение сторон итогового фото (0 — не обрезалось)
     * @param sw      программный зум фото (кроп по центру)
     * @param mirror  селфи-камера: фото зеркалится, и клип тоже
     */
    fun encode(frames: List<LiveBuffer.Frame>, aspect: Float, sw: Float, mirror: Boolean, out: File): Boolean {
        if (frames.size < 8) return false
        val first = BitmapFactory.decodeByteArray(frames[0].jpeg, 0, frames[0].jpeg.size) ?: return false
        val sw0 = first.width
        val sh0 = first.height
        first.recycle()

        // область кадра, которая попала в фото
        var cw = sw0.toFloat()
        var ch = sh0.toFloat()
        if (aspect > 0f) {
            if (cw / ch > aspect) cw = ch * aspect else ch = cw / aspect
        }
        val z = max(1f, sw)
        cw /= z
        ch /= z
        val left = ((sw0 - cw) / 2f).roundToInt().coerceIn(0, sw0 - 2)
        val top = ((sh0 - ch) / 2f).roundToInt().coerceIn(0, sh0 - 2)
        val cropRect = Rect(
            left, top,
            minOf(sw0, left + max(2, cw.roundToInt())),
            minOf(sh0, top + max(2, ch.roundToInt()))
        )

        val ar = cropRect.width().toFloat() / cropRect.height()
        val ow: Int
        val oh: Int
        if (ar <= 1f) {
            oh = round16(LiveCfg.LONG_SIDE)
            ow = round16((LiveCfg.LONG_SIDE * ar).roundToInt())
        } else {
            ow = round16(LiveCfg.LONG_SIDE)
            oh = round16((LiveCfg.LONG_SIDE / ar).roundToInt())
        }

        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxStarted = false
        val outBmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBmp)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val dst = Rect(0, 0, ow, oh)
        val px = IntArray(ow * oh)
        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ow, oh)
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, (ow * oh * 8).coerceAtMost(8_000_000))
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 15)
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val info = MediaCodec.BufferInfo()
            val t0 = frames[0].tNs
            var track = -1
            var idx = 0
            var inputDone = false
            var outputDone = false
            var guard = 0
            while (!outputDone) {
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        if (idx < frames.size) {
                            val f = frames[idx]
                            val src = BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.size)
                            if (src != null && src.width == sw0 && src.height == sh0) {
                                canvas.save()
                                if (mirror) canvas.scale(-1f, 1f, ow / 2f, oh / 2f)
                                canvas.drawBitmap(src, cropRect, dst, paint)
                                canvas.restore()
                            }
                            src?.recycle()
                            outBmp.getPixels(px, 0, ow, 0, 0, ow, oh)
                            val img = codec.getInputImage(ii) ?: throw IllegalStateException("нет входного Image")
                            fillImage(img, px, ow, oh)
                            val pts = (f.tNs - t0) / 1000L
                            codec.queueInputBuffer(ii, 0, ow * oh * 3 / 2, pts, 0)
                            idx++
                        } else {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxStarted = true
                } else if (oi >= 0) {
                    val buf = codec.getOutputBuffer(oi)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && muxStarted && buf != null) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(track, buf, info)
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    guard = 0
                } else {
                    // кодек ничего не выдал: не крутимся вечно
                    if (inputDone && ++guard > 300) throw IllegalStateException("кодек завис")
                }
            }
            return muxStarted
        } catch (e: Throwable) {
            return false
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { if (muxStarted) muxer?.stop() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            outBmp.recycle()
        }
    }

    /** ARGB → YUV420 прямо в плоскости Image кодека (учитывает rowStride / pixelStride). */
    private fun fillImage(img: Image, px: IntArray, w: Int, h: Int) {
        val yP = img.planes[0]
        val uP = img.planes[1]
        val vP = img.planes[2]
        val yB = yP.buffer
        val uB = uP.buffer
        val vB = vP.buffer
        val yRs = yP.rowStride
        val yPs = yP.pixelStride
        val uRs = uP.rowStride
        val uPs = uP.pixelStride
        val vRs = vP.rowStride
        val vPs = vP.pixelStride
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p00 = px[y * w + x]
                val p01 = px[y * w + x + 1]
                val p10 = px[(y + 1) * w + x]
                val p11 = px[(y + 1) * w + x + 1]
                yB.put(y * yRs + x * yPs, yOf(p00))
                yB.put(y * yRs + (x + 1) * yPs, yOf(p01))
                yB.put((y + 1) * yRs + x * yPs, yOf(p10))
                yB.put((y + 1) * yRs + (x + 1) * yPs, yOf(p11))
                val r = (((p00 shr 16) and 0xFF) + ((p01 shr 16) and 0xFF) + ((p10 shr 16) and 0xFF) + ((p11 shr 16) and 0xFF)) shr 2
                val g = (((p00 shr 8) and 0xFF) + ((p01 shr 8) and 0xFF) + ((p10 shr 8) and 0xFF) + ((p11 shr 8) and 0xFF)) shr 2
                val b = ((p00 and 0xFF) + (p01 and 0xFF) + (p10 and 0xFF) + (p11 and 0xFF)) shr 2
                val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
                val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
                uB.put((y / 2) * uRs + (x / 2) * uPs, u.toByte())
                vB.put((y / 2) * vRs + (x / 2) * vPs, v.toByte())
                x += 2
            }
            y += 2
        }
    }

    private fun yOf(p: Int): Byte {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        return ((((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)).toByte()
    }
}

/** Склейка JPEG + mp4 в Motion Photo и обратное извлечение видео. */
object MotionPhoto {

    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"

    private fun xmp(videoLen: Int, stillUs: Long): String =
        "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n" +
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"UltraCam\">\n" +
            " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n" +
            "  <rdf:Description rdf:about=\"\"\n" +
            "    xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n" +
            "    xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n" +
            "    xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n" +
            "    GCamera:MotionPhoto=\"1\"\n" +
            "    GCamera:MotionPhotoVersion=\"1\"\n" +
            "    GCamera:MotionPhotoPresentationTimestampUs=\"$stillUs\"\n" +
            "    GCamera:MicroVideo=\"1\"\n" +
            "    GCamera:MicroVideoVersion=\"1\"\n" +
            "    GCamera:MicroVideoOffset=\"$videoLen\"\n" +
            "    GCamera:MicroVideoPresentationTimestampUs=\"$stillUs\">\n" +
            "   <Container:Directory>\n" +
            "    <rdf:Seq>\n" +
            "     <rdf:li rdf:parseType=\"Resource\">\n" +
            "      <Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\" Item:Length=\"0\" Item:Padding=\"0\"/>\n" +
            "     </rdf:li>\n" +
            "     <rdf:li rdf:parseType=\"Resource\">\n" +
            "      <Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" Item:Length=\"$videoLen\" Item:Padding=\"0\"/>\n" +
            "     </rdf:li>\n" +
            "    </rdf:Seq>\n" +
            "   </Container:Directory>\n" +
            "  </rdf:Description>\n" +
            " </rdf:RDF>\n" +
            "</x:xmpmeta>\n" +
            "<?xpacket end=\"w\"?>"

    /** Вставляет XMP после EXIF/APPn-сегментов и приклеивает mp4 в конец файла. null — не JPEG. */
    fun pack(jpeg: ByteArray, mp4: ByteArray, stillUs: Long): ByteArray? {
        if (jpeg.size < 4 || (jpeg[0].toInt() and 0xFF) != 0xFF || (jpeg[1].toInt() and 0xFF) != 0xD8) return null
        var pos = 2
        while (pos + 4 <= jpeg.size && (jpeg[pos].toInt() and 0xFF) == 0xFF) {
            val mk = jpeg[pos + 1].toInt() and 0xFF
            if (mk < 0xE0 || mk > 0xEF) break
            val len = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            pos += 2 + len
        }
        if (pos > jpeg.size) return null
        val payload = (XMP_HEADER + xmp(mp4.size, stillUs)).toByteArray(Charsets.UTF_8)
        if (payload.size + 2 > 65535) return null
        val seg = payload.size + 2
        val bos = ByteArrayOutputStream(jpeg.size + mp4.size + payload.size + 8)
        bos.write(jpeg, 0, pos)
        bos.write(0xFF)
        bos.write(0xE1)
        bos.write((seg shr 8) and 0xFF)
        bos.write(seg and 0xFF)
        bos.write(payload)
        bos.write(jpeg, pos, jpeg.size - pos)
        bos.write(mp4)
        return bos.toByteArray()
    }

    /** Есть ли в начале файла метки Motion Photo (читаем только первые 128 КБ). */
    fun isMotion(head: ByteArray, len: Int): Boolean {
        val s = String(head, 0, len, Charsets.ISO_8859_1)
        return s.contains("MicroVideoOffset") || s.contains("MotionPhoto=\"1\"") || s.contains("Item:Semantic=\"MotionPhoto\"")
    }

    /** Достаёт mp4 из целого файла Motion Photo; null — видео нет. */
    fun extractVideo(file: ByteArray): ByteArray? {
        val head = String(file, 0, minOf(file.size, 131072), Charsets.ISO_8859_1)
        var offset = -1
        val m1 = Regex("MicroVideoOffset=\"(\\d+)\"").find(head)
        if (m1 != null) offset = m1.groupValues[1].toIntOrNull() ?: -1
        if (offset <= 0) {
            val m2 = Regex("Item:Semantic=\"MotionPhoto\"[^>]*?Item:Length=\"(\\d+)\"").find(head)
            if (m2 != null) offset = m2.groupValues[1].toIntOrNull() ?: -1
        }
        if (offset <= 0 || offset >= file.size) return null
        val start = file.size - offset
        // у mp4 на байтах 4..7 стоит "ftyp"
        if (start + 8 > file.size) return null
        val ok = file[start + 4] == 'f'.code.toByte() && file[start + 5] == 't'.code.toByte() &&
            file[start + 6] == 'y'.code.toByte() && file[start + 7] == 'p'.code.toByte()
        if (!ok) return null
        return file.copyOfRange(start, file.size)
    }
}
