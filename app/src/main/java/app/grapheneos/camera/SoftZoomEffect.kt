package app.grapheneos.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor

private const val TAG = "SoftZoom"

/**
 * Extra digital zoom on top of the hardware zoom: the camera frames are drawn through an OpenGL
 * pass that crops the center of the image and scales it up, for the preview and for video.
 * Photos are cropped separately in ImageSaver.
 */
class SoftZoomEffect private constructor(
    targets: Int,
    val processor: SoftZoomProcessor,
) : CameraEffect(
    targets,
    processor.executor,
    processor,
    { throwable -> Log.e(TAG, "effect error", throwable) }
) {
    constructor(targets: Int) : this(targets, SoftZoomProcessor())
}

class SoftZoomProcessor : SurfaceProcessor, SurfaceTexture.OnFrameAvailableListener {
    private val thread = HandlerThread("SoftZoomGL").also { it.start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }

    /** Extra zoom factor (1 = none). Read on every frame. */
    @Volatile
    var zoom = 1f

    private var released = false

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var glReady = false

    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uTexMatrix = 0
    private var oesTexture = 0

    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null

    private class Output(val eglSurface: EGLSurface)

    private val outputs = LinkedHashMap<SurfaceOutput, Output>()

    private val stMatrix = FloatArray(16)
    private val outMatrix = FloatArray(16)
    private val zoomMatrix = FloatArray(16)
    private val finalMatrix = FloatArray(16)

    private val posBuffer: FloatBuffer = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val texBuffer: FloatBuffer = floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    override fun onInputSurface(request: SurfaceRequest) {
        if (released) {
            request.willNotProvideSurface()
            return
        }
        try {
            initGl()
        } catch (e: Exception) {
            Log.e(TAG, "GL init failed", e)
            request.willNotProvideSurface()
            return
        }

        val st = SurfaceTexture(oesTexture)
        st.setDefaultBufferSize(request.resolution.width, request.resolution.height)
        st.setOnFrameAvailableListener(this, handler)
        val surface = Surface(st)
        surfaceTexture = st
        inputSurface = surface

        request.provideSurface(surface, executor) {
            st.setOnFrameAvailableListener(null)
            st.release()
            surface.release()
            if (surfaceTexture === st) {
                surfaceTexture = null
                inputSurface = null
            }
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released || !glReady) {
            surfaceOutput.close()
            return
        }
        val surface = surfaceOutput.getSurface(executor) { event ->
            if (event.eventCode == SurfaceOutput.Event.EVENT_REQUEST_CLOSE) {
                removeOutput(surfaceOutput)
                surfaceOutput.close()
            }
        }
        val eglSurface = EGL14.eglCreateWindowSurface(
            display, config, surface, intArrayOf(EGL14.EGL_NONE), 0
        )
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreateWindowSurface failed: ${EGL14.eglGetError()}")
            surfaceOutput.close()
            return
        }
        outputs[surfaceOutput] = Output(eglSurface)
    }

    private fun removeOutput(surfaceOutput: SurfaceOutput) {
        val out = outputs.remove(surfaceOutput) ?: return
        if (glReady) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            EGL14.eglDestroySurface(display, out.eglSurface)
        }
    }

    override fun onFrameAvailable(texture: SurfaceTexture) {
        if (released || !glReady) return
        val st = surfaceTexture ?: return
        if (st !== texture) return

        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        try {
            st.updateTexImage()
        } catch (e: Exception) {
            Log.w(TAG, "updateTexImage failed", e)
            return
        }
        st.getTransformMatrix(stMatrix)
        val timestamp = st.timestamp

        // The crop happens in the output's own orientation, before the transform that maps it
        // back onto the camera texture, so it is independent of the sensor rotation or mirroring.
        val z = zoom.coerceAtLeast(1f)
        Matrix.setIdentityM(zoomMatrix, 0)
        Matrix.translateM(zoomMatrix, 0, 0.5f, 0.5f, 0f)
        Matrix.scaleM(zoomMatrix, 0, 1f / z, 1f / z, 1f)
        Matrix.translateM(zoomMatrix, 0, -0.5f, -0.5f, 0f)

        for ((output, out) in outputs) {
            output.updateTransformMatrix(outMatrix, stMatrix)
            Matrix.multiplyMM(finalMatrix, 0, outMatrix, 0, zoomMatrix, 0)

            EGL14.eglMakeCurrent(display, out.eglSurface, out.eglSurface, context)
            GLES20.glViewport(0, 0, output.size.width, output.size.height)
            draw(finalMatrix)
            EGLExt.eglPresentationTimeANDROID(display, out.eglSurface, timestamp)
            EGL14.eglSwapBuffers(display, out.eglSurface)
        }
    }

    private fun draw(texMatrix: FloatArray) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)

        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, posBuffer)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
    }

    private fun initGl() {
        if (glReady) return

        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }

        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "no EGL config"
        }
        config = configs[0]

        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        pbuffer = EGL14.eglCreatePbufferSurface(
            display, config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "eglMakeCurrent failed" }

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTexture = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        glReady = true
    }

    /** Frees everything. Called some time after the camera was unbound. */
    fun releaseLater() {
        handler.postDelayed({ doRelease() }, 1500)
    }

    private fun doRelease() {
        if (released) return
        released = true

        if (glReady) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            for ((output, out) in outputs) {
                EGL14.eglDestroySurface(display, out.eglSurface)
                output.close()
            }
            outputs.clear()
            surfaceTexture?.setOnFrameAvailableListener(null)
            GLES20.glDeleteTextures(1, intArrayOf(oesTexture), 0)
            GLES20.glDeleteProgram(program)
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            EGL14.eglDestroySurface(display, pbuffer)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            glReady = false
        }
        thread.quitSafely()
    }

    private companion object {
        const val VERTEX_SHADER = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = aPos;
                vTex = (uTexMatrix * aTex).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() {
                gl_FragColor = texture2D(sTex, vTex);
            }
        """

        fun floatBuffer(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer().also {
                    it.put(values)
                    it.position(0)
                }

        fun buildProgram(vertex: String, fragment: String): Int {
            val vs = compile(GLES20.GL_VERTEX_SHADER, vertex)
            val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glLinkProgram(program)
            val status = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { "link failed: " + GLES20.glGetProgramInfoLog(program) }
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            return program
        }

        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) {
                "shader compile failed: " + GLES20.glGetShaderInfoLog(shader)
            }
            return shader
        }
    }
}
