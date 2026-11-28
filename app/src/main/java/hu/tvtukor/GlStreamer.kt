package hu.tvtukor

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A képernyő képét (forrás-felület) állandó képkockaszámmal (fps) rajzolja a kódoló felületére.
 * Így a tévé akkor is folyamatos videót kap, ha a képernyő nem változik.
 */
class GlStreamer(
    private val w: Int,
    private val h: Int,
    private val fps: Int,
    private val encoderSurface: Surface
) {
    @Volatile private var source: Surface? = null
    @Volatile private var error: String? = null
    @Volatile private var running = false
    private val ready = CountDownLatch(1)
    private val frameAvailable = AtomicBoolean(false)
    private var thread: Thread? = null

    /** Elindítja a szálat, és visszaadja azt a felületet, amire a képernyőfelvétel rajzol. */
    fun start(): Surface {
        running = true
        val t = Thread { runLoop() }
        thread = t
        t.start()
        if (!ready.await(5, TimeUnit.SECONDS)) throw IllegalStateException("A GL indítása időtúllépéssel leállt")
        val err = error
        if (err != null) throw IllegalStateException(err)
        return source ?: throw IllegalStateException("Nincs forrás felület")
    }

    fun stop() {
        running = false
        try { thread?.join(1500) } catch (e: Exception) { }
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
            throw RuntimeException("Shader hiba: $log")
        }
        return s
    }

    private fun buildProgram(): Int {
        val vs = compile(
            GLES20.GL_VERTEX_SHADER,
            "uniform mat4 uTexMatrix;\n" +
                "attribute vec4 aPosition;\n" +
                "attribute vec4 aTexCoord;\n" +
                "varying vec2 vTexCoord;\n" +
                "void main() {\n" +
                "  gl_Position = aPosition;\n" +
                "  vTexCoord = (uTexMatrix * aTexCoord).xy;\n" +
                "}\n"
        )
        val fs = compile(
            GLES20.GL_FRAGMENT_SHADER,
            "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vTexCoord;\n" +
                "uniform samplerExternalOES sTexture;\n" +
                "void main() {\n" +
                "  gl_FragColor = texture2D(sTexture, vTexCoord);\n" +
                "}\n"
        )
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("Program hiba: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun floatBuffer(a: FloatArray): FloatBuffer {
        val fb = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(a)
        fb.position(0)
        return fb
    }

    private fun runLoop() {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var st: SurfaceTexture? = null
        var src: Surface? = null
        var program = 0
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) throw RuntimeException("EGL inicializálás sikertelen")
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] <= 0) {
                throw RuntimeException("Nincs megfelelő EGL konfiguráció")
            }
            context = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            eglSurface = EGL14.eglCreateWindowSurface(
                display, configs[0], encoderSurface, intArrayOf(EGL14.EGL_NONE), 0
            )
            if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
                throw RuntimeException("EGL makeCurrent sikertelen")
            }

            program = buildProgram()
            val aPos = GLES20.glGetAttribLocation(program, "aPosition")
            val aTex = GLES20.glGetAttribLocation(program, "aTexCoord")
            val uMat = GLES20.glGetUniformLocation(program, "uTexMatrix")
            val uSampler = GLES20.glGetUniformLocation(program, "sTexture")

            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val surfaceTexture = SurfaceTexture(tex[0])
            surfaceTexture.setDefaultBufferSize(w, h)
            surfaceTexture.setOnFrameAvailableListener { frameAvailable.set(true) }
            st = surfaceTexture
            val s = Surface(surfaceTexture)
            src = s
            source = s
            ready.countDown()

            val verts = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            val coords = floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            val mtx = FloatArray(16)
            val intervalNs = 1_000_000_000L / fps
            var next = System.nanoTime()

            while (running) {
                val wait = next - System.nanoTime()
                if (wait > 1_000_000L) Thread.sleep(wait / 1_000_000L)
                next += intervalNs
                if (System.nanoTime() - next > intervalNs * 4) next = System.nanoTime()

                if (frameAvailable.getAndSet(false)) surfaceTexture.updateTexImage()
                surfaceTexture.getTransformMatrix(mtx)

                GLES20.glViewport(0, 0, w, h)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glUseProgram(program)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
                GLES20.glUniform1i(uSampler, 0)
                GLES20.glUniformMatrix4fv(uMat, 1, false, mtx, 0)
                GLES20.glEnableVertexAttribArray(aPos)
                GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, verts)
                GLES20.glEnableVertexAttribArray(aTex)
                GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 8, coords)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisableVertexAttribArray(aPos)
                GLES20.glDisableVertexAttribArray(aTex)

                EGLExt.eglPresentationTimeANDROID(display, eglSurface, System.nanoTime())
                EGL14.eglSwapBuffers(display, eglSurface)
            }
        } catch (e: Exception) {
            if (running) error = "GL hiba: ${e.message}"
        } finally {
            ready.countDown()
            try { if (program != 0) GLES20.glDeleteProgram(program) } catch (e: Exception) { }
            try { st?.release() } catch (e: Exception) { }
            try { src?.release() } catch (e: Exception) { }
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            } catch (e: Exception) { }
        }
    }
}
