package com.ultracam.app

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Эффект CameraX: preview + видео проходят через GlStabilizer. */
class GlEffect(proc: GlStabilizer) : CameraEffect(
    CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
    proc.executor,
    proc,
    { t -> proc.reportError(t) }
)

/**
 * Своя стабилизация видео на OpenGL (работает на любом телефоне, где нет нормальной EIS/OIS):
 *
 *  0. (2.5) Основной режим — по ГИРОСКОПУ: GyroTracker даёт ориентацию телефона и «виртуальную стабильную
 *     камеру»; для каждого кадра по его timestamp берётся поправка-поворот, и кадр перепроецируется
 *     шейдером (гомография K·R·K⁻¹). Дрожь рук и шаги гасятся, панорамы проходят без «резинки».
 *     Горизонт-лок вписан в ту же поправку (крен выравнивается строго по гравитации).
 *     Оси датчика, знак и задержка подбираются автоматически (калибровка по картинке, см. calibStep).
 *     Пока калибровка не готова (или гироскопа нет) работает прежний режим ниже.
 *  1. Стабилизация по картинке. Каждый кадр уменьшается до 160×120, ищется сдвиг относительно
 *     предыдущего (пирамида + субпиксель), сдвиги накапливаются в «траекторию» P.
 *     Сглаженная траектория S — фильтр низких частот. Кадр рисуется со смещением (P − S):
 *     быстрая дрожь компенсируется, плавные панорамы остаются.
 *     Всё считается в координатах текстуры камеры, поэтому ориентация телефона роли не играет.
 *  2. Горизонт-лок: кадр поворачивается на угол крена (акселерометр) и увеличивается ровно настолько,
 *     чтобы не было пустых углов.
 *  3. Виртуальный широкий угол (< 1×): кадр уменьшается, края дорисовываются зеркалом с размытием.
 *     Это имитация — реальных деталей за пределами кадра нет.
 */
class GlStabilizer(private val onError: (String) -> Unit) : SurfaceProcessor {

    private class Out(val es: EGLSurface, val w: Int, val h: Int)

    private val thread = HandlerThread("ultracam-gl").apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { r -> handler.post(r) }

    // ---- параметры (пишутся из UI-потока, читаются в GL-потоке) ----
    @Volatile var stabOn = false
    @Volatile var horizonOn = false
    @Volatile var rollDeg = 0f
    @Volatile var virtualZoom = 1f
    @Volatile var framesRendered = 0
    @Volatile var corrPercent = 0f
    @Volatile private var released = false
    @Volatile private var failed = false

    // ---- гироскопная стабилизация (2.5) ----
    @Volatile var gyro: GyroTracker? = null
    @Volatile var zoomRatio = 1f

    /** Запас кропа под стабилизацию: окно выборки в K раз меньше кадра. Больше — сильнее гасит тряску, но грубее картинка. */
    @Volatile var overscan = OVERSCAN_DEFAULT
    @Volatile var gyroActive = false
    @Volatile var calibrated = false
    private var cfgReady = false
    private var sensorOrient = 90
    private var frontCam = false
    private var fLong = 0.78f
    private var tsRealtime = true
    private var sigma = 1f
    private var fScale = 1f
    private var timeShiftNs = 0L
    private var bufW = 1920
    private var bufH = 1080
    private var onCalib: ((String) -> Unit)? = null
    private val sCol = Array(3) { DoubleArray(3) }

    // ---- EGL / GL ----
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var aPos = 0
    private var uTex = 0
    private var uAsp = 0
    private var uRot = 0
    private var uScale = 0
    private var uShift = 0
    private var uSampler = 0
    private var uUseR = 0
    private var uRm = 0
    private var uF = 0
    private var uDim = 0
    private var uSig = 0
    private var inputTex = 0
    private var inputSt: SurfaceTexture? = null
    private var fbo = 0
    private var fboTex = 0
    private val outputs = LinkedHashMap<SurfaceOutput, Out>()
    private val texMat = FloatArray(16)
    private val outMat = FloatArray(16)
    private val identity = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    // ---- движение ----
    private val mw = 160
    private val mh = 120
    private val rb: ByteBuffer = ByteBuffer.allocateDirect(mw * mh * 4).order(ByteOrder.nativeOrder())
    private var prevL: FloatArray? = null
    private var prevH: FloatArray? = null
    private var curL = FloatArray(mw * mh)
    private var curH = FloatArray((mw / 2) * (mh / 2))
    private var px = 0f
    private var py = 0f
    private var sx = 0f
    private var sy = 0f
    private var corrX = 0f
    private var corrY = 0f
    private var lastTs = 0L
    private var hSm = 0f
    private var shiftX = 0f
    private var shiftY = 0f
    private var shiftOk = false

    // ---- гироскопный режим: рабочие буферы (только GL-поток) ----
    private var gyroDraw = false
    private val qc = DoubleArray(4)
    private val qv = DoubleArray(4)
    private val qa = DoubleArray(4)
    private val qb = DoubleArray(4)
    private val qt = DoubleArray(4)
    private val rv = DoubleArray(3)
    private val mm = DoubleArray(9)
    private val tmpMat = FloatArray(16)
    private val rImg = FloatArray(9)
    private var sNow = 1f
    private var gSm = 1.0
    private var fEffGl = 0.78f
    private var dimX = 1f
    private var dimY = 0.5625f

    // ---- калибровка гироскоп ↔ картинка ----
    private val calOffsMs = intArrayOf(-30, -15, 0, 15, 30, 45)
    private val calDot = Array(2) { DoubleArray(6) }
    private val calPP = DoubleArray(6)
    private var calMM = 0.0
    private var calN = 0
    private var calPrevTs = 0L
    private val rvc = DoubleArray(3)

    init {
        android.opengl.Matrix.setIdentityM(identity, 0)
        quad.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        quad.position(0)
    }

    fun reportError(t: Throwable) {
        fail(t)
    }

    private fun fail(t: Throwable) {
        if (failed) return
        failed = true
        onError(t.javaClass.simpleName + ": " + (t.message ?: ""))
    }

    fun release() {
        if (released) return
        released = true
        handler.post {
            try {
                teardown()
            } catch (_: Throwable) {
            }
            thread.quitSafely()
        }
    }

    // =====================================================================
    // SurfaceProcessor
    // =====================================================================
    override fun onInputSurface(request: SurfaceRequest) {
        if (released) {
            request.willNotProvideSurface()
            return
        }
        try {
            ensureEgl()
            makeCurrent(pbuffer)
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val st = SurfaceTexture(tex[0])
            st.setDefaultBufferSize(request.resolution.width, request.resolution.height)
            val surface = Surface(st)
            bufW = request.resolution.width
            bufH = request.resolution.height
            sNow = 1f
            gSm = 1.0
            inputTex = tex[0]
            inputSt = st
            resetMotion()
            request.provideSurface(surface, executor) {
                try {
                    st.setOnFrameAvailableListener(null)
                    surface.release()
                    st.release()
                } catch (_: Throwable) {
                }
                if (inputSt === st) inputSt = null
            }
            st.setOnFrameAvailableListener({ drawFrame(st) }, handler)
        } catch (t: Throwable) {
            request.willNotProvideSurface()
            fail(t)
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released) {
            surfaceOutput.close()
            return
        }
        try {
            ensureEgl()
            val surface = surfaceOutput.getSurface(executor) { _ ->
                removeOutput(surfaceOutput)
                surfaceOutput.close()
            }
            val es = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            val size = surfaceOutput.size
            outputs[surfaceOutput] = Out(es, size.width, size.height)
        } catch (t: Throwable) {
            try {
                surfaceOutput.close()
            } catch (_: Throwable) {
            }
            fail(t)
        }
    }

    private fun removeOutput(o: SurfaceOutput) {
        val out = outputs.remove(o) ?: return
        try {
            EGL14.eglDestroySurface(display, out.es)
        } catch (_: Throwable) {
        }
    }

    // =====================================================================
    // EGL
    // =====================================================================
    private fun makeCurrent(s: EGLSurface) {
        if (!EGL14.eglMakeCurrent(display, s, s, context)) throw IllegalStateException("eglMakeCurrent")
    }

    private fun ensureEgl() {
        if (context != EGL14.EGL_NO_CONTEXT) return
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) throw IllegalStateException("eglInitialize")

        var cfg: EGLConfig? = null
        for (recordable in intArrayOf(1, 0)) {
            val attribs = ArrayList<Int>()
            attribs.addAll(listOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8))
            attribs.addAll(listOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT))
            attribs.addAll(listOf(EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT))
            if (recordable == 1) attribs.addAll(listOf(0x3142, 1)) // EGL_RECORDABLE_ANDROID
            attribs.add(EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (EGL14.eglChooseConfig(display, attribs.toIntArray(), 0, configs, 0, 1, num, 0) && num[0] > 0) {
                cfg = configs[0]
                break
            }
        }
        if (cfg == null) throw IllegalStateException("EGL: нет подходящей конфигурации")
        config = cfg
        context = EGL14.eglCreateContext(
            display, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        makeCurrent(pbuffer)
        buildProgram()
        buildFbo()
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw IllegalStateException("shader: $log")
        }
        return s
    }

    private fun buildProgram() {
        val vs = compile(
            GLES20.GL_VERTEX_SHADER,
            """
            attribute vec2 aPos;
            uniform float uAsp;
            uniform vec2 uRot;
            uniform float uScale;
            uniform vec2 uShift;
            varying vec2 vW;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vec2 uv = aPos * 0.5 + 0.5;
                vec2 c = (uv - 0.5) * vec2(uAsp, 1.0);
                c = vec2(c.x * uRot.x + c.y * uRot.y, -c.x * uRot.y + c.y * uRot.x);
                c *= uScale;
                vW = c / vec2(uAsp, 1.0) + 0.5 + uShift;
            }
            """.trimIndent()
        )
        val fs = compile(
            GLES20.GL_FRAGMENT_SHADER,
            """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            varying vec2 vW;
            uniform mat4 uTex;
            uniform samplerExternalOES uSampler;
            uniform float uUseR;
            uniform mat3 uR;
            uniform float uF;
            uniform vec2 uDim;
            uniform float uSig;
            vec2 mir(vec2 w) { return 1.0 - abs(1.0 - mod(w, 2.0)); }
            // гиро-коррекция: луч виртуальной камеры -> поворот R -> точка на кадре реальной камеры
            vec2 warpTex(vec2 s0) {
                vec2 p = vec2((s0.x - 0.5) * uDim.x, -uSig * (s0.y - 0.5) * uDim.y);
                vec3 r = uR * vec3(p, -uF);
                float k = uF / max(1e-4, -r.z);
                vec2 q = r.xy * k;
                return vec2(q.x / uDim.x + 0.5, -uSig * q.y / uDim.y + 0.5);
            }
            vec4 tap(vec2 w) {
                vec2 s = (uTex * vec4(w, 0.0, 1.0)).xy;
                if (uUseR > 0.5) s = warpTex(s);
                return texture2D(uSampler, s);
            }
            void main() {
                vec2 m = mir(vW);
                vec4 c = tap(m);
                if (vW.x < 0.0 || vW.x > 1.0 || vW.y < 0.0 || vW.y > 1.0) {
                    float d = 0.012;
                    c = 0.25 * (tap(mir(m + vec2(d, d))) + tap(mir(m + vec2(-d, d)))
                              + tap(mir(m + vec2(d, -d))) + tap(mir(m + vec2(-d, -d))));
                    c.rgb *= 0.6;
                }
                gl_FragColor = vec4(c.rgb, 1.0);
            }
            """.trimIndent()
        )
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("link: " + GLES20.glGetProgramInfoLog(program))
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        uTex = GLES20.glGetUniformLocation(program, "uTex")
        uAsp = GLES20.glGetUniformLocation(program, "uAsp")
        uRot = GLES20.glGetUniformLocation(program, "uRot")
        uScale = GLES20.glGetUniformLocation(program, "uScale")
        uShift = GLES20.glGetUniformLocation(program, "uShift")
        uSampler = GLES20.glGetUniformLocation(program, "uSampler")
        uUseR = GLES20.glGetUniformLocation(program, "uUseR")
        uRm = GLES20.glGetUniformLocation(program, "uR")
        uF = GLES20.glGetUniformLocation(program, "uF")
        uDim = GLES20.glGetUniformLocation(program, "uDim")
        uSig = GLES20.glGetUniformLocation(program, "uSig")
    }

    private fun buildFbo() {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        fboTex = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, mw, mh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0
        )
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            throw IllegalStateException("FBO incomplete")
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun teardown() {
        for ((o, out) in outputs) {
            try {
                EGL14.eglDestroySurface(display, out.es)
                o.close()
            } catch (_: Throwable) {
            }
        }
        outputs.clear()
        try {
            inputSt?.setOnFrameAvailableListener(null)
        } catch (_: Throwable) {
        }
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        pbuffer = EGL14.EGL_NO_SURFACE
    }

    // =====================================================================
    // Кадр
    // =====================================================================
    private fun drawQuad(tex: FloatArray, asp: Float, rotRad: Float, scale: Float, shx: Float, shy: Float, gyroOn: Boolean = false) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTex)
        GLES20.glUniform1i(uSampler, 0)
        GLES20.glUniformMatrix4fv(uTex, 1, false, tex, 0)
        GLES20.glUniform1f(uAsp, asp)
        GLES20.glUniform2f(uRot, cos(rotRad), sin(rotRad))
        GLES20.glUniform1f(uScale, scale)
        GLES20.glUniform2f(uShift, shx, shy)
        GLES20.glUniform1f(uUseR, if (gyroOn) 1f else 0f)
        GLES20.glUniformMatrix3fv(uRm, 1, false, rImg, 0)
        GLES20.glUniform1f(uF, fEffGl)
        GLES20.glUniform2f(uDim, dimX, dimY)
        GLES20.glUniform1f(uSig, sigma)
        quad.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
    }

    private fun drawFrame(st: SurfaceTexture) {
        if (released || failed || st !== inputSt) return
        try {
            makeCurrent(pbuffer)
            st.updateTexImage()
            st.getTransformMatrix(texMat)
            val ts = st.timestamp
            val g = gyro
            val wantFx = stabOn || horizonOn
            val canGyro = g != null && wantFx && g.ready && cfgReady && virtualZoom >= 0.999f
            gyroDraw = false
            if (g != null && canGyro && calibrated) gyroDraw = prepareGyro(g, ts)

            if (gyroDraw) {
                // гироскоп работает: картинку для оценщика не читаем (экономим GPU и батарею)
                prevL = null
                prevH = null
                corrX = 0f
                corrY = 0f
            } else if (stabOn || (canGyro && !calibrated)) {
                measure(ts)
                if (g != null && canGyro && !calibrated) calibStep(g, ts)
            } else {
                corrX = 0f
                corrY = 0f
                corrPercent = 0f
                prevL = null
                prevH = null
            }
            gyroActive = gyroDraw
            val tgt = if (horizonOn && abs(rollDeg) <= 15f) rollDeg else 0f
            hSm += (tgt - hSm) * 0.2f
            if (tgt == 0f && abs(hSm) < 0.05f) hSm = 0f

            for ((o, out) in outputs) drawOut(o, out, ts)
            framesRendered++
        } catch (t: Throwable) {
            fail(t)
        }
    }

    private fun drawOut(o: SurfaceOutput, out: Out, ts: Long) {
        makeCurrent(out.es)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, out.w, out.h)
        o.updateTransformMatrix(outMat, texMat)
        val asp = out.w.toFloat() / max(1, out.h)
        if (gyroDraw) {
            drawQuad(outMat, asp, 0f, 1f / sNow, 0f, 0f, true)
            EGLExt.eglPresentationTimeANDROID(display, out.es, ts)
            EGL14.eglSwapBuffers(display, out.es)
            return
        }
        val vz = virtualZoom.coerceIn(0.5f, 1f)
        val kStab = if (stabOn) K_STAB else 1f
        var kHor = 1f
        if (hSm != 0f) {
            val a = Math.toRadians(abs(hSm).toDouble())
            val ratio = max(asp, 1f / asp)
            kHor = (cos(a) + sin(a) * ratio).toFloat()
        }
        // при виртуальном широком угле запас не нужен: пустоту закрывает дорисованный край
        val kTot = if (vz < 0.999f) 1f else kStab * kHor
        val scale = 1f / (vz * kTot)

        var shx = 0f
        var shy = 0f
        if (stabOn) {
            // смещение из координат текстуры в координаты выходного кадра: M_lin⁻¹ · c
            val det = outMat[0] * outMat[5] - outMat[4] * outMat[1]
            if (abs(det) > 1e-6f) {
                shx = (outMat[5] * corrX - outMat[4] * corrY) / det
                shy = (-outMat[1] * corrX + outMat[0] * corrY) / det
            }
        }
        drawQuad(outMat, asp, Math.toRadians(hSm.toDouble()).toFloat(), scale, shx, shy)
        EGLExt.eglPresentationTimeANDROID(display, out.es, ts)
        EGL14.eglSwapBuffers(display, out.es)
    }

    // =====================================================================
    // Движение по картинке
    // =====================================================================
    private fun resetMotion() {
        prevL = null
        prevH = null
        px = 0f
        py = 0f
        sx = 0f
        sy = 0f
        corrX = 0f
        corrY = 0f
        lastTs = 0L
    }

    private fun measure(ts: Long) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, mw, mh)
        drawQuad(identity, 1f, 0f, 1f, 0f, 0f)   // «сырые» координаты текстуры: uv → uv
        rb.clear()
        GLES20.glReadPixels(0, 0, mw, mh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rb)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        // яркость с нулевым средним (дрейф экспозиции не мешает)
        var sum = 0f
        for (i in 0 until mw * mh) {
            val r = rb.get(i * 4).toInt() and 0xFF
            val g = rb.get(i * 4 + 1).toInt() and 0xFF
            val b = rb.get(i * 4 + 2).toInt() and 0xFF
            val l = (r * 77 + g * 150 + b * 29) / 256f
            curL[i] = l
            sum += l
        }
        val mean = sum / (mw * mh)
        for (i in 0 until mw * mh) curL[i] -= mean
        val hw = mw / 2
        val hh = mh / 2
        for (y in 0 until hh) {
            for (x in 0 until hw) {
                val i0 = 2 * y * mw + 2 * x
                curH[y * hw + x] = (curL[i0] + curL[i0 + 1] + curL[i0 + mw] + curL[i0 + mw + 1]) * 0.25f
            }
        }

        val pl = prevL
        val ph = prevH
        shiftOk = false
        if (pl != null && ph != null) {
            val d = estimate(pl, ph, curL, curH)
            shiftX = d[0]
            shiftY = d[1]
            shiftOk = d[0] != 0f || d[1] != 0f
            val dxT = d[0] / mw
            val dyT = d[1] / mh
            // слишком большой скачок — это панорама или сбой: траекторию не трогаем
            if (abs(dxT) < 0.08f && abs(dyT) < 0.08f) {
                px += dxT
                py += dyT
            }
        }
        // обмен буферами
        prevL = curL.copyOf()
        prevH = curH.copyOf()

        val dt = if (lastTs > 0L) ((ts - lastTs) / 1e9f).coerceIn(0.005f, 0.1f) else 0.033f
        lastTs = ts
        val alpha = 1f - exp(-dt / TAU)
        sx += (px - sx) * alpha
        sy += (py - sy) * alpha

        val lim = (1f - 1f / K_STAB) / 2f * 0.92f
        var cx = px - sx
        var cy = py - sy
        if (cx > lim) { cx = lim; sx = px - lim } else if (cx < -lim) { cx = -lim; sx = px + lim }
        if (cy > lim) { cy = lim; sy = py - lim } else if (cy < -lim) { cy = -lim; sy = py + lim }
        corrX = cx
        corrY = cy
        corrPercent = max(abs(cx), abs(cy)) * 100f
    }

    private fun sadAt(a: FloatArray, b: FloatArray, w: Int, h: Int, shx: Int, shy: Int): Float {
        val x0 = (w * 0.15f).toInt()
        val x1 = (w * 0.85f).toInt()
        val y0 = (h * 0.15f).toInt()
        val y1 = (h * 0.85f).toInt()
        var s = 0f
        var n = 0
        for (y in y0 until y1) {
            val cy = (y + shy).coerceIn(0, h - 1)
            for (x in x0 until x1) {
                val cx = (x + shx).coerceIn(0, w - 1)
                s += abs(a[y * w + x] - b[cy * w + cx])
                n++
            }
        }
        return if (n == 0) 1e9f else s / n
    }

    private fun parabola(m: Float, z: Float, p: Float): Float {
        val d = m - 2f * z + p
        if (abs(d) < 1e-6f) return 0f
        return (0.5f * (m - p) / d).coerceIn(-0.5f, 0.5f)
    }

    /** Сдвиг признаков prev → cur в пикселях [mw × mh]: cur(x + s) = prev(x). */
    private fun estimate(prevFull: FloatArray, prevHalf: FloatArray, curFull: FloatArray, curHalf: FloatArray): FloatArray {
        val hw = mw / 2
        val hh = mh / 2
        val zero = sadAt(prevHalf, curHalf, hw, hh, 0, 0)
        var best = Float.MAX_VALUE
        var bx = 0
        var by = 0
        for (sy in -5..5) {
            for (sx2 in -5..5) {
                val c = sadAt(prevHalf, curHalf, hw, hh, sx2, sy) + 0.12f * (abs(sx2) + abs(sy))
                if (c < best) {
                    best = c
                    bx = sx2
                    by = sy
                }
            }
        }
        if (zero - best < 0.5f) return floatArrayOf(0f, 0f)   // нет уверенного сдвига

        var fb = Float.MAX_VALUE
        var cx0 = bx * 2
        var cy0 = by * 2
        for (sy in (by * 2 - 1)..(by * 2 + 1)) {
            for (sx2 in (bx * 2 - 1)..(bx * 2 + 1)) {
                val c = sadAt(prevFull, curFull, mw, mh, sx2, sy)
                if (c < fb) {
                    fb = c
                    cx0 = sx2
                    cy0 = sy
                }
            }
        }
        val fx = parabola(sadAt(prevFull, curFull, mw, mh, cx0 - 1, cy0), fb, sadAt(prevFull, curFull, mw, mh, cx0 + 1, cy0))
        val fy = parabola(sadAt(prevFull, curFull, mw, mh, cx0, cy0 - 1), fb, sadAt(prevFull, curFull, mw, mh, cx0, cy0 + 1))
        return floatArrayOf(cx0 + fx, cy0 + fy)
    }

    // =====================================================================
    // Гироскопная стабилизация
    // =====================================================================

    /**
     * Настройка под выбранную камеру (вызывается после bindToLifecycle).
     * @param sensorOrientation SENSOR_ORIENTATION, @param focalLong фокус / длинная сторона сенсора,
     * @param realtimeTs timestamp кадров в часах elapsedRealtime, @param saved сохранённая калибровка "σ,сдвиг_мс,масштаб"
     */
    fun configure(
        sensorOrientation: Int, front: Boolean, focalLong: Float, realtimeTs: Boolean,
        saved: String?, onCalibrated: (String) -> Unit
    ) {
        sensorOrient = ((sensorOrientation % 360) + 360) % 360
        frontCam = front
        fLong = focalLong.coerceIn(0.5f, 1.8f)
        tsRealtime = realtimeTs
        onCalib = onCalibrated
        // оси кадра (вправо, вверх, к зрителю) в системе устройства: сначала «прямой» вид, потом поворот на SENSOR_ORIENTATION
        val uUp = if (front) doubleArrayOf(-1.0, 0.0, 0.0) else doubleArrayOf(1.0, 0.0, 0.0)
        val vUp = doubleArrayOf(0.0, 1.0, 0.0)
        val rad = Math.toRadians(sensorOrient.toDouble())
        val c = Math.round(cos(rad)).toDouble()
        val sn = Math.round(sin(rad)).toDouble()
        for (i in 0..2) {
            sCol[0][i] = c * uUp[i] - sn * vUp[i]
            sCol[1][i] = sn * uUp[i] + c * vUp[i]
        }
        sCol[2][0] = sCol[0][1] * sCol[1][2] - sCol[0][2] * sCol[1][1]
        sCol[2][1] = sCol[0][2] * sCol[1][0] - sCol[0][0] * sCol[1][2]
        sCol[2][2] = sCol[0][0] * sCol[1][1] - sCol[0][1] * sCol[1][0]

        calibrated = false
        sigma = 1f
        fScale = 1f
        timeShiftNs = 0L
        if (saved != null) {
            try {
                val p = saved.split(",")
                val sg = p[0].toFloat()
                val ms = p[1].toLong()
                val fs = p[2].toFloat()
                if ((sg == 1f || sg == -1f) && fs in 0.5f..2.0f) {
                    sigma = sg
                    timeShiftNs = ms * 1_000_000L
                    fScale = fs
                    calibrated = true
                }
            } catch (_: Throwable) {
            }
        }
        resetCalibSums()
        cfgReady = true
    }

    /** Забыть калибровку и пройти её заново (пока идёт — работает режим по картинке). */
    fun recalibrate() {
        calibrated = false
        sigma = 1f
        fScale = 1f
        timeShiftNs = 0L
        resetCalibSums()
    }

    private fun resetCalibSums() {
        for (a in calDot) a.fill(0.0)
        calPP.fill(0.0)
        calMM = 0.0
        calN = 0
        calPrevTs = 0L
    }

    /** timestamp кадра → время датчиков (elapsedRealtime). */
    private fun toBoot(ts: Long): Long =
        if (tsRealtime) ts else ts + (SystemClock.elapsedRealtimeNanos() - System.nanoTime())

    private val winX = floatArrayOf(0f, 1f, 0f, 1f, 0.5f, 0.5f, 0f, 1f)
    private val winY = floatArrayOf(0f, 0f, 1f, 1f, 0f, 1f, 0.5f, 0.5f)

    /** R_img = Sᵀ · M(qt) · S → rImg (по столбцам, как ждёт GLSL). */
    private fun buildR(gf: Double, alpha: Double) {
        Quat.exp(rv[0] * gf, rv[1] * gf, rv[2] * gf, qa)
        qb[0] = cos(alpha / 2)
        qb[1] = 0.0
        qb[2] = 0.0
        qb[3] = sin(alpha / 2)               // поворот вокруг оптической оси (выравнивание горизонта)
        Quat.mul(qa, qb, qt)
        Quat.toMat(qt, mm)
        for (j in 0..2) {
            val cj = sCol[j]
            val rx = mm[0] * cj[0] + mm[1] * cj[1] + mm[2] * cj[2]
            val ry = mm[3] * cj[0] + mm[4] * cj[1] + mm[5] * cj[2]
            val rz = mm[6] * cj[0] + mm[7] * cj[1] + mm[8] * cj[2]
            for (i in 0..2) {
                val ci = sCol[i]
                rImg[j * 3 + i] = (ci[0] * rx + ci[1] * ry + ci[2] * rz).toFloat()
            }
        }
    }

    /** Все 8 опорных точек окна выборки остаются внутри кадра камеры (иначе полезут чёрные края). */
    private fun windowInside(): Boolean {
        val sc = 1f / sNow
        val f = fEffGl
        for (k in 0 until 8) {
            val wx = 0.5f + (winX[k] - 0.5f) * sc
            val wy = 0.5f + (winY[k] - 0.5f) * sc
            val s0x = tmpMat[0] * wx + tmpMat[4] * wy + tmpMat[12]
            val s0y = tmpMat[1] * wx + tmpMat[5] * wy + tmpMat[13]
            val px = (s0x - 0.5f) * dimX
            val py = -sigma * (s0y - 0.5f) * dimY
            val rx = rImg[0] * px + rImg[3] * py - rImg[6] * f
            val ry = rImg[1] * px + rImg[4] * py - rImg[7] * f
            val rz = rImg[2] * px + rImg[5] * py - rImg[8] * f
            val kk = f / max(1e-4f, -rz)
            val sx = rx * kk / dimX + 0.5f
            val sy = -sigma * ry * kk / dimY + 0.5f
            if (sx < 0.004f || sx > 0.996f || sy < 0.004f || sy > 0.996f) return false
        }
        return true
    }

    /** Считает поворот-поправку для кадра с временем ts. false — данных нет, рисуем прежним способом. */
    private fun prepareGyro(g: GyroTracker, ts: Long): Boolean {
        val first = outputs.keys.firstOrNull() ?: return false
        val fo = outputs[first] ?: return false
        first.updateTransformMatrix(tmpMat, texMat)
        val asp = fo.w.toFloat() / max(1, fo.h)
        if (!g.sample(toBoot(ts) + timeShiftNs, qc, qv)) return false
        if (!stabOn) {                       // без стабилизации виртуальная камера = реальная (остаётся только горизонт)
            qv[0] = qc[0]; qv[1] = qc[1]; qv[2] = qc[2]; qv[3] = qc[3]
        }
        val lng = max(bufW, bufH).toFloat()
        dimX = bufW / lng
        dimY = bufH / lng
        fEffGl = fLong * zoomRatio.coerceAtLeast(0.3f) * fScale

        // поправка стабилизации: dq = qc⁻¹ · qv
        Quat.conj(qc, qa)
        Quat.mul(qa, qv, qb)
        Quat.log(qb, rv)

        // выравнивание горизонта: поворот вокруг оптической оси, чтобы «вверх» виртуальной камеры стал вертикалью кадра
        var alpha = 0.0
        if (horizonOn) {
            val ux = 2 * (qv[1] * qv[3] - qv[0] * qv[2])
            val uy = 2 * (qv[2] * qv[3] + qv[0] * qv[1])
            if (hypot(ux, uy) > 0.3) {
                val rho = Math.atan2(ux, uy)
                val q90 = Math.PI / 2
                val rres = rho - Math.round(rho / q90) * q90
                val deg = abs(Math.toDegrees(rres))
                val w = ((HORIZON_FADE_END - deg) / (HORIZON_FADE_END - HORIZON_LOCK_DEG)).coerceIn(0.0, 1.0)
                alpha = -rres * w
            }
        }

        // запас кропа: на стабилизацию + на наклон
        val ratio = max(asp, 1f / asp).toDouble()
        val phi = abs(alpha)
        val sTilt = ((cos(phi) + sin(phi) * ratio) * 1.03).toFloat()
        val sBase = if (stabOn) overscan else 1f
        val sTarget = max(sBase, if (horizonOn) sTilt else 1f).coerceIn(1f, S_MAX)
        var sn = sNow + (sTarget - sNow).coerceIn(-0.01f, 0.03f)
        val sReq = if (horizonOn) min(sTilt, S_MAX) else 1f
        if (sn < sReq) sn = sReq               // наклон нельзя «догонять» — иначе мелькнут углы
        sNow = sn

        // вписываем поправку стабилизации в запас кропа
        var gf = 1.0
        buildR(1.0, alpha)
        if (stabOn && !windowInside()) {
            var lo = 0.0
            var hi = 1.0
            for (i in 0 until 7) {
                val mid = (lo + hi) / 2
                buildR(mid, alpha)
                if (windowInside()) lo = mid else hi = mid
            }
            gf = lo
        }
        gSm = if (gf < gSm) gf else gSm + (gf - gSm) * 0.2     // уменьшаем сразу, возвращаем плавно
        buildR(min(gSm, gf), alpha)

        val rn = sqrt(rv[0] * rv[0] + rv[1] * rv[1] + rv[2] * rv[2])
        val margin = 0.5f * (1f - 1f / sNow) + 1e-3f
        corrPercent = (fEffGl * rn.toFloat() * 100f / margin).coerceIn(0f, 150f)
        return true
    }

    // ---- калибровка: сравниваем сдвиг картинки (оценщик) с поворотом по гироскопу ----

    private fun calibStep(g: GyroTracker, ts: Long) {
        val prev = calPrevTs
        calPrevTs = ts
        if (prev == 0L || !shiftOk) return
        val shx = shiftX.toDouble()
        val shy = shiftY.toDouble()
        val mag = hypot(shiftX, shiftY)
        if (mag < 0.7f || mag > 8f) return            // слишком мало (шум) или слишком много (оценщик промахнулся)
        val fEff = (fLong * zoomRatio.coerceAtLeast(0.3f)).toDouble()
        val lng = max(bufW, bufH).toDouble()
        var any = false
        for (k in calOffsMs.indices) {
            val off = calOffsMs[k] * 1_000_000L
            if (!g.rotationBetween(toBoot(prev) + off, toBoot(ts) + off, rvc)) continue
            // поворот устройства → в систему кадра: θ = Sᵀ·rv
            val tx = sCol[0][0] * rvc[0] + sCol[0][1] * rvc[1] + sCol[0][2] * rvc[2]
            val ty = sCol[1][0] * rvc[0] + sCol[1][1] * rvc[1] + sCol[1][2] * rvc[2]
            val ps = fEff * ty * (lng / bufW) * mw        // сдвиг контента по s (px оценщика)
            val pt = fEff * tx * (lng / bufH) * mh        // сдвиг по t при σ=+1
            calDot[0][k] += ps * shx + pt * shy
            calDot[1][k] += ps * shx - pt * shy
            calPP[k] += ps * ps + pt * pt
            any = true
        }
        if (!any) return
        calMM += shx * shx + shy * shy
        calN++
        if (calN >= CAL_MIN_PAIRS) evaluateCalib()
    }

    private fun evaluateCalib() {
        var best = -2.0
        var bs = 0
        var bk = 0
        for (sg in 0..1) {
            for (k in calOffsMs.indices) {
                val c = calDot[sg][k] / sqrt(calPP[k] * calMM + 1e-9)
                if (c > best) {
                    best = c
                    bs = sg
                    bk = k
                }
            }
        }
        val other = calDot[1 - bs][bk] / sqrt(calPP[bk] * calMM + 1e-9)
        if (best >= CAL_MIN_CORR && best - other >= 0.2) {
            sigma = if (bs == 0) 1f else -1f
            timeShiftNs = calOffsMs[bk] * 1_000_000L
            fScale = (calDot[bs][bk] / max(calPP[bk], 1e-9)).toFloat().coerceIn(0.6f, 1.6f)
            calibrated = true
            onCalib?.invoke("${sigma.toInt()},${calOffsMs[bk]},$fScale")
            resetCalibSums()
        } else if (calN >= CAL_MAX_PAIRS) {
            resetCalibSums()                  // не сошлось — копим заново
        }
    }

    companion object {
        /** Запас кадра на стабилизацию: окно выборки в 1.15 раза меньше кадра (~6.5% с каждой стороны). */
        const val K_STAB = 1.15f

        /** Постоянная времени сглаживания траектории, секунды. */
        const val TAU = 0.6f

        // ---- гироскопный режим (2.5): сюда смотреть, чтобы подкрутить ----
        /** Запас кропа под стабилизацию по умолчанию (1.12 слабее/чётче … 1.35 сильнее/грубее). */
        const val OVERSCAN_DEFAULT = 1.18f

        /** Потолок общего увеличения кадра (стабилизация + наклон). */
        const val S_MAX = 1.55f

        /** Горизонт-лок держит ровно до этого крена (°), дальше плавно отпускает до HORIZON_FADE_END. */
        const val HORIZON_LOCK_DEG = 18.0
        const val HORIZON_FADE_END = 26.0

        // калибровка гиро↔картинка: сколько пар кадров нужно и насколько уверенно должны совпасть
        const val CAL_MIN_PAIRS = 40
        const val CAL_MAX_PAIRS = 600
        const val CAL_MIN_CORR = 0.45
    }
}
