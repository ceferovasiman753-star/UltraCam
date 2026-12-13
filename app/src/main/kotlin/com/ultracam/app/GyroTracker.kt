package com.ultracam.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Кватернионы (w, x, y, z) — без выделения памяти: результат пишется в массив-приёмник. */
object Quat {
    fun mul(a: DoubleArray, b: DoubleArray, o: DoubleArray) {
        val w = a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3]
        val x = a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2]
        val y = a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1]
        val z = a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0]
        o[0] = w; o[1] = x; o[2] = y; o[3] = z
    }

    fun conj(a: DoubleArray, o: DoubleArray) {
        o[0] = a[0]; o[1] = -a[1]; o[2] = -a[2]; o[3] = -a[3]
    }

    fun normalize(q: DoubleArray) {
        val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (n < 1e-12) { q[0] = 1.0; q[1] = 0.0; q[2] = 0.0; q[3] = 0.0; return }
        q[0] /= n; q[1] /= n; q[2] /= n; q[3] /= n
    }

    /** Вектор поворота (рад) → кватернион. */
    fun exp(vx: Double, vy: Double, vz: Double, o: DoubleArray) {
        val th = sqrt(vx * vx + vy * vy + vz * vz)
        if (th < 1e-12) {
            o[0] = 1.0; o[1] = vx / 2; o[2] = vy / 2; o[3] = vz / 2
        } else {
            val s = sin(th / 2) / th
            o[0] = cos(th / 2); o[1] = vx * s; o[2] = vy * s; o[3] = vz * s
        }
    }

    /** Кватернион → вектор поворота (кратчайший). */
    fun log(q: DoubleArray, o: DoubleArray) {
        var w = q[0]; var x = q[1]; var y = q[2]; var z = q[3]
        if (w < 0) { w = -w; x = -x; y = -y; z = -z }
        val n = sqrt(x * x + y * y + z * z)
        if (n < 1e-12) {
            o[0] = 2 * x; o[1] = 2 * y; o[2] = 2 * z
        } else {
            val k = 2 * atan2(n, w) / n
            o[0] = x * k; o[1] = y * k; o[2] = z * k
        }
    }

    /** Матрица поворота 3×3 по строкам: m[r*3+c]. */
    fun toMat(q: DoubleArray, m: DoubleArray) {
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        m[0] = 1 - 2 * (y * y + z * z); m[1] = 2 * (x * y - w * z); m[2] = 2 * (x * z + w * y)
        m[3] = 2 * (x * y + w * z); m[4] = 1 - 2 * (x * x + z * z); m[5] = 2 * (y * z - w * x)
        m[6] = 2 * (x * z - w * y); m[7] = 2 * (y * z + w * x); m[8] = 1 - 2 * (x * x + y * y)
    }
}

/**
 * Ориентация телефона по гироскопу + акселерометру (магнитометр НЕ нужен — он сбивается от металла и чехла).
 *
 *  • Гироскоп (200 Гц) вращает кватернион q (устройство → мир). Акселерометр лишь мягко подтягивает
 *    «вверх» (комплементарный фильтр Махони): крен и тангаж не уплывают, а рывки руки не портят угол,
 *    потому что при ускорении |a| ≠ g доверие к акселерометру падает.
 *  • Виртуальная («стабильная») камера v: вращается с отфильтрованной угловой скоростью (каскад из двух
 *    фильтров низких частот) — это и есть «намерение оператора»: медленные панорамы проходят, дрожь рук
 *    и шаги (> ~1 Гц) срезаются. Мягкая пружина тянет v к реальной камере, чтобы поправка не росла.
 *  • Все отсчёты хранятся с временем датчика: кадр камеры сопоставляется с ориентацией точно по timestamp.
 */
class GyroTracker(ctx: Context) : SensorEventListener {

    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accel: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    val hasGyro: Boolean get() = gyro != null
    val hasAccel: Boolean get() = accel != null

    /** true — есть первая оценка ориентации. */
    @Volatile var ready = false
        private set

    /** Модуль угловой скорости, рад/с (сглаженный). */
    @Volatile var omega = 0f
        private set

    /** Крен кадра относительно ближайшей «ровной» ориентации, градусы (−45..45). */
    @Volatile private var rollNow = 0f

    /** Сила стабилизации 0..1: 0 — картинка охотно следует за рукой, 1 — максимально плавно. */
    @Volatile var strength = 0.7f

    private var thread: HandlerThread? = null

    // --- состояние фильтра (трогается только потоком датчиков) ---
    private val qc = doubleArrayOf(1.0, 0.0, 0.0, 0.0)   // реальная ориентация, устройство → мир
    private val qv = doubleArrayOf(1.0, 0.0, 0.0, 0.0)   // виртуальная (стабильная) камера
    private val wl1 = DoubleArray(3)
    private val wl2 = DoubleArray(3)
    private val integ = DoubleArray(3)
    private val tA = DoubleArray(4)
    private val tB = DoubleArray(4)
    private val tC = DoubleArray(3)
    private var afx = 0.0
    private var afy = 0.0
    private var afz = 0.0
    private var lastAccT = 0L
    private var accReady = false
    private var inited = false
    private var lastT = 0L

    // --- история для сопоставления с кадрами ---
    private val hT = LongArray(HIST)
    private val hQ = DoubleArray(HIST * 8)
    private var hHead = 0
    private var hCount = 0

    @Synchronized
    fun start() {
        if (thread != null) return
        val th = HandlerThread("ultracam-gyro")
        th.start()
        thread = th
        val h = Handler(th.looper)
        inited = false
        accReady = false
        ready = false
        synchronized(this) { hHead = 0; hCount = 0 }
        accel?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, h) }
        // 5000 мкс = 200 Гц: быстрее без спец. разрешения Android 12+ нельзя
        gyro?.let { sm.registerListener(this, it, 5000, h) }
    }

    @Synchronized
    fun stop() {
        try { sm.unregisterListener(this) } catch (_: Throwable) {}
        thread?.quitSafely()
        thread = null
        ready = false
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) onAccel(e) else if (e.sensor.type == Sensor.TYPE_GYROSCOPE) onGyro(e)
    }

    private fun onAccel(e: SensorEvent) {
        val x = e.values[0].toDouble()
        val y = e.values[1].toDouble()
        val z = e.values[2].toDouble()
        if (!accReady) {
            afx = x; afy = y; afz = z
            accReady = true
        } else {
            val dt = ((e.timestamp - lastAccT) * 1e-9).coerceIn(0.001, 0.2)
            val a = 1.0 - exp(-dt / 0.08)
            afx += (x - afx) * a
            afy += (y - afy) * a
            afz += (z - afz) * a
        }
        lastAccT = e.timestamp
    }

    private fun initFromGravity() {
        val n = sqrt(afx * afx + afy * afy + afz * afz)
        val ux = if (n > 1e-6) afx / n else 0.0
        val uy = if (n > 1e-6) afy / n else 0.0
        val uz = if (n > 1e-6) afz / n else 1.0
        // r переводит ось Z в направление «вверх» в системе устройства; q = r⁻¹
        val ax = -uy
        val ay = ux
        val len = sqrt(ax * ax + ay * ay)
        if (len < 1e-9) {
            if (uz > 0) { tA[0] = 1.0; tA[1] = 0.0; tA[2] = 0.0; tA[3] = 0.0 }
            else { tA[0] = 0.0; tA[1] = 1.0; tA[2] = 0.0; tA[3] = 0.0 }
        } else {
            val ang = acos(uz.coerceIn(-1.0, 1.0))
            Quat.exp(ax / len * ang, ay / len * ang, 0.0, tA)
        }
        Quat.conj(tA, qc)
        qv[0] = qc[0]; qv[1] = qc[1]; qv[2] = qc[2]; qv[3] = qc[3]
        wl1.fill(0.0); wl2.fill(0.0); integ.fill(0.0)
    }

    private fun onGyro(e: SensorEvent) {
        val t = e.timestamp
        if (!accReady) return
        if (!inited) {
            initFromGravity()
            lastT = t
            inited = true
            ready = true
            push(t)
            return
        }
        val dt = (t - lastT) * 1e-9
        lastT = t
        if (dt <= 0.0 || dt > 0.2) {          // провал в данных — просто перепривязываемся
            push(t)
            return
        }
        val wx = e.values[0].toDouble()
        val wy = e.values[1].toDouble()
        val wz = e.values[2].toDouble()
        val wm = sqrt(wx * wx + wy * wy + wz * wz)
        omega += ((wm - omega) * (1.0 - exp(-dt / 0.03))).toFloat()

        // ---- 1. комплементарный фильтр (Махони): подтягиваем «вверх» к акселерометру ----
        val ux = 2 * (qc[1] * qc[3] - qc[0] * qc[2])
        val uy = 2 * (qc[2] * qc[3] + qc[0] * qc[1])
        val uz = 1 - 2 * (qc[1] * qc[1] + qc[2] * qc[2])
        val an = sqrt(afx * afx + afy * afy + afz * afz)
        var cx = wx
        var cy = wy
        var cz = wz
        if (an > 1.0) {
            val nx = afx / an
            val ny = afy / an
            val nz = afz / an
            val ex = ny * uz - nz * uy
            val ey = nz * ux - nx * uz
            val ez = nx * uy - ny * ux
            // при рывках |a| уходит от g — акселерометру не верим
            val trust = (1.0 - abs(an - 9.81) / 3.0).coerceIn(0.0, 1.0)
            integ[0] = (integ[0] + KI * trust * ex * dt).coerceIn(-0.05, 0.05)
            integ[1] = (integ[1] + KI * trust * ey * dt).coerceIn(-0.05, 0.05)
            integ[2] = (integ[2] + KI * trust * ez * dt).coerceIn(-0.05, 0.05)
            cx += KP * trust * ex + integ[0]
            cy += KP * trust * ey + integ[1]
            cz += KP * trust * ez + integ[2]
        }
        Quat.exp(cx * dt, cy * dt, cz * dt, tA)
        Quat.mul(qc, tA, tB)
        qc[0] = tB[0]; qc[1] = tB[1]; qc[2] = tB[2]; qc[3] = tB[3]
        Quat.normalize(qc)

        // ---- 2. виртуальная камера ----
        val fc = FC_MAX - (FC_MAX - FC_MIN) * strength.coerceIn(0f, 1f)
        val a1 = 1.0 - exp(-dt * 2.0 * Math.PI * fc)
        wl1[0] += (wx - wl1[0]) * a1; wl1[1] += (wy - wl1[1]) * a1; wl1[2] += (wz - wl1[2]) * a1
        wl2[0] += (wl1[0] - wl2[0]) * a1; wl2[1] += (wl1[1] - wl2[1]) * a1; wl2[2] += (wl1[2] - wl2[2]) * a1

        Quat.conj(qv, tA)
        Quat.mul(tA, qc, tB)                    // dq = v⁻¹ · q
        Quat.log(tB, tC)
        val rn = sqrt(tC[0] * tC[0] + tC[1] * tC[1] + tC[2] * tC[2])
        val k = 1.0 / PULL_SEC + OVER_K * max(0.0, rn / R_LIMIT - 1.0)
        Quat.exp((wl2[0] + k * tC[0]) * dt, (wl2[1] + k * tC[1]) * dt, (wl2[2] + k * tC[2]) * dt, tA)
        Quat.mul(qv, tA, tB)
        qv[0] = tB[0]; qv[1] = tB[1]; qv[2] = tB[2]; qv[3] = tB[3]
        Quat.normalize(qv)

        // крен для UI / фото-горизонта
        val up = 2 * (qc[1] * qc[3] - qc[0] * qc[2])
        val vp = 2 * (qc[2] * qc[3] + qc[0] * qc[1])
        if (sqrt(up * up + vp * vp) < 0.3) {
            rollNow = 0f                          // телефон лежит экраном вверх/вниз — крен не определён
        } else {
            var r = Math.toDegrees(atan2(up, vp)) % 90.0
            if (r > 45.0) r -= 90.0
            if (r < -45.0) r += 90.0
            rollNow = r.toFloat()
        }
        push(t)
    }

    // ---------------------------------------------------------------
    // история
    // ---------------------------------------------------------------
    @Synchronized
    private fun push(t: Long) {
        val i = hHead
        hT[i] = t
        val o = i * 8
        hQ[o] = qc[0]; hQ[o + 1] = qc[1]; hQ[o + 2] = qc[2]; hQ[o + 3] = qc[3]
        hQ[o + 4] = qv[0]; hQ[o + 5] = qv[1]; hQ[o + 6] = qv[2]; hQ[o + 7] = qv[3]
        hHead = (hHead + 1) % HIST
        if (hCount < HIST) hCount++
    }

    private fun at(start: Int, k: Int): Int = (start + k) % HIST

    /**
     * Реальная (outC) и виртуальная (outV) ориентации в момент t (время датчика, нс), с интерполяцией.
     * false — данных ещё нет.
     */
    @Synchronized
    fun sample(t: Long, outC: DoubleArray, outV: DoubleArray): Boolean {
        if (hCount < 2) return false
        val start = if (hCount < HIST) 0 else hHead
        val first = at(start, 0)
        val last = at(start, hCount - 1)
        if (t >= hT[last]) { copyEntry(last, outC, outV); return true }
        if (t <= hT[first]) { copyEntry(first, outC, outV); return true }
        var lo = 0
        var hi = hCount - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (hT[at(start, mid)] <= t) lo = mid else hi = mid
        }
        val a = at(start, lo)
        val b = at(start, hi)
        val f = (t - hT[a]).toDouble() / max(1L, hT[b] - hT[a]).toDouble()
        nlerp(hQ, a * 8, b * 8, f, outC)
        nlerp(hQ, a * 8 + 4, b * 8 + 4, f, outV)
        return true
    }

    private fun copyEntry(i: Int, outC: DoubleArray, outV: DoubleArray) {
        val o = i * 8
        for (k in 0 until 4) { outC[k] = hQ[o + k]; outV[k] = hQ[o + 4 + k] }
    }

    private fun nlerp(arr: DoubleArray, oa: Int, ob: Int, f: Double, out: DoubleArray) {
        var dot = 0.0
        for (k in 0 until 4) dot += arr[oa + k] * arr[ob + k]
        val s = if (dot < 0) -1.0 else 1.0
        for (k in 0 until 4) out[k] = arr[oa + k] * (1 - f) + arr[ob + k] * s * f
        Quat.normalize(out)
    }

    private val sc0 = DoubleArray(4)
    private val sv0 = DoubleArray(4)
    private val sc1 = DoubleArray(4)
    private val sv1 = DoubleArray(4)
    private val sq = DoubleArray(4)

    /** Поворот устройства между моментами t0 и t1 (вектор поворота в системе устройства в t0, рад). */
    @Synchronized
    fun rotationBetween(t0: Long, t1: Long, out3: DoubleArray): Boolean {
        if (!sample(t0, sc0, sv0) || !sample(t1, sc1, sv1)) return false
        Quat.conj(sc0, sq)
        Quat.mul(sq, sc1, tB)
        Quat.log(tB, out3)
        return true
    }

    /** Крен относительно ближайшей ровной ориентации (−45..45°), положительный — по часовой стрелке. */
    fun rollDeg(): Float = rollNow

    companion object {
        private const val HIST = 600          // ≈3 с при 200 Гц

        /** Усиление подтяжки к акселерометру (рад/с на единицу ошибки) и интегральная часть. */
        private const val KP = 1.0
        private const val KI = 0.05

        /** Частота среза «намерения» (Гц) при strength = 0 и 1. Меньше — плавнее, но дольше «догоняет» панораму. */
        private const val FC_MAX = 1.5
        private const val FC_MIN = 0.5

        /** За сколько секунд виртуальная камера возвращается к реальной, когда рука замерла. */
        private const val PULL_SEC = 1.0

        /** Поправка шире этого угла (рад) ≈ запаса кропа: виртуальную камеру подтягиваем сильнее. */
        private const val R_LIMIT = 0.09
        private const val OVER_K = 6.0
    }
}
