package com.hinnka.mycamera.lut

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.util.Size
import android.view.Surface

/** Owns the Camera2 output across recordings. All EGL operations run on VideoRender. */
internal class PersistentOesVideoInput(
    val inputSize: Size,
    val is10BitConfig: Boolean,
    val cameraId: String,
) {
    val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private set
    private var pbuffer = EGL14.EGL_NO_SURFACE
    private val config: EGLConfig
    private var texture = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var initializedDisplay = false

    val cameraTextureId get() = texture
    val cameraSurfaceTexture get() = checkNotNull(surfaceTexture)
    val cameraSurface get() = checkNotNull(surface)

    init {
        try {
            val version = IntArray(2)
            check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, version, 0, version, 1))
            initializedDisplay = true
            config = chooseRecordableVideoConfig(display, is10BitConfig, needsPbuffer = true)
                ?: error("No recordable window/pbuffer EGL config for input depth")
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
            )
            check(context != EGL14.EGL_NO_CONTEXT)
            pbuffer = EGL14.eglCreatePbufferSurface(
                display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
            )
            check(pbuffer != EGL14.EGL_NO_SURFACE && makeCurrent(pbuffer))
            texture = GlUtils.createOESTexture()
            check(texture != 0)
            surfaceTexture = SurfaceTexture(texture).also {
                it.setDefaultBufferSize(inputSize.width, inputSize.height)
            }
            surface = Surface(cameraSurfaceTexture)
        } catch (e: RuntimeException) {
            release()
            throw e
        }
    }

    fun drainStaleFrames() {
        check(makeCurrent(pbuffer))
        // SurfaceTexture latches the latest queued image and drops older queued images.
        cameraSurfaceTexture.updateTexImage()
    }

    fun attachEncoderSurface(surface: Surface): EGLSurface {
        val window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (window != EGL14.EGL_NO_SURFACE && makeCurrent(window)) return window
        val error = EGL14.eglGetError()
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
        throw VideoEglSurfaceException("Cannot attach the encoder window: EGL error 0x${error.toString(16)}")
    }

    fun detachEncoderSurface(window: EGLSurface) {
        setFrameListener(null)
        makeCurrent(pbuffer)
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
    }

    fun setFrameListener(listener: (() -> Unit)?) {
        surfaceTexture?.setOnFrameAvailableListener(listener?.let { block ->
            SurfaceTexture.OnFrameAvailableListener { block() }
        })
    }

    fun release() {
        setFrameListener(null)
        surface?.release()
        surface = null
        surfaceTexture?.release()
        surfaceTexture = null
        if (pbuffer != EGL14.EGL_NO_SURFACE && makeCurrent(pbuffer) && texture != 0) {
            GlUtils.deleteTexture(texture)
        }
        if (!initializedDisplay) return
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
        initializedDisplay = false
    }

    private fun makeCurrent(surface: EGLSurface): Boolean = EGL14.eglMakeCurrent(display, surface, surface, context)
}

internal class VideoEglSurfaceException(message: String) : IllegalStateException(message)

internal fun chooseRecordableVideoConfig(
    display: EGLDisplay,
    tenBit: Boolean,
    needsPbuffer: Boolean = false,
): EGLConfig? {
    val bits = if (tenBit) 10 else 8
    val alpha = if (tenBit) 2 else 8
    val surfaceType = EGL14.EGL_WINDOW_BIT or if (needsPbuffer) EGL14.EGL_PBUFFER_BIT else 0
    for (versionBit in intArrayOf(0x0040, EGL14.EGL_OPENGL_ES2_BIT)) {
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, bits, EGL14.EGL_GREEN_SIZE, bits, EGL14.EGL_BLUE_SIZE, bits,
            EGL14.EGL_ALPHA_SIZE, alpha, EGL14.EGL_RENDERABLE_TYPE, versionBit,
            EGL14.EGL_SURFACE_TYPE, surfaceType, 0x3142, 1, EGL14.EGL_NONE,
        )
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attributes, 0, null, 0, 0, count, 0)) continue
        val configs = arrayOfNulls<EGLConfig>(count[0])
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, configs.size, count, 0)) continue
        val value = IntArray(1)
        return configs.firstOrNull { config ->
            config != null &&
                EGL14.eglGetConfigAttrib(display, config, EGL14.EGL_RED_SIZE, value, 0) && value[0] == bits &&
                EGL14.eglGetConfigAttrib(display, config, EGL14.EGL_GREEN_SIZE, value, 0) && value[0] == bits &&
                EGL14.eglGetConfigAttrib(display, config, EGL14.EGL_BLUE_SIZE, value, 0) && value[0] == bits &&
                EGL14.eglGetConfigAttrib(display, config, EGL14.EGL_ALPHA_SIZE, value, 0) && value[0] == alpha
        } ?: continue
    }
    return null
}
