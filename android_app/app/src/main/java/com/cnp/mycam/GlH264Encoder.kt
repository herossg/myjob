package com.cnp.mycam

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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class GlH264Encoder(
    private val outputWidth: Int,
    private val outputHeight: Int,
    private val cameraWidth: Int,
    private val cameraHeight: Int,
    private val fps: Int,
    private val bitRate: Int,
    private val rotationDegrees: Int,
    private val mirrorHorizontal: Boolean,
    private val previewSurface: Surface?,
    private val previewWidth: Int,
    private val previewHeight: Int,
    private val previewRotationDegrees: Int,
    private val previewMirrorHorizontal: Boolean,
    private val previewMirrorVertical: Boolean,
    private val chunkStore: H264ChunkStore,
) {
    private val encoder = SurfaceH264Encoder(outputWidth, outputHeight, fps, bitRate, chunkStore)
    private val renderThread = HandlerThread("MyCam-GL-H264")
    private val framePosted = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val textureMatrix = FloatArray(16)

    private lateinit var handler: Handler
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var positionHandle = 0
    private var textureCoordHandle = 0
    private var textureMatrixHandle = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private val vertexBuffer = floatBufferOf(
        -1f, -1f,
        1f, -1f,
        -1f, 1f,
        1f, 1f,
    )
    private val encoderTextureBuffer = floatBufferOf(*textureCoordinates(rotationDegrees, mirrorHorizontal, false))
    private val previewTextureBuffer = floatBufferOf(
        *textureCoordinates(previewRotationDegrees, previewMirrorHorizontal, previewMirrorVertical),
    )

    fun start(): Surface {
        encoder.start()
        renderThread.start()
        handler = Handler(renderThread.looper)

        val latch = CountDownLatch(1)
        var startupError: Throwable? = null
        handler.post {
            try {
                initGl()
                running.set(true)
            } catch (error: Throwable) {
                startupError = error
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        startupError?.let {
            stop()
            throw it
        }
        return cameraSurface ?: throw IllegalStateException("GL 카메라 Surface를 만들 수 없습니다.")
    }

    fun requestKeyFrame() {
        encoder.requestKeyFrame()
    }

    fun stop() {
        running.set(false)
        if (::handler.isInitialized) {
            val latch = CountDownLatch(1)
            handler.post {
                try {
                    releaseGl()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(700, TimeUnit.MILLISECONDS)
        }
        renderThread.quitSafely()
        try {
            renderThread.join(700)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        encoder.stop()
    }

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL display를 열 수 없습니다." }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "EGL 초기화에 실패했습니다." }

        val config = chooseConfig()
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "EGL context를 만들 수 없습니다." }

        encoderEglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            config,
            encoder.inputSurface,
            intArrayOf(EGL14.EGL_NONE),
            0,
        )
        check(encoderEglSurface != EGL14.EGL_NO_SURFACE) { "인코더 EGL surface를 만들 수 없습니다." }
        if (previewSurface != null && previewWidth > 0 && previewHeight > 0) {
            previewEglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay,
                config,
                previewSurface,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
        }
        makeCurrent(encoderEglSurface)

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        textureCoordHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
        textureMatrixHandle = GLES20.glGetUniformLocation(program, "uTextureMatrix")

        textureId = createExternalTexture()
        surfaceTexture = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(cameraWidth, cameraHeight)
            setOnFrameAvailableListener({
                if (running.get() && framePosted.compareAndSet(false, true)) {
                    handler.post {
                        framePosted.set(false)
                        drawLatestFrame()
                    }
                }
            }, handler)
        }
        cameraSurface = Surface(surfaceTexture)
    }

    private fun chooseConfig(): EGLConfig {
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(eglDisplay, attributes, 0, configs, 0, configs.size, count, 0)) {
            "EGL config 선택에 실패했습니다."
        }
        return configs[0] ?: throw IllegalStateException("EGL config가 없습니다.")
    }

    private fun drawLatestFrame() {
        if (!running.get()) return
        val texture = surfaceTexture ?: return
        try {
            texture.updateTexImage()
            texture.getTransformMatrix(textureMatrix)

            val timestampNs = texture.timestamp.takeIf { it > 0L } ?: System.nanoTime()
            renderToSurface(encoderEglSurface, outputWidth, outputHeight, encoderTextureBuffer)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, timestampNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)

            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                renderToSurface(previewEglSurface, previewWidth, previewHeight, previewTextureBuffer)
                EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
            }
        } catch (_: Throwable) {
            // Dropping a GL frame is safer than breaking the camera session.
        }
    }

    private fun renderToSurface(surface: EGLSurface, width: Int, height: Int, textureCoordinates: FloatBuffer) {
        if (surface == EGL14.EGL_NO_SURFACE || width <= 0 || height <= 0) return
        makeCurrent(surface)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        textureCoordinates.position(0)
        GLES20.glEnableVertexAttribArray(textureCoordHandle)
        GLES20.glVertexAttribPointer(textureCoordHandle, 2, GLES20.GL_FLOAT, false, 0, textureCoordinates)
        GLES20.glUniformMatrix4fv(textureMatrixHandle, 1, false, textureMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun releaseGl() {
        cameraSurface?.release()
        cameraSurface = null
        surfaceTexture?.release()
        surfaceTexture = null

        if (textureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT,
            )
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun makeCurrent(surface: EGLSurface) {
        check(EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) {
            "EGL context 활성화에 실패했습니다."
        }
    }

    private fun createExternalTexture(): Int {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        val id = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return id
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val programId = GLES20.glCreateProgram()
        GLES20.glAttachShader(programId, vertexShader)
        GLES20.glAttachShader(programId, fragmentShader)
        GLES20.glLinkProgram(programId)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(programId, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(programId)
            GLES20.glDeleteProgram(programId)
            throw IllegalStateException("GL program link 실패: $log")
        }
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        return programId
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compileStatus = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compileStatus, 0)
        if (compileStatus[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("GL shader compile 실패: $log")
        }
        return shader
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            uniform mat4 uTextureMatrix;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = aPosition;
                vTextureCoord = (uTextureMatrix * aTextureCoord).xy;
            }
        """.trimIndent()

        private val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """.trimIndent()

        private fun textureCoordinates(
            rotationDegrees: Int,
            mirrorHorizontal: Boolean,
            mirrorVertical: Boolean,
        ): FloatArray {
            var coordinates = when (((rotationDegrees % 360) + 360) % 360) {
                90 -> floatArrayOf(
                    0f, 0f,
                    0f, 1f,
                    1f, 0f,
                    1f, 1f,
                )
                180 -> floatArrayOf(
                    1f, 0f,
                    0f, 0f,
                    1f, 1f,
                    0f, 1f,
                )
                270 -> floatArrayOf(
                    1f, 0f,
                    1f, 1f,
                    0f, 0f,
                    0f, 1f,
                )
                else -> floatArrayOf(
                    0f, 0f,
                    1f, 0f,
                    0f, 1f,
                    1f, 1f,
                )
            }

            if (mirrorHorizontal) {
                coordinates = floatArrayOf(
                    coordinates[2],
                    coordinates[3],
                    coordinates[0],
                    coordinates[1],
                    coordinates[6],
                    coordinates[7],
                    coordinates[4],
                    coordinates[5],
                )
            }
            if (mirrorVertical) {
                coordinates = floatArrayOf(
                    coordinates[4],
                    coordinates[5],
                    coordinates[6],
                    coordinates[7],
                    coordinates[0],
                    coordinates[1],
                    coordinates[2],
                    coordinates[3],
                )
            }
            return coordinates
        }

        private fun floatBufferOf(vararg values: Float): FloatBuffer {
            return ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(values)
                    position(0)
                }
        }

    }
}
