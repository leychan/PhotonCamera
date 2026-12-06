package com.hinnka.mycamera.livephoto

import android.opengl.EGL14
import android.opengl.EGL15
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.EGLSync
import android.opengl.GLES30
import android.opengl.Matrix
import android.view.Surface
import com.hinnka.mycamera.lut.GlUtils
import com.hinnka.mycamera.lut.GlUtils.compileShader
import com.hinnka.mycamera.lut.LutConfig
import com.hinnka.mycamera.lut.Shaders
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.video.VideoEncoderColorConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * GL 纹理编码渲染引擎
 *
 * 专门负责将纹理(GL_TEXTURE_2D)渲染到 MediaCodec 的 InputSurface。
 * 此类仅由 Live Photo 使用；常规视频使用独立 Camera2 SurfaceTexture 和
 * RealtimeVideoRenderer，不再消费屏幕预览纹理。
 */
class HardwareLutVideoRenderer(
    private var width: Int,
    private var height: Int,
    lutConfig: LutConfig?, // 保留参数以兼容现有调用
    colorRecipeParams: ColorRecipeParams?, // 保留参数
    private val encoderColorConfig: VideoEncoderColorConfig = VideoEncoderColorConfig.sdrDisplay()
) {
    companion object {
        private const val TAG = "HardwareLutVideoRenderer"

        private val VERTEX_SHADER_HOMOGRAPHY = """
            #version 300 es
            in vec4 aPosition;
            in vec2 aTexCoord;
            out vec2 vNdcCoord;
            void main() {
                gl_Position = aPosition;
                vNdcCoord = aTexCoord * 2.0 - 1.0;
            }
        """.trimIndent()

        private val FRAGMENT_SHADER_HOMOGRAPHY_2D = """
            #version 300 es
            precision highp float;
            precision highp int;
            precision highp sampler2D;
            in vec2 vNdcCoord;
            out vec4 fragColor;
            uniform highp sampler2D uCameraTexture;
            uniform highp mat3 uHomography;
            uniform highp vec2 uSourceSize;
            uniform highp vec2 uSourceInvSize;
            uniform highp ivec2 uSourceSizeInt;
            uniform int uSampleMode;
            uniform float uCasStrength;

            vec3 fetchPixel(ivec2 p) {
                return texelFetch(uCameraTexture, clamp(p, ivec2(0), uSourceSizeInt - 1), 0).rgb;
            }

            vec3 sharpen(vec3 base, vec3 c, vec3 n, vec3 s, vec3 e, vec3 w) {
                vec3 lo = min(c, min(min(n,s), min(e,w)));
                vec3 hi = max(c, max(max(n,s), max(e,w)));
                if (uCasStrength <= 0.001) return clamp(base, lo, hi);
                float amplitude = clamp(min(lo.g, 1.0-hi.g) / max(hi.g, 1e-4), 0.0, 1.0);
                float k = -mix(0.125, 0.20, uCasStrength) * sqrt(amplitude);
                vec3 detail = k * (n + s + e + w - 4.0*c) / (1.0 + 4.0*k);
                return clamp(clamp(base, lo, hi) + detail, lo, hi);
            }

            // Combine the two positive cubic weights in one hardware-linear sample per axis.
            void cubicAxis(float pos, float invSize, out vec3 coord, out vec3 weights) {
                float center = floor(pos - 0.5) + 0.5;
                float f = pos - center;
                float w0 = f * (-0.5 + f * (1.0 - 0.5*f));
                float w1 = 1.0 + f*f * (-2.5 + 1.5*f);
                float w2 = f * (0.5 + f * (2.0 - 1.5*f));
                float w3 = 0.5*f*f*(f-1.0);
                weights = vec3(w0, w1+w2, w3);
                coord = (center + vec3(-1.0, w2 / weights.y, 2.0)) * invSize;
            }

            vec3 sampleCubic(vec2 uv) {
                vec2 pos = uv * uSourceSize;
                vec3 x, y, wx, wy;
                cubicAxis(pos.x, uSourceInvSize.x, x, wx);
                cubicAxis(pos.y, uSourceInvSize.y, y, wy);
                vec3 nw = texture(uCameraTexture, vec2(x.x,y.x)).rgb;
                vec3 n  = texture(uCameraTexture, vec2(x.y,y.x)).rgb;
                vec3 ne = texture(uCameraTexture, vec2(x.z,y.x)).rgb;
                vec3 w  = texture(uCameraTexture, vec2(x.x,y.y)).rgb;
                vec3 c  = texture(uCameraTexture, vec2(x.y,y.y)).rgb;
                vec3 e  = texture(uCameraTexture, vec2(x.z,y.y)).rgb;
                vec3 sw = texture(uCameraTexture, vec2(x.x,y.z)).rgb;
                vec3 s  = texture(uCameraTexture, vec2(x.y,y.z)).rgb;
                vec3 se = texture(uCameraTexture, vec2(x.z,y.z)).rgb;
                vec3 base = wy.x*(wx.x*nw+wx.y*n+wx.z*ne) +
                            wy.y*(wx.x*w +wx.y*c+wx.z*e ) +
                            wy.z*(wx.x*sw+wx.y*s+wx.z*se);
                return sharpen(base, c, n, s, e, w);
            }
            void main() {
                vec3 projected = uHomography * vec3(vNdcCoord, 1.0);
                vec2 uv = (projected.xy / projected.z) * 0.5 + 0.5;
                vec3 rgb;
                if (uSampleMode == 0) {
                    ivec2 p = ivec2(floor(uv * uSourceSize));
                    vec3 c = fetchPixel(p);
                    rgb = c;
                    if (uCasStrength > 0.001) {
                        rgb = sharpen(c, c, fetchPixel(p+ivec2(0,1)), fetchPixel(p-ivec2(0,1)),
                                      fetchPixel(p+ivec2(1,0)), fetchPixel(p-ivec2(1,0)));
                    }
                } else {
                    rgb = sampleCubic(uv);
                }
                fragColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
            }
        """.trimIndent()
    }

    // EGL
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    // OpenGL
    private var shaderProgram: Int = 0
    private var vertexBuffer: FloatBuffer? = null
    private var texCoordBuffer: FloatBuffer? = null
    private var horizontalMirrorTexCoordBuffer: FloatBuffer? = null
    private var verticalMirrorTexCoordBuffer: FloatBuffer? = null
    private var indexBuffer: ShortBuffer? = null

    // Cached locations
    private var uHomographyLoc = -1
    private var uSourceSizeLoc = -1
    private var uSourceInvSizeLoc = -1
    private var uSourceSizeIntLoc = -1
    private var uSampleModeLoc = -1
    private var uCasStrengthLoc = -1
    private var uCameraTextureLoc = -1
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1

    var contextLost = false
        private set
    var surfaceFailed = false
        private set
    private var recordableConfig: EGLConfig? = null
    private var isInitialized = false

    // 空实现，不再需要
    fun updateConfig(lutConfig: LutConfig?, colorRecipeParams: ColorRecipeParams?) {
        // no-op
    }

    /**
     * 初始化 EGL 环境并绑定到输出 Surface
     * @param surface 目标 Surface (MediaCodec Input Surface)
     * @param sharedContext 共享上下文 (主渲染线程的 Context)
     * @param sharedDisplay 共享显示 (主渲染线程使用的 Display)
     */
    fun initialize(surface: Surface, sharedContext: EGLContext, sharedDisplay: EGLDisplay): Boolean {
        if (isInitialized) return true
        PLog.d(TAG, "Initializing with sharedContext: $sharedContext, sharedDisplay: $sharedDisplay")
        
        // The preview owns and initializes this display. Sharing requires its exact EGLDisplay.
        if (sharedDisplay == EGL14.EGL_NO_DISPLAY) return false
        eglDisplay = sharedDisplay

        val eglConfig = chooseRecordableConfig() ?: run {
            PLog.e(TAG, "Failed to choose EGL config for ${encoderColorConfig.debugName}")
            return false
        }

        eglContext = EGL14.eglCreateContext(
            eglDisplay, eglConfig, sharedContext,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            val error = EGL14.eglGetError()
            PLog.e(TAG, "eglCreateContext failed: 0x${Integer.toHexString(error)}. Context sharing failed.")
            return false
        }

        recordableConfig = eglConfig
        if (!reattachSurface(surface, width, height)) return false
        initGL()
        if (shaderProgram == 0) return false
        // This context uses exactly one program. Defer its deletion until context destruction,
        // including when the last codec surface has already been detached.
        GLES30.glUseProgram(shaderProgram)
        GLES30.glDeleteProgram(shaderProgram)
        isInitialized = true
        PLog.d(
            TAG,
            "EGL initialized successfully. sharedDisplay=${sharedDisplay != EGL14.EGL_NO_DISPLAY}, " +
                "surfaceConfig=${encoderColorConfig.debugName}, prefer10Bit=${encoderColorConfig.prefer10BitInputSurface}"
        )
        return true
    }

    /** The codec owns its producer surface. Detach it before stopping the codec. */
    fun detachSurface() {
        if (eglSurface == EGL14.EGL_NO_SURFACE) return
        if (EGL14.eglGetCurrentContext() == eglContext) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        }
        EGL14.eglDestroySurface(eglDisplay, eglSurface)
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    fun reattachSurface(surface: Surface, width: Int, height: Int): Boolean {
        val config = recordableConfig ?: return false
        detachSurface()
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            noteSurfaceFailure("eglCreateWindowSurface")
            return false
        }
        if (!makeCurrent()) {
            detachSurface()
            return false
        }
        surfaceFailed = false
        this.width = width
        this.height = height
        return true
    }

    private fun chooseRecordableConfig(): EGLConfig? {
        if (encoderColorConfig.prefer10BitInputSurface) {
            chooseConfig(buildRecordableConfigAttribs(redSize = 10, greenSize = 10, blueSize = 10, alphaSize = 2))
                ?.also {
                    PLog.i(TAG, "Using 10-bit EGL config for ${encoderColorConfig.debugName}")
                    return it
                }
            PLog.w(TAG, "10-bit EGL config unavailable, falling back to 8-bit recordable surface")
        }
        return chooseConfig(buildRecordableConfigAttribs(redSize = 8, greenSize = 8, blueSize = 8, alphaSize = 8))
    }

    private fun chooseConfig(configAttribs: IntArray): EGLConfig? {
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val success = EGL14.eglChooseConfig(
            eglDisplay,
            configAttribs,
            0,
            configs,
            0,
            1,
            numConfigs,
            0
        )
        if (!success || numConfigs[0] <= 0) {
            return null
        }
        return configs[0]
    }

    private fun buildRecordableConfigAttribs(
        redSize: Int,
        greenSize: Int,
        blueSize: Int,
        alphaSize: Int
    ): IntArray {
        return intArrayOf(
            EGL14.EGL_RED_SIZE, redSize,
            EGL14.EGL_GREEN_SIZE, greenSize,
            EGL14.EGL_BLUE_SIZE, blueSize,
            EGL14.EGL_ALPHA_SIZE, alphaSize,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
    }

    private fun noteSurfaceFailure(operation: String) {
        val error = EGL14.eglGetError()
        surfaceFailed = true
        if (error == EGL14.EGL_CONTEXT_LOST || error == EGL14.EGL_BAD_CONTEXT) contextLost = true
        PLog.e(TAG, "$operation failed: 0x${Integer.toHexString(error)}")
    }

    private fun makeCurrent(): Boolean {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                noteSurfaceFailure("eglMakeCurrent")
                return false
            }
            return true
        }
        return false
    }

    private fun initGL() {
        // 使用透视单应性 2D 采样 Shader（零额外 Pass 支持 3 轴 EIS 透视防抖）
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER_HOMOGRAPHY)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_HOMOGRAPHY_2D)
        if (vs == 0 || fs == 0) {
            PLog.e(TAG, "Failed to compile video homography shaders")
            return
        }

        shaderProgram = GlUtils.linkProgram(vs, fs)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (shaderProgram == 0) {
            PLog.e(TAG, "Failed to link video homography program")
            return
        }

        uHomographyLoc = GLES30.glGetUniformLocation(shaderProgram, "uHomography")
        uSourceSizeLoc = GLES30.glGetUniformLocation(shaderProgram, "uSourceSize")
        uSourceInvSizeLoc = GLES30.glGetUniformLocation(shaderProgram, "uSourceInvSize")
        uSourceSizeIntLoc = GLES30.glGetUniformLocation(shaderProgram, "uSourceSizeInt")
        uSampleModeLoc = GLES30.glGetUniformLocation(shaderProgram, "uSampleMode")
        uCasStrengthLoc = GLES30.glGetUniformLocation(shaderProgram, "uCasStrength")
        uCameraTextureLoc = GLES30.glGetUniformLocation(shaderProgram, "uCameraTexture")
        aPositionLoc = GLES30.glGetAttribLocation(shaderProgram, "aPosition")
        aTexCoordLoc = GLES30.glGetAttribLocation(shaderProgram, "aTexCoord")

        // 准备顶点数据
        vertexBuffer = ByteBuffer.allocateDirect(Shaders.FULL_QUAD_VERTICES.size * 4).run {
            order(ByteOrder.nativeOrder()).asFloatBuffer().put(Shaders.FULL_QUAD_VERTICES).apply { position(0) }
        }
        texCoordBuffer = ByteBuffer.allocateDirect(Shaders.TEXTURE_COORDS.size * 4).run {
            order(ByteOrder.nativeOrder()).asFloatBuffer().put(Shaders.TEXTURE_COORDS).apply { position(0) }
        }
        horizontalMirrorTexCoordBuffer = ByteBuffer.allocateDirect(HORIZONTAL_MIRROR_TEXTURE_COORDS.size * 4).run {
            order(ByteOrder.nativeOrder()).asFloatBuffer().put(HORIZONTAL_MIRROR_TEXTURE_COORDS).apply { position(0) }
        }
        verticalMirrorTexCoordBuffer = ByteBuffer.allocateDirect(VERTICAL_MIRROR_TEXTURE_COORDS.size * 4).run {
            order(ByteOrder.nativeOrder()).asFloatBuffer().put(VERTICAL_MIRROR_TEXTURE_COORDS).apply { position(0) }
        }
        indexBuffer = ByteBuffer.allocateDirect(Shaders.DRAW_ORDER.size * 2).run {
            order(ByteOrder.nativeOrder()).asShortBuffer().put(Shaders.DRAW_ORDER).apply { position(0) }
        }
    }

    /**
     * 渲染一帧
     * @param textureId 2D 纹理 ID (GL_TEXTURE_2D)
     */
    fun renderFrame(
        textureId: Int,
        stMatrix: FloatArray,
        sourceWidth: Int,
        sourceHeight: Int,
        useDirectPassthrough: Boolean,
        casStrength: Float,
        onGpuRead: (EGLSync) -> Unit,
        timestampUs: Long,
        mirrorHorizontally: Boolean = false,
        mirrorVertically: Boolean = false,
        homography: FloatArray = LivePhotoGyroStabilizer.IDENTITY_HOMOGRAPHY,
        fenceSync: EGLSync? = null,
    ) {
        if (!isInitialized || textureId == 0 || shaderProgram == 0) return

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            val currentContext = EGL14.eglGetCurrentContext()
            if (currentContext != eglContext) {
                if (!makeCurrent()) return
            }
        } else {
            return
        }

        if (fenceSync != null && fenceSync != EGL15.EGL_NO_SYNC) {
            if (!EGL15.eglWaitSync(eglDisplay, fenceSync, 0)) {
                if (EGL15.eglClientWaitSync(eglDisplay, fenceSync, 0, 50_000_000L) != EGL15.EGL_CONDITION_SATISFIED) return
            }
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(shaderProgram)

        GLES30.glUniform2i(uSourceSizeIntLoc, sourceWidth, sourceHeight)
        GLES30.glUniform2f(uSourceSizeLoc, sourceWidth.toFloat(), sourceHeight.toFloat())
        GLES30.glUniform2f(uSourceInvSizeLoc, 1f / sourceWidth, 1f / sourceHeight)
        GLES30.glUniform1i(uSampleModeLoc, if (useDirectPassthrough) 0 else 1)
        GLES30.glUniform1f(uCasStrengthLoc, casStrength)

        if (uHomographyLoc != -1) {
            val safeHomography = if (homography.size == 9) homography else LivePhotoGyroStabilizer.IDENTITY_HOMOGRAPHY
            GLES30.glUniformMatrix3fv(uHomographyLoc, 1, false, safeHomography, 0)
        }

        // 绑定 2D 纹理
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        if (uCameraTextureLoc != -1) GLES30.glUniform1i(uCameraTextureLoc, 0)

        // 绘制
        if (aPositionLoc != -1) {
            GLES30.glEnableVertexAttribArray(aPositionLoc)
            GLES30.glVertexAttribPointer(aPositionLoc, 2, GLES30.GL_FLOAT, false, 0, vertexBuffer)
        }
        if (aTexCoordLoc != -1) {
            val textureCoordinates = when {
                mirrorHorizontally -> horizontalMirrorTexCoordBuffer
                mirrorVertically -> verticalMirrorTexCoordBuffer
                else -> texCoordBuffer
            }
            GLES30.glEnableVertexAttribArray(aTexCoordLoc)
            GLES30.glVertexAttribPointer(aTexCoordLoc, 2, GLES30.GL_FLOAT, false, 0, textureCoordinates)
        }

        indexBuffer?.let {
            it.position(0)
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, 6, GLES30.GL_UNSIGNED_SHORT, it)
        }

        if (aPositionLoc != -1) GLES30.glDisableVertexAttribArray(aPositionLoc)
        if (aTexCoordLoc != -1) GLES30.glDisableVertexAttribArray(aTexCoordLoc)

        // Transfer a completion fence back with the lease so the producer never overwrites an in-flight read.
        val readFence = EGL15.eglCreateSync(eglDisplay, EGL15.EGL_SYNC_FENCE, longArrayOf(EGL14.EGL_NONE.toLong()), 0)
        if (readFence != null && readFence != EGL15.EGL_NO_SYNC) {
            GLES30.glFlush()
            onGpuRead(readFence)
        } else {
            EGL14.eglWaitClient()
        }
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, timestampUs * 1000)
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            noteSurfaceFailure("eglSwapBuffers")
        }
    }

    fun release() {
        detachSurface()
        if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
        recordableConfig = null
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        shaderProgram = 0
        isInitialized = false
    }

}

private val HORIZONTAL_MIRROR_TEXTURE_COORDS = floatArrayOf(
    1.0f, 0.0f,
    0.0f, 0.0f,
    1.0f, 1.0f,
    0.0f, 1.0f
)

private val VERTICAL_MIRROR_TEXTURE_COORDS = floatArrayOf(
    0.0f, 1.0f,
    1.0f, 1.0f,
    0.0f, 0.0f,
    1.0f, 0.0f
)
