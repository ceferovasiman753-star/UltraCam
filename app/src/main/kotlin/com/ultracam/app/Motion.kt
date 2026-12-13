package com.ultracam.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Датчики движения для интерфейса:
 *  - omega: насколько дрожит рука (рад/с) → «гиро-спуск» ждёт, пока рука замрёт
 *  - rollDeg: крен относительно ближайшей «ровной» ориентации → горизонт-лок
 *
 * 2.5: крен и omega теперь считает [GyroTracker] (гироскоп + акселерометр, комплементарный фильтр):
 * рывки руки больше не портят угол. Если гироскопа нет — прежний запасной вариант по акселерометру.
 */
class MotionTracker(ctx: Context) : SensorEventListener {

    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accel: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /** Ориентация по гироскопу; его же использует GL-стабилизатор видео. */
    val gyro = GyroTracker(ctx)

    @Volatile
    private var gx = 0f

    @Volatile
    private var gy = 0f

    val omega: Float get() = gyro.omega
    val hasGyro: Boolean get() = gyro.hasGyro
    val hasAccel: Boolean get() = accel != null

    fun start() {
        gyro.start()
        // без гироскопа крен берём из акселерометра напрямую
        if (!gyro.hasGyro) accel?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() {
        gyro.stop()
        sm.unregisterListener(this)
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            gx = gx * 0.85f + e.values[0] * 0.15f
            gy = gy * 0.85f + e.values[1] * 0.15f
        }
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}

    /**
     * Крен кадра в градусах (−45..45), по часовой стрелке положительный.
     * Видимый горизонт в кадре повёрнут именно на этот угол, чтобы выровнять — крутим на −roll.
     * Если телефон лежит экраном вверх/вниз, крен не определён → 0.
     */
    fun rollDeg(): Float {
        if (gyro.hasGyro && gyro.ready) return gyro.rollDeg()
        if (accel == null) return 0f
        if (sqrt(gx * gx + gy * gy) < 3f) return 0f
        val a = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
        var r = a % 90f
        if (r > 45f) r -= 90f
        if (r < -45f) r += 90f
        return r
    }

    /** Ждёт, пока дрожь рук не упадёт ниже порога (или истечёт таймаут). true — рука замерла. */
    suspend fun awaitSteady(threshold: Float, timeoutMs: Long): Boolean {
        if (!gyro.hasGyro) return true
        val t0 = SystemClock.uptimeMillis()
        var okSince = -1L
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (omega < threshold) {
                if (okSince < 0) okSince = now
                if (now - okSince >= 80) return true
            } else {
                okSince = -1L
            }
            if (now - t0 > timeoutMs) return false
            delay(15)
        }
    }
}
