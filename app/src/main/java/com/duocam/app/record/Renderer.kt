package com.duocam.app.record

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
import android.view.Surface
import com.duocam.app.core.Dim
import com.duocam.app.core.Fraction
import com.duocam.app.core.cropFraction
import com.duocam.app.core.textureMatrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** An encoder input and the aspect ratio to cut from the upright frame (null = whole frame). */
class EncoderTarget(val surface: Surface, val size: Dim, val aspect: Float?)

/**
 * Owns the single camera stream. Every frame is drawn up to three times on the GPU:
 * encoder A, encoder B, viewfinder. All GL state lives on one thread.
 */
class Renderer {
    private val thread = HandlerThread("duocam-gl").apply { start() }
    val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var idle: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0

    private class Input(val texture: Int, val st: SurfaceTexture, val surface: Surface, val size: Dim)
    private class Output(val egl: EGLSurface, val size: Dim, val matrix: FloatArray)

    private var input: Input? = null
    private var preview: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewSize = Dim(1, 1)
    private var outputs = emptyList<Output>()
    private val stMatrix = FloatArray(16)
    private var clockOffset: Long? = null
    private var frameCount = 0L

    @Volatile var front = false
    @Volatile var sensorDegrees = 90
    @Volatile var displayDegrees = 0
    /** 2 = drop every other frame (thermal relief). */
    @Volatile var frameStride = 1

    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    init { handler.post { setUpEgl() } }

    /** Returns the surface the camera should write into. */
    fun createInput(size: Dim, onReady: (Surface) -> Unit) = handler.post {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER))
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES20.GL_LINEAR)
        for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T))
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES20.GL_CLAMP_TO_EDGE)
        val st = SurfaceTexture(ids[0])
        st.setDefaultBufferSize(size.width, size.height)
        val next = Input(ids[0], st, Surface(st), size)
        input = next
        clockOffset = null
        st.setOnFrameAvailableListener({ onFrame(next) }, handler)
        onReady(next.surface)
    }

    /** Called when the camera has finished with a surface. */
    fun releaseInput(surface: Surface) = handler.post {
        val old = input
        if (old != null && old.surface === surface) input = null
        surface.release()
    }

    fun setPreview(surface: Surface?, size: Dim) {
        val done = CountDownLatch(1)
        handler.post {
            if (preview != EGL14.EGL_NO_SURFACE) {
                makeCurrent(idle)
                EGL14.eglDestroySurface(display, preview)
                preview = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && surface.isValid) {
                preview = window(surface)
                previewSize = size
            }
            done.countDown()
        }
        // surfaceDestroyed must not return while we still draw into the surface.
        done.await(1, TimeUnit.SECONDS)
    }

    /** Starts feeding the encoders. Orientation is locked here for the whole clip. */
    fun startOutputs(targets: List<EncoderTarget>, deviceDegrees: Int, onError: (Exception) -> Unit) = handler.post {
        try {
            val source = input ?: error("Camera is not ready")
            val upright = source.size.rotated(sensorDegrees).rotated(deviceDegrees)
            outputs = targets.map {
                val crop = it.aspect?.let { a -> cropFraction(upright, a) } ?: Fraction(1f, 1f)
                Output(window(it.surface), it.size, textureMatrix(crop, deviceDegrees, front, false))
            }
        } catch (e: Exception) {
            onError(e)
        }
    }

    fun stopOutputs(then: () -> Unit) = handler.post {
        makeCurrent(idle)
        outputs.forEach { EGL14.eglDestroySurface(display, it.egl) }
        outputs = emptyList()
        frameStride = 1
        then()
    }

    private fun onFrame(source: Input) {
        if (input !== source) return
        makeCurrent(idle)
        source.st.updateTexImage()
        source.st.getTransformMatrix(stMatrix)
        // Sensor timestamps use different clock bases across devices; rebase onto nanoTime,
        // which is also what the audio track uses.
        val offset = clockOffset ?: (System.nanoTime() - source.st.timestamp).also { clockOffset = it }
        val time = source.st.timestamp + offset
        frameCount++
        if (frameCount % frameStride == 0L) {
            for (o in outputs) {
                makeCurrent(o.egl)
                draw(source.texture, o.size, o.matrix)
                EGLExt.eglPresentationTimeANDROID(display, o.egl, time)
                EGL14.eglSwapBuffers(display, o.egl)
            }
        }
        // Viewfinder last, so a slow display never delays the encoders' frames.
        if (preview != EGL14.EGL_NO_SURFACE) {
            makeCurrent(preview)
            draw(source.texture, previewSize, textureMatrix(Fraction(1f, 1f), displayDegrees, front, front))
            EGL14.eglSwapBuffers(display, preview)
        }
    }

    private fun draw(texture: Int, size: Dim, matrix: FloatArray) {
        GLES20.glViewport(0, 0, size.width, size.height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        val position = GLES20.glGetAttribLocation(program, "aPosition")
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uSt"), 1, false, stMatrix, 0)
        GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(program, "uCrop"), 1, false, matrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun makeCurrent(surface: EGLSurface) {
        EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    private fun window(surface: Surface): EGLSurface {
        val result = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(result != null && result != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        return result
    }

    private fun setUpEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "No EGL" }
        val recordable = 0x3142 // EGL_RECORDABLE_ANDROID
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, recordable, 1, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0)
        config = configs[0]
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        idle = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        makeCurrent(idle)
        program = buildProgram()
    }

    private fun buildProgram(): Int {
        fun shader(type: Int, code: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, code)
            GLES20.glCompileShader(id)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { GLES20.glGetShaderInfoLog(id) }
            return id
        }
        val vertex = """
            attribute vec2 aPosition;
            uniform mat4 uSt;
            uniform mat3 uCrop;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vec3 p = uCrop * vec3(aPosition * 0.5 + 0.5, 1.0);
                vTex = (uSt * vec4(p.xy, 0.0, 1.0)).xy;
            }
        """
        val fragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTexture;
            void main() { gl_FragColor = texture2D(sTexture, vTex); }
        """
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, shader(GLES20.GL_VERTEX_SHADER, vertex))
        GLES20.glAttachShader(id, shader(GLES20.GL_FRAGMENT_SHADER, fragment))
        GLES20.glLinkProgram(id)
        return id
    }
}
