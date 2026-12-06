package com.hinnka.mycamera.ui.camera

import com.hinnka.mycamera.lut.SharedEisRgbFrameChannel
import com.hinnka.mycamera.camera.PreviewYuvFrameChannel
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import android.view.Surface
import com.hinnka.mycamera.livephoto.LivePhotoRecorder
import com.hinnka.mycamera.camera.MeteringMode
import com.hinnka.mycamera.camera.PreviewRawFrameChannel
import com.hinnka.mycamera.lut.LutConfig
import com.hinnka.mycamera.lut.LutRenderer
import com.hinnka.mycamera.lut.RawThumbnailSnapshot
import com.hinnka.mycamera.raw.RawEnginePreviewSettings
import com.hinnka.mycamera.raw.RawAdaptiveExposureMode
import com.hinnka.mycamera.preview.EyeFocusPreviewFrame
import com.hinnka.mycamera.preview.EyeFocusProcessingTiming
import com.hinnka.mycamera.lut.PreviewCaptureSource
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.screencapture.PhantomPipCrop
import com.hinnka.mycamera.stabilization.DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD
import com.hinnka.mycamera.stabilization.RealtimeStabilizationCoordinator
import com.hinnka.mycamera.stabilization.StabilizationUseCase
import com.hinnka.mycamera.stabilization.normalizeStabilizationLookahead
import com.hinnka.mycamera.stabilization.normalizeStabilizationStrength
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.video.VideoLogProfile
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 相机预览 GLSurfaceView
 * 
 * 实现 CameraX Preview.SurfaceProvider 接口
 * 使用 OpenGL ES 3.0 渲染相机预览，支持实时 3D LUT 滤镜
 */
class CameraGLSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    companion object {
        private const val TAG = "CameraGLSurfaceView"
    }

    private val renderer = LutRenderer(context)
    private var currentStabilizationCoordinator: RealtimeStabilizationCoordinator? = null
    private var currentPreviewStabilizationUseCase: StabilizationUseCase? = null
    private var currentPreviewStabilizationStrength = 0f
    private var currentFocusMagnifierTopInset: Int? = null
    private var currentFrameOpticalInversionResolver: ((Long) -> Boolean)? = null

    var onHistogramUpdated: ((IntArray) -> Unit)? = null
    var onMeteringUpdated: ((Double, Double) -> Unit)? = null
    var onHighlightPointUpdated: ((Float, Float) -> Unit)? = null
    var onEyeFocusInputAvailable: ((EyeFocusPreviewFrame) -> Unit)? = null
        set(value) {
            field = value
            renderer.onEyeFocusInputAvailable = if (value == null) {
                renderer.isEyeFocusBusy = false
                null
            } else {
                { frame ->
                    post {
                        field?.invoke(frame) ?: frame.bitmap.recycle()
                    }
                }
            }
        }

    var onSurfaceReady: ((Surface) -> Unit)? = null
    var onSurfaceDestroyed: (() -> Unit)? = null
    var onFirstPreviewFrame: (() -> Unit)? = null
    private var currentSurface: Surface? = null

    init {
        // 设置 OpenGL ES 3.0
        setEGLContextClientVersion(3)

        // 设置渲染器
        setRenderer(renderer)

        // 按需渲染模式（当有新帧时才渲染）
        renderMode = RENDERMODE_WHEN_DIRTY

        // 设置 SurfaceTexture 可用回调
        renderer.onSurfaceTextureAvailable = { surfaceTexture ->
            // 在 GL 线程中创建 Surface
            currentSurface = Surface(surfaceTexture)

            // 通知 SurfaceProvider 已准备好
            post {
                val surface = currentSurface ?: return@post
                onSurfaceReady?.invoke(surface)
            }
        }

        // 设置渲染请求回调（当有新帧可用时由 LutRenderer 调用）
        renderer.onRequestRender = {
            requestRender()
        }

        renderer.onHistogramUpdated = { histogram ->
            onHistogramUpdated?.invoke(histogram)
        }

        renderer.onMeteringUpdated = { totalWeight, weightedSumLuminance ->
            onMeteringUpdated?.invoke(totalWeight, weightedSumLuminance)
        }

        renderer.onHighlightPointUpdated = { hx, hy ->
            onHighlightPointUpdated?.invoke(hx, hy)
        }

        renderer.onFirstFrameRendered = {
            post { onFirstPreviewFrame?.invoke() }
        }

        // 保持 EGL 上下文
        preserveEGLContextOnPause = true

        PLog.d(TAG, "CameraGLSurfaceView initialized")
    }

    /**
     * 设置预览尺寸
     */
    private var lastPreviewSize: Pair<Int, Int>? = null

    fun setPreviewSize(width: Int, height: Int) {
        val next = width to height
        if (lastPreviewSize == next) return
        lastPreviewSize = next
        queueEvent {
            renderer.setPreviewSize(width, height)
        }
    }

    private var lastStabilizationInputSize: Pair<Int, Int>? = null

    fun setStabilizationInputSize(width: Int, height: Int) {
        val next = width to height
        if (lastStabilizationInputSize == next) return
        lastStabilizationInputSize = next
        queueEvent {
            renderer.setStabilizationInputSize(width, height)
        }
    }

    private var lastCaptureSize: Pair<Int, Int>? = null

    fun setCaptureSize(width: Int, height: Int) {
        val next = width to height
        if (lastCaptureSize == next) return
        lastCaptureSize = next
        queueEvent {
            renderer.setCaptureSize(width, height)
        }
    }

    private var lastSensorOrientation: Int? = null

    fun setSensorOrientation(orientation: Int) {
        if (lastSensorOrientation == orientation) return
        lastSensorOrientation = orientation
        queueEvent {
            renderer.setSensorOrientation(orientation)
        }
    }

    private var lastCalibrationOffset: Int? = null

    fun setCalibrationOffset(offset: Int) {
        if (lastCalibrationOffset == offset) return
        lastCalibrationOffset = offset
        queueEvent {
            renderer.setCalibrationOffset(offset)
        }
    }

    fun setFrameOpticalInversionResolver(resolver: (Long) -> Boolean) {
        if (currentFrameOpticalInversionResolver == resolver) return
        currentFrameOpticalInversionResolver = resolver
        queueEvent {
            renderer.frameOpticalInversionResolver = resolver
            requestRender()
        }
    }

    private var lastDeviceRotation: Int? = null

    fun setDeviceRotation(degrees: Int) {
        if (lastDeviceRotation == degrees) return
        lastDeviceRotation = degrees
        queueEvent {
            renderer.setDeviceRotation(degrees)
        }
    }

    private var lastLensFacing: Int? = null

    fun setLensFacing(facing: Int) {
        if (lastLensFacing == facing) return
        lastLensFacing = facing
        queueEvent {
            renderer.setLensFacing(facing)
        }
    }

    private var lastCaptureAspectRatio: Float? = null

    fun setCaptureAspectRatio(aspectRatio: Float) {
        if (lastCaptureAspectRatio == aspectRatio) return
        lastCaptureAspectRatio = aspectRatio
        queueEvent {
            renderer.setCaptureAspectRatio(aspectRatio)
        }
    }

    private var currentSharedEisRgbFrames: SharedEisRgbFrameChannel? = null

    fun setSharedEisRgbFrames(channel: SharedEisRgbFrameChannel?) {
        if (currentSharedEisRgbFrames === channel) return
        currentSharedEisRgbFrames = channel
        queueEvent {
            renderer.setSharedEisRgbFrames(channel)
            requestRender()
        }
    }

    private var currentPreviewYuvChannel: PreviewYuvFrameChannel? = null

    fun setPreviewYuvChannel(channel: PreviewYuvFrameChannel?) {
        if (currentPreviewYuvChannel === channel) return
        currentPreviewYuvChannel = channel
        queueEvent {
            renderer.drainPreviewYuvImports()
            renderer.setPreviewYuvChannel(channel)
            requestRender()
        }
    }

    fun setStabilizationCoordinator(coordinator: RealtimeStabilizationCoordinator?) {
        if (currentStabilizationCoordinator === coordinator) return
        currentStabilizationCoordinator = coordinator
        queueEvent {
            renderer.setStabilizationCoordinator(coordinator)
            requestRender()
        }
    }

    private var currentPreviewStabilizationLookahead = DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD

    fun setPreviewStabilization(
        useCase: StabilizationUseCase?,
        strength: Float,
        lookaheadFrames: Int = DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD,
    ) {
        val normalizedStrength = normalizeStabilizationStrength(strength)
        val normalizedLookahead = normalizeStabilizationLookahead(lookaheadFrames)
        if (currentPreviewStabilizationUseCase == useCase &&
            kotlin.math.abs(currentPreviewStabilizationStrength - normalizedStrength) <= 0.0001f &&
            currentPreviewStabilizationLookahead == normalizedLookahead
        ) {
            return
        }
        currentPreviewStabilizationUseCase = useCase
        currentPreviewStabilizationStrength = normalizedStrength
        currentPreviewStabilizationLookahead = normalizedLookahead
        queueEvent {
            renderer.setPreviewStabilization(useCase, normalizedStrength, normalizedLookahead)
            requestRender()
        }
    }

    fun setMeteringPoint(point: PointF?) {
        renderer.meteringPoint = point
    }

    fun setMeteringMode(mode: MeteringMode) {
        renderer.meteringMode = mode
    }

    fun setMeteringEnabled(enabled: Boolean) {
        renderer.meteringEnabled = enabled
    }

    private var lastCreativeLut: LutConfig? = null
    private var lastCreativeRecipe: ColorRecipeParams? = null

    /** Apply the creative LUT and its recipe on the same render thread turn. */
    fun setCreativeLook(lutConfig: LutConfig?, recipe: ColorRecipeParams) {
        if (lastCreativeLut === lutConfig && lastCreativeRecipe == recipe) return
        lastCreativeLut = lutConfig
        lastCreativeRecipe = recipe
        queueEvent {
            renderer.setLut(lutConfig)
            renderer.lutEnabled = lutConfig != null
            renderer.setRecipeParams(recipe)
            renderer.colorRecipeEnabled = !recipe.isDefault()
            requestRender()
        }
    }

    private var currentEnginePreviewSettings: RawEnginePreviewSettings? = null

    fun setEnginePreview(settings: RawEnginePreviewSettings?) {
        if (currentEnginePreviewSettings == settings) return
        currentEnginePreviewSettings = settings
        queueEvent {
            renderer.setEnginePreview(settings)
            requestRender()
        }
    }

    private var lastPreviewRawChannel: PreviewRawFrameChannel? = null

    fun setPreviewRawChannel(channel: PreviewRawFrameChannel) {
        if (lastPreviewRawChannel == channel) return
        lastPreviewRawChannel = channel
        queueEvent {
            renderer.setPreviewRawChannel(channel)
            requestRender()
        }
    }

    private var lastAdaptivePreviewMode: Pair<RawAdaptiveExposureMode, Float>? = null

    fun setAdaptivePreviewMode(mode: RawAdaptiveExposureMode, maxHdrRatio: Float) {
        val next = mode to maxHdrRatio
        if (lastAdaptivePreviewMode == next) return
        lastAdaptivePreviewMode = next
        renderer.setAdaptivePreviewMode(mode, maxHdrRatio)
        requestRender()
    }

    private var lastBaselineLut: LutConfig? = null

    fun setBaselineLut(lutConfig: LutConfig?) {
        if (lastBaselineLut === lutConfig) return
        lastBaselineLut = lutConfig
        queueEvent {
            renderer.setBaselineLut(lutConfig)
            requestRender()
        }
    }

    fun setBaselineLutEnabled(enabled: Boolean) {
        if (renderer.baselineLutEnabled == enabled) return
        renderer.baselineLutEnabled = enabled
        requestRender()
    }

    fun setAutoFocus(auto: Boolean) {
        if (renderer.isAutoFocus == auto) return
        renderer.isAutoFocus = auto
        requestRender()
    }

    fun setFocusPeakingEnabled(enabled: Boolean) {
        if (renderer.focusPeakingEnabled == enabled) return
        renderer.focusPeakingEnabled = enabled
        requestRender()
    }

    fun setFocusMagnifierTopInset(topInsetPx: Int?) {
        if (currentFocusMagnifierTopInset == topInsetPx) return
        currentFocusMagnifierTopInset = topInsetPx
        queueEvent {
            renderer.setFocusMagnifierTopInset(topInsetPx)
            requestRender()
        }
    }

    fun setEyeFocusBusy(busy: Boolean) {
        if (renderer.isEyeFocusBusy == busy) return
        renderer.isEyeFocusBusy = busy
        requestRender()
    }

    fun updateEyeFocusTiming(timing: EyeFocusProcessingTiming) {
        renderer.updateEyeFocusTiming(timing)
    }

    /**
     * 获取当前 LUT 强度
     */
    fun getLutIntensity(): Float = renderer.lutIntensity

    /**
     * 获取 LUT 是否启用
     */
    fun isLutEnabled(): Boolean = renderer.lutEnabled

    fun setBaselineColorRecipeEnabled(enabled: Boolean) {
        if (renderer.baselineColorRecipeEnabled == enabled) return
        renderer.baselineColorRecipeEnabled = enabled
        requestRender()
    }

    private var lastBaselineParams: ColorRecipeParams? = null

    fun setBaselineParams(params: ColorRecipeParams) {
        if (lastBaselineParams == params) return
        lastBaselineParams = params
        renderer.updateBaselineRecipeParams(params)
        requestRender()
    }

    /**
     * 请求渲染帧
     */
    fun requestRenderFrame() {
        requestRender()
    }

    /**
     * 获取 SurfaceTexture
     */
    fun getSurfaceTexture(): SurfaceTexture? = renderer.getSurfaceTexture()

    fun getRenderSurface(): Surface? = currentSurface

    private var lastSourceCrop: PhantomPipCrop? = null

    fun setSourceCrop(crop: PhantomPipCrop) {
        if (lastSourceCrop == crop) return
        lastSourceCrop = crop
        queueEvent {
            renderer.setSourceCrop(crop)
            requestRender()
        }
    }

    /**
     * 捕获预览帧
     * @param callback 捕获完成后的回调，在主线程调用
     */
    fun capturePreviewFrame(callback: (Bitmap) -> Unit) {
        capturePreviewFrameInternal(
            maxLongEdge = null,
            source = PreviewCaptureSource.FinalDisplay,
            requestRenderImmediately = true
        ) { bitmap ->
            bitmap?.let(callback)
        }
    }

    fun capturePreviewFrame(maxLongEdge: Int, callback: (Bitmap) -> Unit) {
        capturePreviewFrameInternal(
            maxLongEdge = maxLongEdge,
            source = PreviewCaptureSource.FinalDisplay,
            requestRenderImmediately = true
        ) { bitmap ->
            bitmap?.let(callback)
        }
    }

    fun captureRenderedPreviewFrame(callback: (Bitmap) -> Unit) {
        queueEvent {
            renderer.captureRenderedPreviewFrame { bitmap -> post { callback(bitmap) } }
            requestRender()
        }
    }

    fun captureNextPreviewFrame(maxLongEdge: Int, callback: (Bitmap) -> Unit) {
        capturePreviewFrameInternal(
            maxLongEdge = maxLongEdge,
            source = PreviewCaptureSource.FinalDisplay,
            requestRenderImmediately = false
        ) { bitmap ->
            bitmap?.let(callback)
        }
    }

    /** 等待新会话的画面完成渲染，不能用 session configured 代替画面就绪。 */
    suspend fun awaitPreviewFrame(minimumTimestampNs: Long) {
        var listener: ((Long) -> Unit)? = null
        try {
            suspendCancellableCoroutine<Unit> { continuation ->
                val callback: (Long) -> Unit = { timestamp ->
                    if (timestamp >= minimumTimestampNs) {
                        renderer.onPreviewFrameRendered = null
                        post {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    }
                }
                listener = callback
                queueEvent {
                    if (continuation.isActive) {
                        renderer.onPreviewFrameRendered = callback
                        requestRender()
                    }
                }
            }
        } finally {
            val installedListener = listener
            queueEvent {
                if (renderer.onPreviewFrameRendered === installedListener) {
                    renderer.onPreviewFrameRendered = null
                }
            }
        }
    }

    fun captureOriginalPreviewFrame(callback: (Bitmap, RawThumbnailSnapshot?) -> Unit) {
        queueEvent {
            renderer.captureOriginalPreviewFrame { bitmap, raw ->
                post { callback(bitmap, raw) }
            }
            requestRender()
        }
    }

    /** Capture preview representations from the same rendered frame, with callbacks on the main thread. */
    fun capturePhotoPreviewFrames(
        displayMaxLongEdge: Int? = 720,
        originalMaxLongEdge: Int? = 256,
        includeOriginal: Boolean = true,
        onDisplayCaptured: (Bitmap) -> Unit,
        onOriginalCaptured: (Bitmap) -> Unit = {},
    ) {
        queueEvent {
            // Read the final display before the original pass can reuse intermediate render targets.
            val displayCallback: (Bitmap) -> Unit = { bitmap ->
                post { onDisplayCaptured(bitmap) }
            }
            if (displayMaxLongEdge != null) {
                renderer.capturePreviewFrame(displayMaxLongEdge, PreviewCaptureSource.FinalDisplay, displayCallback)
            } else {
                renderer.capturePreviewFrame(source = PreviewCaptureSource.FinalDisplay, onCaptured = displayCallback)
            }
            if (includeOriginal) {
                val originalCallback: (Bitmap) -> Unit = { bitmap ->
                    post { onOriginalCaptured(bitmap) }
                }
                if (originalMaxLongEdge != null) {
                    renderer.capturePreviewFrame(originalMaxLongEdge, PreviewCaptureSource.Original, originalCallback)
                } else {
                    renderer.capturePreviewFrame(source = PreviewCaptureSource.Original, onCaptured = originalCallback)
                }
            }
            requestRender()
        }
    }

    private fun capturePreviewFrameInternal(
        maxLongEdge: Int?,
        source: PreviewCaptureSource,
        requestRenderImmediately: Boolean,
        callback: (Bitmap?) -> Unit
    ) {
        queueEvent {
            val onCaptured: (Bitmap) -> Unit = { bitmap ->
                // 在主线程回调
                post {
                    callback(bitmap)
                }
            }
            if (maxLongEdge != null) {
                renderer.capturePreviewFrame(maxLongEdge, source, onCaptured)
            } else {
                renderer.capturePreviewFrame(source = source, onCaptured = onCaptured)
            }
            if (requestRenderImmediately) {
                requestRender()
            }
        }
    }

    /**
     * 设置 Live Photo 录制器
     */
    fun setHighResolutionPhotoPreview(enabled: Boolean) {
        renderer.highResolutionPhotoPreview = enabled
    }

    fun setLivePhotoRecorder(recorder: LivePhotoRecorder?) {
        if (renderer.livePhotoRecorder == recorder) return
        renderer.livePhotoRecorder = recorder
    }

    fun setVideoHlg10Input(enabled: Boolean) {
        if (renderer.videoHlg10Input == enabled) return
        renderer.videoHlg10Input = enabled
        requestRender()
    }

    fun setVideoLogProfile(profile: VideoLogProfile) {
        if (renderer.videoLogProfile == profile) return
        renderer.videoLogProfile = profile
        requestRender()
    }

    override fun onPause() {
        queueEvent { renderer.drainPreviewYuvImports() }
        super.onPause()
        // Stop consumers after the last draw has completed, so an in-flight draw cannot
        // re-register a stabilization session after it has been stopped.
        renderer.setRenderingPaused(true)
        PLog.d(TAG, "onPause")
    }

    override fun onResume() {
        renderer.setRenderingPaused(false)
        super.onResume()
        // Resume redraws independently of whether the CPU engine plan changed.
        requestRender()
        PLog.d(TAG, "onResume")
    }

    fun restoreRenderStateAfterResume() {
        queueEvent {
            renderer.restoreLutTexturesAfterResume()
            requestRender()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        PLog.d(TAG, "onDetachedFromWindow")

        // 通知 Surface 销毁
        onSurfaceDestroyed?.invoke()
        onEyeFocusInputAvailable = null

        // 释放 Surface
        currentSurface?.release()
        currentSurface = null

        // super has joined the GL thread and destroyed its EGL context. Queuing cleanup
        // now would never run, leaving the old EIS consumer holding every future image.
        // GL objects are owned by that destroyed context; release CPU/native ownership here.
        renderer.releaseAfterGlThreadExit()
        // A reattached view must replay its settings to the recreated renderer.
        lastPreviewSize = null
        lastStabilizationInputSize = null
        lastCaptureSize = null
        lastSensorOrientation = null
        lastCalibrationOffset = null
        lastDeviceRotation = null
        lastLensFacing = null
        lastCaptureAspectRatio = null
        lastCreativeLut = null
        lastCreativeRecipe = null
        lastPreviewRawChannel = null
        lastAdaptivePreviewMode = null
        lastBaselineLut = null
        lastBaselineParams = null
        lastSourceCrop = null
    }
}
