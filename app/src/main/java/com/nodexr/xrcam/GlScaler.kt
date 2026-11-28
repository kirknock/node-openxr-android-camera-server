package com.nodexr.xrcam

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
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch

/**
 * The GPU stage between the camera and the encoder, for what the camera cannot do itself: sizes it does not list
 * (non-native modes, see Capabilities) and dropping frames to a lower rate. The camera draws its pictures at
 * [sourceWidth] x [sourceHeight] into [inputSurface] (a SurfaceTexture); each picture that is due at [sendFps]
 * is drawn into the encoder's [output] surface at the encoder's size, with its camera timestamp
 * (eglPresentationTimeANDROID), and the others are only consumed.
 *
 * Downscaling averages four bilinear taps a quarter of an output pixel apart, so a 1/2 or 1/3 scale does not
 * shimmer the way a single bilinear tap (2x2 source pixels per output pixel) would. Everything GL runs on this
 * class's own thread.
 */
class GlScaler(
    sourceWidth: Int,
    sourceHeight: Int,
    private val output: Surface,
    private val width: Int,
    private val height: Int,
    sendFps: Int,
    captureFps: Int,
) {
    private val thread = HandlerThread("xrcam-scaler").apply { start() }
    private val handler = Handler(thread.looper)
    private val intervalNs = 1_000_000_000L / sendFps
    /** Half a capture interval: a frame this early still counts as due, so 30 -> 15 takes every other one. */
    private val toleranceNs = 500_000_000L / captureFps
    private var nextDueNs = Long.MIN_VALUE

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texture = 0
    private lateinit var surfaceTexture: SurfaceTexture
    private val matrix = FloatArray(16)
    @Volatile private var released = false

    /** Where the camera draws. */
    lateinit var inputSurface: Surface
        private set

    /** Frames drawn into the encoder, and frames dropped for the rate. */
    @Volatile var drawn = 0L
        private set
    @Volatile var skipped = 0L
        private set

    init {
        val ready = CountDownLatch(1)
        var failure: Throwable? = null
        handler.post {
            try {
                setUp(sourceWidth, sourceHeight)
            } catch (e: Throwable) {
                failure = e
            }
            ready.countDown()
        }
        ready.await()
        failure?.let {
            release()
            throw IllegalStateException("GPU scaler: ${it.message}", it)
        }
        Log.i(TAG, "${sourceWidth}x$sourceHeight@$captureFps -> ${width}x$height@$sendFps")
    }

    private fun setUp(sourceWidth: Int, sourceHeight: Int) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) { "no recordable EGL config" }
        val config = configs[0]!!
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        surface = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent" }

        program = link(VERTEX, FRAGMENT)
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        texture = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glUseProgram(program)
        val quad = ByteBuffer.allocateDirect(QUAD.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(QUAD)
        quad.position(0)
        val pos = GLES20.glGetAttribLocation(program, "aPos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTex"), 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uTap"), 0.25f / width, 0.25f / height)
        GLES20.glViewport(0, 0, width, height)

        surfaceTexture = SurfaceTexture(texture).apply {
            setDefaultBufferSize(sourceWidth, sourceHeight)
            setOnFrameAvailableListener({ onFrame() }, handler)
        }
        inputSurface = Surface(surfaceTexture)
    }

    private fun onFrame() {
        if (released) return
        surfaceTexture.updateTexImage()
        val ts = surfaceTexture.timestamp
        if (nextDueNs != Long.MIN_VALUE && ts < nextDueNs - toleranceNs) {
            skipped++
            return
        }
        // Even spacing from the first frame; after a gap (camera paused) start over from this one.
        nextDueNs = if (nextDueNs == Long.MIN_VALUE || ts > nextDueNs + intervalNs) ts + intervalNs else nextDueNs + intervalNs
        surfaceTexture.getTransformMatrix(matrix)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uMatrix"), 1, false, matrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, surface, ts)
        if (!EGL14.eglSwapBuffers(display, surface)) Log.w(TAG, "eglSwapBuffers: 0x${Integer.toHexString(EGL14.eglGetError())}")
        drawn++
    }

    /** After the camera has stopped drawing (or while it stops: a late frame is ignored). */
    fun release() {
        released = true
        handler.post {
            if (::surfaceTexture.isInitialized) {
                surfaceTexture.setOnFrameAvailableListener(null)
                inputSurface.release()
                surfaceTexture.release()
            }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            thread.quitSafely()
        }
    }

    private fun link(vertex: String, fragment: String): Int {
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: ${GLES20.glGetShaderInfoLog(shader)}" }
            return shader
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vertex))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fragment))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: ${GLES20.glGetProgramInfoLog(p)}" }
        return p
    }

    private companion object {
        const val TAG = "xrcam.scaler"
        const val EGL_RECORDABLE_ANDROID = 0x3142
        val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)

        const val VERTEX = """
            attribute vec2 aPos;
            varying vec2 vPos;
            void main() {
                vPos = aPos * 0.5 + 0.5;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """

        // uMatrix maps the picture's 0..1 coordinates into the texture (flip, crop of padded buffers).
        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform mat4 uMatrix;
            uniform vec2 uTap;
            varying vec2 vPos;
            vec4 tap(vec2 p) { return texture2D(uTex, (uMatrix * vec4(p, 0.0, 1.0)).xy); }
            void main() {
                gl_FragColor = 0.25 * (tap(vPos + vec2(-uTap.x, -uTap.y)) + tap(vPos + vec2(uTap.x, -uTap.y)) +
                    tap(vPos + vec2(-uTap.x, uTap.y)) + tap(vPos + vec2(uTap.x, uTap.y)));
            }
        """
    }
}
