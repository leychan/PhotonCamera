package com.hinnka.mycamera.lut

import android.content.Context
import android.graphics.Bitmap
import android.hardware.DataSpace
import com.hinnka.mycamera.stabilization.StabilizationImageReader.AcquiredImage
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.Matrix
import android.util.Size
import android.view.Surface
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.stabilization.DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD
import com.hinnka.mycamera.stabilization.RealtimeStabilizationCoordinator
import com.hinnka.mycamera.stabilization.StabilizationUseCase
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.video.VideoEncoderColorConfig
import com.hinnka.mycamera.video.VideoEncodedColorPipeline
import com.hinnka.mycamera.video.VideoInputMode
import com.hinnka.mycamera.video.VideoLogProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Camera2 录像专用实时渲染器。
 *
 * OES 录像使用独立 SurfaceTexture；YUV 录像消费共享 FIFO，EIS+ 消费防抖 YUV。
 * 普通 YUV 和防抖 YUV 共用颜色转换器；所有输入在专用 EGL context 中写入 MediaCodec surface，
 * 因而录像帧率不受 GLSurfaceView 调度影响。
 */
internal class RealtimeVideoRenderer(
    context: Context,
    private val cameraInputSize: Size,
    private val encoderOutputSize: Size,
    private val sensorOrientationDegrees: Int,
    colorLayers: List<VideoColorEffectLayer>,
    private val videoLogProfile: VideoLogProfile,
    private val mirrorHorizontally: Boolean,
    private val mirrorVertically: Boolean,
    private val encoderColorConfig: VideoEncoderColorConfig,
    private val stabilizationCoordinator: RealtimeStabilizationCoordinator?,
    private val enhancedStabilizationEnabled: Boolean,
    private val enhancedStabilizationStrength: Float,
    private val enhancedStabilizationLookahead: Int = DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD,
    private val inputMode: VideoInputMode = VideoInputMode.YUV,
    private val sharedEisRgbFrames: SharedEisRgbFrameChannel? = null,
    private val isFrameOpticallyInverted: (Long) -> Boolean,
    private val persistentOesInput: PersistentOesVideoInput? = null,
    private val hlg10Input: Boolean = false,
    private val highSpeed: Boolean = false,
) {
    companion object {
        private const val TAG = "RealtimeVideoRenderer"
        private const val COPY_FRAGMENT = """#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
in vec2 vTexCoord;
uniform sampler2D uInput;
out vec4 outColor;
void main() {
    outColor = texture(uInput, vTexCoord);
}
"""
    }

    private data class LayerResources(
        val lutConfig: LutConfig?,
        val params: ColorRecipeParams,
        var lutTextureId: Int = 0,
        var curveTextureId: Int = 0,
    )

    private val appContext = context.applicationContext
    private val layers = colorLayers
        .map { layer ->
            LayerResources(
                lutConfig = layer.lutConfig,
                params = layer.recipeParams ?: ColorRecipeParams.DEFAULT,
            )
        }
        .ifEmpty {
            listOf(LayerResources(lutConfig = null, params = ColorRecipeParams.DEFAULT))
        }
        .also { resolved ->
            require(resolved.size <= 2) {
                "Realtime video supports the baseline and creative color layers only"
            }
        }
    private val colorProgramCache = PreviewColorProgramCache()
    private val toneBase = ToneBaseGl(TAG)
    private val basicToneTextures = BasicToneGlTextures()
    private val filmGrainGl = FilmGrainGl(TAG)
    private val timing = VideoRenderTiming.create("record")
    private val mgcEisRenderer = MgcEisRenderer(TAG, timing)
    private val previewYuvRenderer = PreviewYuvRenderer(TAG, timing)
    private val filmGrainAmount: Float
        get() = layers.lastOrNull { it.params.filmGrain > 0.001f }?.params?.filmGrain ?: 0f
    private val finalFilmGrainEnabled: Boolean
        get() = !highSpeed && filmGrainAmount > 0.001f &&
            encoderColorConfig.pipeline == VideoEncodedColorPipeline.SDR_DISPLAY
    // Log 录制保留后期空间：柔光与高光扩散只作用于监看画面，不烘焙进编码。
    private val spatialEffectsAllowed = !highSpeed && !videoLogProfile.isEnabled
    private val softLightAmount = spatialEffectAmount { it.softLight }
    private val bloomAmount = spatialEffectAmount { it.bloom }
    private val redHalationAmount = spatialEffectAmount { it.redHalation }
    private val softLightEnabled = softLightAmount > 0.001f
    private val highlightDiffusionEnabled = bloomAmount > 0.001f || redHalationAmount > 0.001f
    private val postProcessEnabled: Boolean
        get() = softLightEnabled || highlightDiffusionEnabled || finalFilmGrainEnabled
    private val softLightGl = SoftLightGl(TAG)
    private val highlightDiffusionGl = HighlightDiffusionGl(TAG)

    private fun spatialEffectAmount(select: (ColorRecipeParams) -> Float): Float {
        if (!spatialEffectsAllowed) return 0f
        return layers.lastOrNull { select(it.params) > 0.001f }?.params?.let(select) ?: 0f
    }
    private val identityMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val firstPassMvpMatrix = FloatArray(16).also {
        Matrix.setIdentityM(it, 0)
        if (mirrorHorizontally || mirrorVertically) {
            Matrix.scaleM(
                it,
                0,
                if (mirrorHorizontally) -1f else 1f,
                if (mirrorVertically) -1f else 1f,
                1f,
            )
        }
    }
    private val invertedFirstPassMvpMatrix = firstPassMvpMatrix.copyOf().also {
        // A half-turn around the center of the clip-space quad.
        Matrix.scaleM(it, 0, -1f, -1f, 1f)
    }
    private val fullCropRect = floatArrayOf(0f, 0f, 1f, 1f)
    private var cameraCropRect = fullCropRect
    private var cameraTransformAxesSwapped: Boolean? = null
    private val mgcEisPresentationTransform = MgcEisPresentationTransform()

    private var copyProgram = 0
    private var copyInput = -1
    private var copyDrawVerified = false
    private var targetFormat = GlColorTargetFormat.RGBA8
    private var initializedDisplay = false
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val stMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var cameraTextureId = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private val cameraFramePending = AtomicBoolean(false)
    val inputSurface: Surface? get() = cameraSurface
    private var intermediateTextureId = 0
    private var intermediateFboId = 0
    private var finalColorTextureId = 0
    private var finalColorFboId = 0
    private var vertexBuffer: FloatBuffer? = null
    private var textureCoordinateBuffer: FloatBuffer? = null
    private var indexBuffer: ShortBuffer? = null
    private var initialized = false
    @Volatile
    private var stabilizationSession: RealtimeStabilizationCoordinator.Session? = null
    @Volatile
    private var stabilizationSessionStarted = false
    @Volatile
    private var sharedRgbProducer: SharedEisRgbFrameChannel.Producer? = null
    private var sharedRgbPool: SharedEisRgbOutputPool? = null


    fun initialize(
        encoderSurface: Surface,
        onFrameAvailable: () -> Unit,
    ) {
        check(!initialized) { "Realtime video renderer is already initialized" }
        initializeEgl(encoderSurface)
        check(makeCurrent()) { "Cannot make realtime video EGL context current" }
        val capabilities = GlColorTargetCapabilities.probe()
        targetFormat = capabilities.target(encoderColorConfig.prefer10BitInputSurface)
        if (encoderColorConfig.prefer10BitInputSurface && targetFormat == GlColorTargetFormat.RGBA8) {
            PLog.w(TAG, "Video intermediate targets limited to RGBA8")
        }
        softLightGl.outputFormat = targetFormat
        softLightGl.targetCapabilities = capabilities
        highlightDiffusionGl.outputFormat = targetFormat
        highlightDiffusionGl.targetCapabilities = capabilities
        filmGrainGl.outputFormat = targetFormat
        initializeGeometry()
        initializeLayerTextures()
        if (layers.size > 1 || postProcessEnabled) {
            initializeIntermediateFramebuffer()
        }
        if (layers.size > 1 && postProcessEnabled) {
            val finalTarget = createColorFramebuffer("final color")
            finalColorTextureId = finalTarget.first
            finalColorFboId = finalTarget.second
        }
        if (finalFilmGrainEnabled) {
            check(filmGrainGl.prepare()) { "Cannot create realtime video film grain program" }
        }
        if (softLightEnabled) {
            check(softLightGl.prepare()) { "Cannot create realtime video soft light programs" }
        }
        if (highlightDiffusionEnabled) {
            check(highlightDiffusionGl.prepare()) { "Cannot create realtime video highlight diffusion programs" }
        }

        check(!enhancedStabilizationEnabled || inputMode == VideoInputMode.YUV)
        if (inputMode == VideoInputMode.OES) {
            if (persistentOesInput != null) {
                cameraTextureId = persistentOesInput.cameraTextureId
                cameraSurfaceTexture = persistentOesInput.cameraSurfaceTexture
                cameraSurface = persistentOesInput.cameraSurface
            } else {
                cameraTextureId = GlUtils.createOESTexture()
                check(cameraTextureId != 0) { "Cannot create realtime video OES texture" }
                cameraSurfaceTexture = SurfaceTexture(cameraTextureId).apply {
                    setDefaultBufferSize(cameraInputSize.width, cameraInputSize.height)
                }
                cameraSurface = Surface(cameraSurfaceTexture)
            }
            cameraSurfaceTexture?.setOnFrameAvailableListener {
                cameraFramePending.set(true)
                onFrameAvailable()
            }
        } else {
            check(mgcEisPresentationTransform.captureFromSensorOrientation(sensorOrientationDegrees)) {
                "Camera reported non-cardinal sensor orientation $sensorOrientationDegrees"
            }
            updateCameraTransformGeometry(mgcEisPresentationTransform.matrix)
        }
        if (enhancedStabilizationEnabled) {
            stabilizationSession = stabilizationCoordinator?.createSession(
                useCase = StabilizationUseCase.VIDEO,
                strength = enhancedStabilizationStrength,
                frameWidth = cameraInputSize.width,
                frameHeight = cameraInputSize.height,
                lookaheadFrames = enhancedStabilizationLookahead,
                onFrameAvailable = onFrameAvailable,
            )
        }
        initialized = true
        PLog.i(
            TAG,
            "Initialized: camera=${cameraInputSize.width}x${cameraInputSize.height}, " +
                "encoder=${encoderOutputSize.width}x${encoderOutputSize.height}, " +
                "sensorOrientation=$sensorOrientationDegrees, " +
                "layers=${layers.size}, log=${videoLogProfile.name}, " +
                "enhancedStabilization=$enhancedStabilizationEnabled, " +
                "stabilizationStrength=$enhancedStabilizationStrength, " +
                "mirrorH=$mirrorHorizontally, mirrorV=$mirrorVertically, " +
                "color=${encoderColorConfig.debugName}"
        )
    }

    /**
     * 消费一帧 OES、共享 YUV 或防抖输出并写入编码器。必须在录像 GL 线程调用。
     *
     * [mapPresentationTimeNs] 将相机时间轴映射到编码器使用的公共时间轴。
     * [onSnapshot] 接收同一帧在交换缓冲区前读出的像素，行序与 GL 一致。
     *
     * @return 写入编码器的帧时间戳（纳秒）；没有有效帧时返回 null。
     */
    fun renderLatestFrame(
        mapPresentationTimeNs: (cameraTimestampNs: Long) -> Long,
        yuvImage: AcquiredImage? = null,
        onSnapshot: ((Bitmap?) -> Unit)? = null,
    ): Long? {
        if (!initialized) return null
        check(makeCurrent()) { "Lost the realtime video EGL window: ${EGL14.eglGetError()}" }
        timing?.beginFrame()
        try {
            return renderCurrentFrame(mapPresentationTimeNs, yuvImage, onSnapshot)
        } finally {
            timing?.endFrame()
        }
    }

    private fun renderCurrentFrame(
        mapPresentationTimeNs: (Long) -> Long,
        yuvImage: AcquiredImage?,
        onSnapshot: ((Bitmap?) -> Unit)?,
    ): Long? {
        var sourceTextureSource = PreviewColorTextureSource.TEXTURE_2D
        var sourceTextureTarget = GLES30.GL_TEXTURE_2D
        val sourceTextureId: Int
        var sourceStMatrix = mgcEisPresentationTransform.matrix
        var sourceCropRect = cameraCropRect
        val timestampNs: Long
        var frameIsHlg = false

        val session = stabilizationSession
        val stabilizationOperational = enhancedStabilizationEnabled &&
            stabilizationSessionStarted && session?.isOperational == true
        if (stabilizationSessionStarted && !stabilizationOperational) {
            sharedRgbProducer?.close()
            sharedRgbProducer = null
            session?.stop()
            stabilizationSessionStarted = false
            mgcEisPresentationTransform.reset()
        }
        if (stabilizationOperational) {
            val frame = timing.cpu("source.dequeue") { session.dequeueFrame() } ?: return null
            val rendered = renderMgcEisFrame(frame) ?: return null
            sourceTextureId = rendered.textureId
            timestampNs = rendered.timestampNs
        } else if (inputMode == VideoInputMode.OES) {
            val surfaceTexture = cameraSurfaceTexture ?: return null
            if (!cameraFramePending.getAndSet(false)) return null
            timing.cpu("source.dequeue") {
                surfaceTexture.updateTexImage()
                surfaceTexture.getTransformMatrix(stMatrix)
            }
            updateCameraTransformGeometry(stMatrix)
            sourceTextureSource = PreviewColorTextureSource.EXTERNAL_OES
            sourceTextureTarget = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
            sourceTextureId = cameraTextureId
            sourceStMatrix = stMatrix
            sourceCropRect = cameraCropRect
            timestampNs = surfaceTexture.timestamp
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                val transfer = DataSpace.getTransfer(surfaceTexture.dataSpace)
                frameIsHlg = transfer == DataSpace.TRANSFER_HLG ||
                    transfer == DataSpace.TRANSFER_UNSPECIFIED && hlg10Input
            }
            if (encoderColorConfig.pipeline == VideoEncodedColorPipeline.HDR_HLG10 && !frameIsHlg) {
                // Do not send a stale SDR buffer into a file tagged as BT.2020 HLG.
                return null
            }
        } else {
            if (enhancedStabilizationEnabled) return null
            val image = yuvImage ?: return null
            sourceTextureId = timing.cpu("yuv.total") { previewYuvRenderer.render(image, targetFormat = targetFormat) }
            if (sourceTextureId == 0) return null
            timestampNs = image.timestampNs
        }
        if (timestampNs <= 0L) return null
        val presentationTimeNs = mapPresentationTimeNs(timestampNs)
        if (presentationTimeNs <= 0L) return null

        // Resolve the direction of this camera frame after stabilization and shared RGB publishing.
        val frameMvpMatrix = if (isFrameOpticallyInverted(timestampNs)) {
            invertedFirstPassMvpMatrix
        } else {
            firstPassMvpMatrix
        }

        fun drawFrame(outputFramebuffer: Int, snapshot: Boolean = false) {
            val firstLayer = layers.first()
            val postProcess = postProcessEnabled
            val firstTargetFbo = if (layers.size > 1 || postProcess) intermediateFboId else outputFramebuffer
            drawLayer(
                layer = firstLayer,
                targetFboId = firstTargetFbo,
                textureSource = sourceTextureSource,
                textureTarget = sourceTextureTarget,
                textureId = sourceTextureId,
                sourceStMatrix = sourceStMatrix,
                cropRect = sourceCropRect,
                mvpMatrix = frameMvpMatrix,
                enableVideoLog = videoLogProfile.isCustomLog,
                sourceIsHlg = frameIsHlg,
                outputIsHlg = !snapshot && encoderColorConfig.pipeline == VideoEncodedColorPipeline.HDR_HLG10,
                presentationTimeNs = timestampNs,
            )

            if (layers.size > 1) {
                layers.drop(1).forEachIndexed { index, layer ->
                    val isLast = index == layers.lastIndex - 1
                    drawLayer(
                        layer = layer,
                        targetFboId = if (isLast) {
                            if (postProcess) finalColorFboId else outputFramebuffer
                        } else {
                            intermediateFboId
                        },
                        textureSource = PreviewColorTextureSource.TEXTURE_2D,
                        textureTarget = GLES30.GL_TEXTURE_2D,
                        textureId = intermediateTextureId,
                        sourceStMatrix = identityMatrix,
                        cropRect = fullCropRect,
                        mvpMatrix = identityMatrix,
                        enableVideoLog = false,
                        presentationTimeNs = timestampNs,
                    )
                }
            }

            if (postProcess) {
                drawPostProcess(
                    colorTextureId = if (layers.size > 1) finalColorTextureId else intermediateTextureId,
                    outputFramebuffer = outputFramebuffer,
                    timestampNs = timestampNs,
                )
            }

        }

        timing.gpu("color.draw") { drawFrame(0) }
        val snapshotPbo = if (onSnapshot == null) 0 else if (!encoderColorConfig.prefer10BitInputSurface) {
            beginSnapshotReadback(0)
        } else {
            // The encoder window can reject byte readback; redraw this frame into an RGBA8 target.
            try {
                val (texture, framebuffer) = createColorFramebuffer("snapshot", GlColorTargetFormat.RGBA8)
                try {
                    drawFrame(framebuffer, snapshot = true)
                    beginSnapshotReadback(framebuffer)
                } finally {
                    GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
                    GLES30.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
                }
            } catch (e: RuntimeException) {
                PLog.e(TAG, "Video snapshot draw failed", e)
                0
            }
        }
        try {
            timing.cpu("encoder.submit") {
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, presentationTimeNs)
                if (!EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)) {
                    throw IllegalStateException(
                        "Realtime video eglSwapBuffers failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
                    )
                }
            }
            onSnapshot?.invoke(if (snapshotPbo != 0) finishSnapshotReadback(snapshotPbo) else null)
        } finally {
            if (snapshotPbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(snapshotPbo), 0)
        }
        return presentationTimeNs
    }

    private fun beginSnapshotReadback(framebuffer: Int): Int {
        val buffers = IntArray(1)
        val width = encoderOutputSize.width
        val height = encoderOutputSize.height
        GLES30.glGenBuffers(1, buffers, 0)
        val buffer = buffers[0]
        if (buffer == 0) {
            PLog.e(TAG, "Cannot allocate video snapshot PBO: glError=${GLES30.glGetError()}")
            return 0
        }
        var submitted = false
        try {
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, framebuffer)
            GLES30.glReadBuffer(if (framebuffer == 0) GLES30.GL_BACK else GLES30.GL_COLOR_ATTACHMENT0)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, buffer)
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, width * height * 4, null, GLES30.GL_STREAM_READ)
            val allocationError = GLES30.glGetError()
            check(allocationError == GLES30.GL_NO_ERROR) { "PBO allocation glError=$allocationError" }
            GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
            val readError = GLES30.glGetError()
            check(readError == GLES30.GL_NO_ERROR) { "glReadPixels glError=$readError" }
            submitted = true
            return buffer
        } catch (error: Exception) {
            PLog.e(TAG, "Video snapshot readback failed: ${width}x$height", error)
            return 0
        } finally {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
            if (!submitted) GLES30.glDeleteBuffers(1, buffers, 0)
        }
    }

    private fun finishSnapshotReadback(buffer: Int): Bitmap? {
        val width = encoderOutputSize.width
        val height = encoderOutputSize.height
        var bitmap: Bitmap? = null
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, buffer)
        try {
            val pixels = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER, 0, width * height * 4, GLES30.GL_MAP_READ_BIT,
            ) as? ByteBuffer ?: error("Cannot map video snapshot: glError=${GLES30.glGetError()}")
            try {
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(pixels)
            } finally {
                check(GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)) { "Video snapshot pixel data is invalid" }
            }
            return bitmap
        } catch (error: Exception) {
            bitmap?.recycle()
            PLog.e(TAG, "Failed to copy video snapshot", error)
            return null
        } finally {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }
    }

    /** 与预览一致的顺序：色彩 -> 柔光 -> Halation -> Bloom -> 颗粒，最后写入编码器 Surface。 */
    private fun drawPostProcess(colorTextureId: Int, outputFramebuffer: Int, timestampNs: Long) {
        val width = encoderOutputSize.width
        val height = encoderOutputSize.height
        var textureId = colorTextureId
        if (softLightEnabled) {
            val output = checkNotNull(
                softLightGl.renderToTexture(textureId, width, height, softLightAmount, ::drawSimpleQuad)
            ) { "Realtime video soft light pass failed" }
            textureId = output.textureId
        }
        if (highlightDiffusionEnabled) {
            val output = checkNotNull(
                highlightDiffusionGl.renderToTexture(
                    textureId, width, height, bloomAmount, redHalationAmount, ::drawSimpleQuad,
                )
            ) { "Realtime video highlight diffusion pass failed" }
            textureId = output.textureId
        }
        if (finalFilmGrainEnabled) {
            check(
                filmGrainGl.drawToFramebuffer(
                    targetFramebufferId = outputFramebuffer,
                    sourceTextureId = textureId,
                    width = width,
                    height = height,
                    amount = filmGrainAmount,
                    frameSeed = FilmGrainShaders.frameSeed(timestampNs),
                    drawQuad = ::drawSimpleQuad,
                )
            ) {
                "Realtime video film grain pass failed"
            }
            return
        }
        if (copyProgram == 0) {
            val vertex = GlUtils.compileShader(GLES30.GL_VERTEX_SHADER, Shaders.SIMPLE_VERTEX_SHADER)
            val fragment = GlUtils.compileShader(GLES30.GL_FRAGMENT_SHADER, COPY_FRAGMENT)
            try {
                check(vertex != 0 && fragment != 0)
                copyProgram = GlUtils.linkProgram(vertex, fragment)
                check(copyProgram != 0) { "Cannot link video copy shader" }
                copyInput = GLES30.glGetUniformLocation(copyProgram, "uInput")
            } finally {
                GLES30.glDeleteShader(vertex)
                GLES30.glDeleteShader(fragment)
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, outputFramebuffer)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(copyProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glUniform1i(copyInput, 0)
        drawSimpleQuad(copyProgram)
        if (!copyDrawVerified || GlUtils.glDebugCheckEnabled) {
            val error = GLES30.glGetError()
            check(error == GLES30.GL_NO_ERROR) { "Realtime video post-process output glError=$error" }
            copyDrawVerified = true
        }
    }

    private fun renderMgcEisFrame(
        frame: com.hinnka.mycamera.stabilization.StabilizationFrame,
    ): MgcEisRenderer.Frame? {
        return frame.image.use { image ->
            val textureId = timing.cpu("yuv.total") { image.retainReaderLease().use { previewYuvRenderer.render(it, targetFormat = targetFormat) } }
            if (textureId == 0) return null
            val producer = sharedRgbProducer
            val output = timing.cpu("geometry.target") {
                val pool = if (producer != null) {
                    sharedRgbPool ?: SharedEisRgbOutputPool(image.width, image.height, targetFormat != GlColorTargetFormat.RGBA8).also {
                        sharedRgbPool = it
                        PLog.i(TAG, "Shared EIS RGB producer configured: ${image.width}x${image.height}, slots=3")
                    }
                } else null
                var lease = pool?.acquire()
                if (lease == null && pool != null) {
                    producer?.discardPendingFrame()
                    lease = pool.acquire()
                }
                lease
            }
            output.use { lease ->
                val rendered = timing.cpu("geometry.total") {
                    mgcEisRenderer.render(
                        textureId = textureId,
                        width = image.width,
                        height = image.height,
                        timestampNs = frame.timestampNs,
                        rowHomographies = frame.transform?.rowHomographies,
                        target = lease?.target,
                        targetFormat = targetFormat,
                    )
                }
                if (rendered != null && lease != null) {
                    timing.cpu("shared.publish") { producer?.publish(lease.finish(frame.timestampNs)) }
                }
                rendered
            }
        }
    }

    private fun updateCameraTransformGeometry(presentationMatrix: FloatArray) {
        val axesSwapped = isTextureTransformAxesSwapped(presentationMatrix)
        if (cameraTransformAxesSwapped == axesSwapped) return

        cameraTransformAxesSwapped = axesSwapped
        val orientedInputSize = if (axesSwapped) {
            Size(cameraInputSize.height, cameraInputSize.width)
        } else {
            cameraInputSize
        }
        cameraCropRect = resolveCenterCropRect(orientedInputSize, encoderOutputSize)
        PLog.i(
            TAG,
            "Camera texture transform: axesSwapped=$axesSwapped, " +
                "effective=${orientedInputSize.width}x${orientedInputSize.height}, " +
                "crop=${cameraCropRect.joinToString(prefix = "[", postfix = "]")}, " +
                "matrix=${presentationMatrix.joinToString(prefix = "[", postfix = "]")}"
        )
    }

    private fun drawLayer(
        layer: LayerResources,
        targetFboId: Int,
        textureSource: PreviewColorTextureSource,
        textureTarget: Int,
        textureId: Int,
        sourceStMatrix: FloatArray,
        cropRect: FloatArray,
        mvpMatrix: FloatArray,
        enableVideoLog: Boolean,
        presentationTimeNs: Long,
        toneBaseOnly: Boolean = false,
        sourceIsHlg: Boolean = false,
        outputIsHlg: Boolean = false,
    ) {
        val lutEnabled = layer.lutConfig != null && layer.lutTextureId != 0
        val variant = PreviewColorShaderVariant.forPass(
            textureSource = textureSource,
            params = layer.params,
            lutConfig = layer.lutConfig,
            lutEnabled = lutEnabled,
            videoLogEnabled = enableVideoLog,
            hlg10Input = sourceIsHlg,
            hlg10PassThroughOutput = outputIsHlg,
        )
        val locations = colorProgramCache.get(variant)
            ?: throw IllegalStateException("Cannot create realtime video color shader: $variant")

        val shadowsHighlightsActive =
            ShadowsHighlightsShader.isActive(layer.params.highlights, layer.params.shadows)
        if (!toneBaseOnly && shadowsHighlightsActive &&
            toneBase.prepare(encoderOutputSize.width, encoderOutputSize.height) &&
            toneBase.bindLevel0()
        ) {
            drawLayer(
                layer = layer,
                targetFboId = targetFboId,
                textureSource = textureSource,
                textureTarget = textureTarget,
                textureId = textureId,
                sourceStMatrix = sourceStMatrix,
                cropRect = cropRect,
                mvpMatrix = mvpMatrix,
                enableVideoLog = enableVideoLog,
                presentationTimeNs = presentationTimeNs,
                toneBaseOnly = true,
                sourceIsHlg = sourceIsHlg,
                outputIsHlg = outputIsHlg,
            )
            toneBase.buildLevels(::drawSimpleQuad)
        }

        if (!toneBaseOnly) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFboId)
            GLES30.glViewport(0, 0, encoderOutputSize.width, encoderOutputSize.height)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        }
        GLES30.glUseProgram(locations.programId)
        GLES30.glUniform1i(locations.uToneBaseOnlyLocation, if (toneBaseOnly) 1 else 0)
        colorProgramCache.bindLogInput(locations)
        if (shadowsHighlightsActive) {
            if (toneBaseOnly) {
                toneBase.bindPlaceholders(locations.programId)
            } else {
                toneBase.bind(locations.programId)
            }
        }

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(textureTarget, textureId)
        GLES30.glUniform1i(locations.uCameraTextureLocation, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(
            GLES30.GL_TEXTURE_3D,
            if (lutEnabled) layer.lutTextureId else 0,
        )
        GLES30.glUniform1i(locations.uLutTextureLocation, 1)

        GLES30.glUniformMatrix4fv(locations.uMVPMatrixLocation, 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(locations.uSTMatrixLocation, 1, false, sourceStMatrix, 0)
        GLES30.glUniform4f(
            locations.uCropRectLocation,
            cropRect[0],
            cropRect[1],
            cropRect[2],
            cropRect[3],
        )
        GLES30.glUniform1f(
            locations.uLutSizeLocation,
            layer.lutConfig?.size?.toFloat() ?: 1f,
        )
        GLES30.glUniform1f(locations.uLutIntensityLocation, layer.params.lutIntensity)
        GLES30.glUniform1i(locations.uLutEnabledLocation, if (lutEnabled) 1 else 0)
        GLES30.glUniform1i(locations.uLutMaskTypeLocation, 0)
        GLES30.glUniform1i(
            locations.uLutCurveLocation,
            LutShaderMappings.transferCurveId(layer.lutConfig?.curve),
        )
        GLES30.glUniform1i(
            locations.uLutColorSpaceLocation,
            LutShaderMappings.colorSpaceId(
                layer.lutConfig?.colorSpace ?: com.hinnka.mycamera.raw.ColorSpace.SRGB
            ),
        )
        GLES30.glUniform1i(
            locations.uVideoLogEnabledLocation,
            if (enableVideoLog && videoLogProfile.isEnabled) 1 else 0,
        )
        GLES30.glUniform1i(
            locations.uVideoLogCurveLocation,
            LutShaderMappings.transferCurveId(videoLogProfile.logCurve),
        )
        GLES30.glUniform1i(
            locations.uVideoColorSpaceLocation,
            LutShaderMappings.colorSpaceId(videoLogProfile.colorSpace),
        )
        bindRecipeUniforms(
            locations = locations,
            params = layer.params,
            presentationTimeNs = presentationTimeNs,
        )

        val curveEnabled = layer.curveTextureId != 0
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(
            GLES30.GL_TEXTURE_2D,
            if (curveEnabled) layer.curveTextureId else 0,
        )
        GLES30.glUniform1i(locations.uCurveTextureLocation, 2)
        GLES30.glUniform1i(locations.uCurveEnabledLocation, if (curveEnabled) 1 else 0)

        basicToneTextures.bind(
            context = appContext,
            textureUnit = 3,
            samplerLocation = locations.uBasicToneLutLocation,
            intensityLocation = locations.uBasicToneIntensityLocation,
            amount = layer.params.tonality,
        )

        GLES30.glUniform2f(
            locations.uTexelSizeLocation,
            1f / max(1, encoderOutputSize.width).toFloat(),
            1f / max(1, encoderOutputSize.height).toFloat(),
        )

        val positions = vertexBuffer ?: return
        val textureCoordinates = textureCoordinateBuffer ?: return
        val indices = indexBuffer ?: return
        positions.position(0)
        textureCoordinates.position(0)
        indices.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES30.glEnableVertexAttribArray(locations.aPositionLocation)
        GLES30.glVertexAttribPointer(
            locations.aPositionLocation, 2, GLES30.GL_FLOAT, false, 0, positions,
        )
        GLES30.glEnableVertexAttribArray(locations.aTexCoordLocation)
        GLES30.glVertexAttribPointer(
            locations.aTexCoordLocation, 2, GLES30.GL_FLOAT, false, 0, textureCoordinates,
        )
        GLES30.glDrawElements(
            GLES30.GL_TRIANGLES,
            Shaders.DRAW_ORDER.size,
            GLES30.GL_UNSIGNED_SHORT,
            indices,
        )
        GLES30.glDisableVertexAttribArray(locations.aPositionLocation)
        GLES30.glDisableVertexAttribArray(locations.aTexCoordLocation)
        if (!locations.firstDrawVerified || GlUtils.glDebugCheckEnabled) {
            val error = GLES30.glGetError()
            check(error == GLES30.GL_NO_ERROR) { "Realtime video color draw ($variant) glError=$error" }
            locations.firstDrawVerified = true
        }
    }

    private fun bindRecipeUniforms(
        locations: ColorPassLocations,
        params: ColorRecipeParams,
        presentationTimeNs: Long,
    ) {
        val enabled = !params.isDefault()
        GLES30.glUniform1i(locations.uColorRecipeEnabledLocation, if (enabled) 1 else 0)
        // 低像素和色散采样位于 shader 的 recipeEnabled 分支之前，必须每个 pass
        // 都显式赋值，避免复用同一 program 时继承上一层的 uniform。
        GLES30.glUniform1f(locations.uChromaticAberrationLocation, params.chromaticAberration)
        GLES30.glUniform1f(locations.uLowResLocation, params.lowRes)
        GLES30.glUniform1f(
            locations.uAspectRatioLocation,
            encoderOutputSize.width.toFloat() / max(1, encoderOutputSize.height).toFloat(),
        )
        if (!enabled) return

        GLES30.glUniform1f(locations.uExposureLocation, params.exposure)
        GLES30.glUniform1f(locations.uContrastLocation, params.contrast)
        GLES30.glUniform1f(locations.uSaturationLocation, params.saturation)
        GLES30.glUniform1f(locations.uTemperatureLocation, params.temperature)
        GLES30.glUniform1f(locations.uTintLocation, params.tint)
        GLES30.glUniform1f(locations.uFadeLocation, params.fade)
        GLES30.glUniform1f(locations.uVibranceLocation, params.color)
        GLES30.glUniform1f(locations.uSharpeningLocation, params.sharpness.coerceIn(-1f, 1f))
        GLES30.glUniform1f(locations.uFilmGrainLocation, params.filmGrain)
        GLES30.glUniform1f(
            locations.uFilmGrainSeedLocation,
            FilmGrainShaders.frameSeed(presentationTimeNs),
        )
        GLES30.glUniform1f(
            locations.uFilmGrainPixelScaleLocation,
            FilmGrainShaders.pixelScale(encoderOutputSize.width, encoderOutputSize.height),
        )
        GLES30.glUniform1f(locations.uVignetteLocation, params.vignette)
        GLES30.glUniform1f(locations.uFlashLocation, params.flash)
        GLES30.glUniform1f(locations.uBleachBypassLocation, params.bleachBypass)
        GLES30.glUniform1f(locations.uNoiseLocation, params.noise)
        GLES30.glUniform1f(
            locations.uNoiseSeedLocation,
            (presentationTimeNs % 10_000_000_000L) / 1_000_000_000f,
        )
        GLES30.glUniform3f(
            locations.uGradingHuesLocation,
            params.gradingShadowHue,
            params.gradingMidtoneHue,
            params.gradingHighlightHue,
        )
        GLES30.glUniform3f(
            locations.uGradingAmountsLocation,
            params.gradingShadowAmount,
            params.gradingMidtoneAmount,
            params.gradingHighlightAmount,
        )
        GLES30.glUniform3f(
            locations.uGradingLuminancesLocation,
            params.gradingShadowLuminance,
            params.gradingMidtoneLuminance,
            params.gradingHighlightLuminance,
        )
        GLES30.glUniform1f(locations.uGradingBalanceLocation, params.gradingBalance)
        GLES30.glUniform1f(locations.uGradingBlendingLocation, params.gradingBlending)
        ColorRecipeGl.bindLchAdjustments(
            locations.uLchHueAdjustmentsLocation,
            locations.uLchChromaAdjustmentsLocation,
            locations.uLchLightnessAdjustmentsLocation,
            ColorRecipeGl.lchAdjustments(params),
        )
        GLES30.glUniformMatrix3fv(
            locations.uPrimaryCalibrationMatrixLocation,
            1,
            false,
            CameraRawCalibrationMatrix.build(params),
            0,
        )
    }

    private fun initializeEgl(encoderSurface: Surface) {
        if (persistentOesInput != null) {
            try {
                persistentOesInput.drainStaleFrames()
            } catch (e: RuntimeException) {
                throw VideoEglSurfaceException("Cannot drain persistent OES input: ${e.message}")
            }
            eglDisplay = persistentOesInput.display
            eglContext = persistentOesInput.context
            encoderEglSurface = persistentOesInput.attachEncoderSurface(encoderSurface)
            return
        }
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(eglDisplay, version, 0, version, 1))
        initializedDisplay = true
        val config = chooseRecordableVideoConfig(eglDisplay, encoderColorConfig.prefer10BitInputSurface)
            ?: throw VideoEglSurfaceException("Cannot choose recordable EGL config for ${encoderColorConfig.debugName}")
        eglContext = EGL14.eglCreateContext(
            eglDisplay, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw VideoEglSurfaceException("Cannot create recordable EGL context: ${EGL14.eglGetError()}")
        }
        encoderEglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, config, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0,
        )
        if (!makeCurrent()) {
            throw VideoEglSurfaceException("Cannot make encoder window current: ${EGL14.eglGetError()}")
        }
    }

    private fun makeCurrent(): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY ||
            eglContext == EGL14.EGL_NO_CONTEXT ||
            encoderEglSurface == EGL14.EGL_NO_SURFACE
        ) {
            return false
        }
        return EGL14.eglMakeCurrent(
            eglDisplay,
            encoderEglSurface,
            encoderEglSurface,
            eglContext,
        )
    }

    private fun initializeGeometry() {
        vertexBuffer = ByteBuffer.allocateDirect(Shaders.FULL_QUAD_VERTICES.size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(Shaders.FULL_QUAD_VERTICES)
                position(0)
            }
        textureCoordinateBuffer =
            ByteBuffer.allocateDirect(Shaders.TEXTURE_COORDS.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(Shaders.TEXTURE_COORDS)
                    position(0)
                }
        indexBuffer = ByteBuffer.allocateDirect(Shaders.DRAW_ORDER.size * Short.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .apply {
                put(Shaders.DRAW_ORDER)
                position(0)
            }
    }

    private fun initializeLayerTextures() {
        layers.forEach { layer ->
            layer.lutConfig?.let { config ->
                layer.lutTextureId = GlUtils.create3DTexture(config)
                check(layer.lutTextureId != 0) {
                    "Cannot upload realtime video LUT ${config.title}"
                }
            }
            val params = layer.params
            val hasCurve = params.masterCurvePoints != null ||
                params.redCurvePoints != null ||
                params.greenCurvePoints != null ||
                params.blueCurvePoints != null
            if (hasCurve) {
                layer.curveTextureId = ColorRecipeGl.ensureCurveTextureUploaded(
                    textureId = 0,
                    pendingBuffer = CurveUtils.buildCurveTextureBuffer(
                        params.masterCurvePoints,
                        params.redCurvePoints,
                        params.greenCurvePoints,
                        params.blueCurvePoints,
                    ),
                )
                check(layer.curveTextureId != 0) {
                    "Cannot upload realtime video curve texture"
                }
            }
        }
    }

    private fun initializeIntermediateFramebuffer() {
        val target = createColorFramebuffer("intermediate")
        intermediateTextureId = target.first
        intermediateFboId = target.second
    }

    private fun createColorFramebuffer(label: String, format: GlColorTargetFormat = targetFormat): Pair<Int, Int> {
        val maxTextureSize = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTextureSize, 0)
        check(
            encoderOutputSize.width in 1..maxTextureSize[0] &&
                encoderOutputSize.height in 1..maxTextureSize[0]
        ) {
            "Realtime video $label target ${encoderOutputSize.width}x${encoderOutputSize.height} " +
                "exceeds GL_MAX_TEXTURE_SIZE=${maxTextureSize[0]}"
        }
        check(GLES30.glGetError() == GLES30.GL_NO_ERROR) {
            "Realtime video $label framebuffer has an upstream GL error"
        }

        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        val textureId = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexStorage2D(
            GLES30.GL_TEXTURE_2D, 1, format.internalFormat, encoderOutputSize.width, encoderOutputSize.height,
        )

        val framebuffers = IntArray(1)
        GLES30.glGenFramebuffers(1, framebuffers, 0)
        val framebufferId = framebuffers[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebufferId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            textureId,
            0,
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        val glError = GLES30.glGetError()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE || glError != GLES30.GL_NO_ERROR) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(framebufferId), 0)
            GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
            error(
                "Realtime video $label framebuffer is incomplete: status=$status glError=$glError"
            )
        }
        return textureId to framebufferId
    }

    private fun drawSimpleQuad(programId: Int) {
        val positions = vertexBuffer ?: return
        val textureCoordinates = textureCoordinateBuffer ?: return
        val indices = indexBuffer ?: return
        val positionLocation = GLES30.glGetAttribLocation(programId, "aPosition")
        val textureLocation = GLES30.glGetAttribLocation(programId, "aTexCoord")
        positions.position(0)
        textureCoordinates.position(0)
        indices.position(0)
        // gl_FragCoord-based passes (diffusion reduce/normalize) let the linker drop aTexCoord.
        if (positionLocation >= 0) {
            GLES30.glEnableVertexAttribArray(positionLocation)
            GLES30.glVertexAttribPointer(positionLocation, 2, GLES30.GL_FLOAT, false, 0, positions)
        }
        if (textureLocation >= 0) {
            GLES30.glEnableVertexAttribArray(textureLocation)
            GLES30.glVertexAttribPointer(textureLocation, 2, GLES30.GL_FLOAT, false, 0, textureCoordinates)
        }
        GLES30.glDrawElements(
            GLES30.GL_TRIANGLES,
            Shaders.DRAW_ORDER.size,
            GLES30.GL_UNSIGNED_SHORT,
            indices,
        )
        if (positionLocation >= 0) GLES30.glDisableVertexAttribArray(positionLocation)
        if (textureLocation >= 0) GLES30.glDisableVertexAttribArray(textureLocation)
    }

    @Synchronized
    fun pauseStabilization() {
        sharedRgbProducer?.close()
        sharedRgbProducer = null
        stabilizationSession?.stop()
        stabilizationSessionStarted = false
    }

    @Synchronized
    fun resumeStabilization() {
        if (!enhancedStabilizationEnabled || stabilizationSessionStarted) return
        stabilizationSessionStarted = stabilizationSession?.start() == true
        if (stabilizationSessionStarted) sharedRgbProducer = sharedEisRgbFrames?.openProducer()
    }

    fun release() {
        sharedRgbProducer?.close()
        sharedRgbProducer = null
        stabilizationSession?.stop()
        stabilizationSession = null
        stabilizationSessionStarted = false
        val canReleaseGl = makeCurrent()
        cameraSurfaceTexture?.setOnFrameAvailableListener(null)
        if (persistentOesInput == null) cameraSurface?.release()
        cameraSurface = null
        if (persistentOesInput == null) cameraSurfaceTexture?.release()
        cameraSurfaceTexture = null
        cameraFramePending.set(false)
        if (canReleaseGl) {
            if (persistentOesInput == null && cameraTextureId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(cameraTextureId), 0)
                cameraTextureId = 0
            }
            timing?.closeGl()
            sharedRgbPool?.close()
            layers.forEach { layer ->
                if (layer.lutTextureId != 0) {
                    GLES30.glDeleteTextures(1, intArrayOf(layer.lutTextureId), 0)
                    layer.lutTextureId = 0
                }
                if (layer.curveTextureId != 0) {
                    GLES30.glDeleteTextures(1, intArrayOf(layer.curveTextureId), 0)
                    layer.curveTextureId = 0
                }
            }
            if (intermediateTextureId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(intermediateTextureId), 0)
                intermediateTextureId = 0
            }
            if (intermediateFboId != 0) {
                GLES30.glDeleteFramebuffers(1, intArrayOf(intermediateFboId), 0)
                intermediateFboId = 0
            }
            if (finalColorTextureId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(finalColorTextureId), 0)
                finalColorTextureId = 0
            }
            if (finalColorFboId != 0) {
                GLES30.glDeleteFramebuffers(1, intArrayOf(finalColorFboId), 0)
                finalColorFboId = 0
            }
            filmGrainGl.release()
            softLightGl.release()
            highlightDiffusionGl.release()
            mgcEisRenderer.release()
            previewYuvRenderer.release()
            colorProgramCache.release()
            toneBase.release()
            basicToneTextures.release()
            GlUtils.deleteProgram(copyProgram)
            copyProgram = 0
        } else {
            sharedRgbPool?.closeAfterContextLoss()
            previewYuvRenderer.resetAfterContextLoss()
        }
        sharedRgbPool = null

        if (persistentOesInput != null) {
            persistentOesInput.detachEncoderSurface(encoderEglSurface)
        } else if (initializedDisplay) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT,
            )
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
            }
            EGL14.eglTerminate(eglDisplay)
            initializedDisplay = false
        }
        encoderEglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
        initialized = false
    }
}

internal fun isTextureTransformAxesSwapped(matrix: FloatArray): Boolean {
    if (matrix.size < 6) return false
    val transformedXAxisFollowsY = abs(matrix[1]) > abs(matrix[0])
    val transformedYAxisFollowsX = abs(matrix[4]) > abs(matrix[5])
    return transformedXAxisFollowsY && transformedYAxisFollowsX
}

private fun resolveCenterCropRect(source: Size, target: Size): FloatArray {
    val sourceAspect = source.width.toFloat() / max(1, source.height).toFloat()
    val targetAspect = target.width.toFloat() / max(1, target.height).toFloat()
    return when {
        sourceAspect > targetAspect -> {
            val visibleWidth = targetAspect / sourceAspect
            val inset = (1f - visibleWidth) / 2f
            floatArrayOf(inset, 0f, 1f - inset, 1f)
        }
        sourceAspect < targetAspect -> {
            val visibleHeight = sourceAspect / targetAspect
            val inset = (1f - visibleHeight) / 2f
            floatArrayOf(0f, inset, 1f, 1f - inset)
        }
        else -> floatArrayOf(0f, 0f, 1f, 1f)
    }
}
