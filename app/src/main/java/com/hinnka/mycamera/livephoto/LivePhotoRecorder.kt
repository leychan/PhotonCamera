package com.hinnka.mycamera.livephoto

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.*
import android.opengl.*
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import androidx.core.app.ActivityCompat
import com.hinnka.mycamera.lut.LutConfig
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.video.VideoEncoderColorConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Live Photo 录制管理器 (重构版 - 解决 OOM)
 *
 * 采用“实时编码+样本缓冲”方案：
 * 1. 持续将预览帧发送到硬件编码器 (MediaCodec)。
 * 2. 缓冲编码后的压缩数据 (H.264 Samples) 而非原始像素。
 * 3. 内存占用从数百 MB 降低到约 2-5 MB。
 */
class LivePhotoRecorder(
    private val context: Context,
    private val bufferDurationMs: Long = 1500L,
    private val postCaptureDurationMs: Long = 1500L,
    private val frameRateHz: Int = 30
) {
    companion object {
        private const val TAG = "LivePhotoRecorder"
        private const val MIME_TYPE_VIDEO = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MAX_VIDEO_LONG_EDGE = 1920
        private const val BITS_PER_PIXEL_AT_30FPS = 6L
        private const val MIN_VIDEO_BITRATE = 8_000_000
        private const val MAX_VIDEO_BITRATE = 24_000_000
        private const val I_FRAME_INTERVAL = 1
        private const val KEYFRAME_INTERVAL_US = 500_000L
        private const val CLOCK_DOMAIN_DIFF_THRESHOLD_US = 1_000_000L
        private const val CAPTURE_START_TIMEOUT_MS = 2_000L
        private const val MIN_POST_ROLL_BEFORE_CUTOFF_US = 600_000L
        private const val TAIL_MOTION_ARM_DELAY_US = 450_000L
        private const val TAIL_MOTION_ANGULAR_SPEED_RAD_S = 2.2f
        private const val TAIL_MOTION_SUSTAINED_US = 120_000L
        private const val TAIL_MOTION_ROLLBACK_US = 80_000L

        private const val MIME_TYPE_AUDIO = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_BITRATE = 128_000
        private const val AUDIO_CHANNEL_COUNT = 1
        private const val AUDIO_BYTES_PER_FRAME = AUDIO_CHANNEL_COUNT * Short.SIZE_BYTES
    }

    // 核心组件
    // 缓冲区大小增加一部分裕量 (如增加 2000ms)，以确保在裁剪时能找到前置关键帧
    private val bufferCapacity = bufferDurationMs + postCaptureDurationMs + 2000L
    private val circularVideoRecorder = CircularSampleRecorder(bufferCapacity)
    private val circularAudioRecorder = CircularSampleRecorder(bufferCapacity)
    // Keep keyframe selection and retention atomic against eviction on the encoder thread.
    private val videoSamplesLock = Any()

    @Volatile
    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null

    @Volatile
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var videoFormat: MediaFormat? = null

    @Volatile
    private var audioFormat: MediaFormat? = null

    // 渲染组件 (负责将纹理绘制到编码器 Surface)
    private var lutRenderer: HardwareLutVideoRenderer? = null

    // 状态控制
    @Volatile
    private var isRunning = false
    @Volatile
    private var isCapturing = false
    private var snapshotTimestampUs: Long = 0

    private class PendingCaptureStart(val minimumTimestampUs: Long) {
        val ready = CompletableDeferred<Long>()
        var syncFrameRequested = false // Only accessed on renderDispatcher.
    }

    private val pendingCaptureStart = AtomicReference<PendingCaptureStart?>(null)
    private val latestEncodedVideoTimestampUs = MutableStateFlow(Long.MIN_VALUE)
    private val activePostRollCount = MutableStateFlow(0)
    private val gyroStabilizer = LivePhotoGyroStabilizer(context)

    private class PendingLookaheadFrame(
        val textureId: Int,
        val matrix: FloatArray,
        val width: Int,
        val height: Int,
        val timestampUs: Long,
        val queuedAtNs: Long,
        val fenceSync: EGLSync?,
        val release: () -> Unit,
    )

    // Owned strictly by renderDispatcher under hardwareMutex.
    private val pendingLookaheadFrames = ArrayDeque<PendingLookaheadFrame>()
    @Volatile
    private var preCaptureBufferingEnabled = true
    @Volatile
    private var captureMinimumTimestampUs: Long? = null
    @Volatile
    private var acceptingTorchFrames = false
    @Volatile
    private var targetFrameRateHz: Int = frameRateHz.coerceIn(30, 60)

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var videoDrainJob: Job? = null
    private var audioDrainJob: Job? = null
    private var audioRecordJob: Job? = null
    private val renderDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            runnable.run()
        }, "LivePhotoRender")
    }.asCoroutineDispatcher()
    private val hardwareMutex = Mutex()

    @Volatile
    private var lastFrameTimestampUs: Long = 0
    @Volatile
    private var latestOrientationDegrees: Int = 0
    @Volatile
    private var snapshotOrientationDegrees: Int = 0
    private val captureOrientations = ConcurrentHashMap<Long, Int>()
    @Volatile
    private var audioClockOffsetUs: Long = 0L
    @Volatile
    private var audioClockOffsetResolved: Boolean = false
    private var lastKeyframeRequestUs: Long = Long.MIN_VALUE
    private val syncFrameBundle = Bundle().apply {
        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
    }
    private var lastSharedContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0
    private var lastConfiguredFps: Int = 0
    @Volatile
    private var pendingRelease = false

    fun setTargetFrameRate(fps: Int) {
        targetFrameRateHz = fps.coerceIn(30, 60)
    }

    fun updateOpticalConfig(config: LivePhotoOpticalConfig) {
        gyroStabilizer.updateOpticalConfig(config)
    }

    /** 等待进行中的实况后录窗口采集完成，避免重型离线 GPU 显影与 1.5s 后录争抢 GPU。 */
    suspend fun awaitPostRollComplete(maxWaitMs: Long = postCaptureDurationMs + 1_000L) {
        if (activePostRollCount.value <= 0) return
        withTimeoutOrNull(maxWaitMs) {
            activePostRollCount.first { it <= 0 }
        }
    }

    /**
     * 更新实时编码器的配置（如 LUT 或色彩配方）
     */
    fun updateConfig(lutConfig: LutConfig?, params: ColorRecipeParams?) {
        lutRenderer?.updateConfig(lutConfig, params)
    }

    /**
     * 开始录制 (当实况照片模式开启时调用)
     */
    fun startRecording() = synchronized(videoSamplesLock) {
        if (isRunning) return@synchronized
        circularVideoRecorder.startRecording()
        circularAudioRecorder.startRecording()
        captureOrientations.clear()
        latestEncodedVideoTimestampUs.value = Long.MIN_VALUE
        isRunning = true
        lastFrameTimestampUs = 0
        audioClockOffsetUs = 0L
        audioClockOffsetResolved = false
        lastKeyframeRequestUs = Long.MIN_VALUE
        captureMinimumTimestampUs = null
        acceptingTorchFrames = false
        gyroStabilizer.start()
        PLog.d(TAG, "Live Photo recording prepared")
    }

    /**
     * 停止录制 (当实况照片模式关闭或相机关闭时调用)
     */
    fun stopRecording() = synchronized(videoSamplesLock) {
        isRunning = false
        pendingCaptureStart.getAndSet(null)?.let {
            isCapturing = false
            it.ready.cancel()
        }
        circularVideoRecorder.stopRecording()
        circularAudioRecorder.stopRecording()
        if (isCapturing) {
            PLog.d(TAG, "Stop requested while capture in progress, delaying encoder release")
            pendingRelease = true
        } else {
            gyroStabilizer.stop()
            release()
        }
        PLog.d(TAG, "Live Photo recording stopped")
    }

    /**
     * 处理预览帧 (GL 线程调用)
     */
    fun onPreviewFrame(
        textureId: Int,
        transformMatrix: FloatArray,
        width: Int,
        height: Int,
        timestampNs: Long,
        lutConfig: LutConfig?,
        params: ColorRecipeParams?,
        sharedContext: EGLContext,
        sharedDisplay: EGLDisplay,
        orientationDegrees: Int = 0,
        fenceSync: EGLSync? = null,
        onFrameConsumed: (() -> Unit)? = null,
    ) {
        val timestampUs = timestampNs / 1000
        val frameReleased = AtomicBoolean(false)
        fun releasePendingFrame() {
            if (!frameReleased.compareAndSet(false, true)) return
            if (fenceSync != null && fenceSync != EGL15.EGL_NO_SYNC && sharedDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL15.eglDestroySync(sharedDisplay, fenceSync)
            }
            onFrameConsumed?.invoke()
        }

        if (!isRunning ||
            (!preCaptureBufferingEnabled && !acceptingTorchFrames) ||
            timestampUs < (captureMinimumTimestampUs ?: Long.MIN_VALUE) ||
            (lastFrameTimestampUs > 0L && timestampUs <= lastFrameTimestampUs)
        ) {
            releasePendingFrame()
            return
        }

        val effectiveFps = targetFrameRateHz
        val frameGapUs = timestampUs - lastFrameTimestampUs
        if (lastFrameTimestampUs != 0L && frameGapUs > 3_000_000L / effectiveFps) {
            PLog.w(TAG, "Live Photo input gap: ${frameGapUs / 1000}ms (target=${effectiveFps}fps), capturing=$isCapturing")
        }
        lastFrameTimestampUs = timestampUs
        latestOrientationDegrees = normalizeOrientationDegrees(orientationDegrees)
        if (!audioClockOffsetResolved) {
            val boottimeUs = SystemClock.elapsedRealtimeNanos() / 1_000L
            val diffUs = timestampUs - boottimeUs
            audioClockOffsetUs = if (abs(diffUs) > CLOCK_DOMAIN_DIFF_THRESHOLD_US) diffUs else 0L
            audioClockOffsetResolved = true
        }

        val matrix = transformMatrix.clone()
        val queuedAtNs = SystemClock.elapsedRealtimeNanos()
        val job = scope.launch(renderDispatcher) {
            var ownershipTransferred = false
            try {
                hardwareMutex.withLock {
                    if (!isRunning) return@withLock
                    if (!preCaptureBufferingEnabled && !acceptingTorchFrames) return@withLock
                    if (timestampUs < (captureMinimumTimestampUs ?: Long.MIN_VALUE)) return@withLock

                    // 如果上下文发生了变化（比如 App 重入）、画幅尺寸变化或空闲时目标帧率变化，释放旧编码器并清理旧代缓冲
                    val fpsChangedWhileIdle = !isCapturing && lastConfiguredFps != 0 && lastConfiguredFps != effectiveFps
                    if (videoEncoder != null && (
                                (lastSharedContext != EGL14.EGL_NO_CONTEXT && lastSharedContext != sharedContext) ||
                                        (lastWidth != width || lastHeight != height) ||
                                        fpsChangedWhileIdle
                                )
                    ) {
                        PLog.w(
                            TAG,
                            "Shared EGL Context, dimensions, or FPS changed (${lastWidth}x${lastHeight}@${lastConfiguredFps} -> ${width}x${height}@${effectiveFps}), forcing encoder re-init."
                        )
                        discardPendingLookaheadFramesLocked()
                        releaseHardwareLocked()
                        synchronized(videoSamplesLock) {
                            circularVideoRecorder.clear()
                            circularAudioRecorder.clear()
                            videoFormat = null
                            audioFormat = null
                            latestEncodedVideoTimestampUs.value = Long.MIN_VALUE
                        }
                        lastKeyframeRequestUs = Long.MIN_VALUE
                    }

                    if (!isRunning) return@withLock

                    // 延迟初始化编码器
                    if (videoEncoder == null && sharedContext != EGL14.EGL_NO_CONTEXT) {
                        initEncoder(width, height, effectiveFps, lutConfig, params, sharedContext, sharedDisplay)
                        lastSharedContext = sharedContext
                        lastWidth = width
                        lastHeight = height
                        lastConfiguredFps = effectiveFps
                        lastKeyframeRequestUs = Long.MIN_VALUE
                        pendingRelease = false
                    }

                    if (!isRunning) return@withLock

                    pendingLookaheadFrames.addLast(
                        PendingLookaheadFrame(
                            textureId = textureId,
                            matrix = matrix,
                            width = width,
                            height = height,
                            timestampUs = timestampUs,
                            queuedAtNs = queuedAtNs,
                            fenceSync = fenceSync,
                            release = ::releasePendingFrame,
                        )
                    )
                    ownershipTransferred = true

                    val targetLookahead = if (gyroStabilizer.shouldStabilize()) {
                        LivePhotoGyroStabilizer.LOOKAHEAD_FRAMES
                    } else {
                        0
                    }
                    while (pendingLookaheadFrames.size > targetLookahead) {
                        val queuedFrame = pendingLookaheadFrames.removeFirst()
                        try {
                            renderQueuedFrameLocked(queuedFrame)
                        } finally {
                            queuedFrame.release()
                        }
                    }
                }
            } finally {
                if (!ownershipTransferred) {
                    releasePendingFrame()
                }
            }
        }
        if (job.isCancelled) {
            releasePendingFrame()
        }
    }

    private fun renderQueuedFrameLocked(frame: PendingLookaheadFrame) {
        try {
            var syncRequested = false
            pendingCaptureStart.get()?.let { pending ->
                if (!pending.syncFrameRequested && frame.timestampUs >= pending.minimumTimestampUs) {
                    videoEncoder?.setParameters(syncFrameBundle)
                    pending.syncFrameRequested = true
                    syncRequested = true
                }
            }
            if (!syncRequested &&
                (lastKeyframeRequestUs == Long.MIN_VALUE ||
                    frame.timestampUs - lastKeyframeRequestUs >= KEYFRAME_INTERVAL_US)
            ) {
                videoEncoder?.setParameters(syncFrameBundle)
                syncRequested = true
            }
            if (syncRequested) {
                lastKeyframeRequestUs = frame.timestampUs
            }
            val homography = gyroStabilizer.computeHomography(
                frameTimestampUs = frame.timestampUs,
                width = frame.width,
                height = frame.height,
                clockOffsetUs = audioClockOffsetUs,
            )
            val renderStartedNs = SystemClock.elapsedRealtimeNanos()
            lutRenderer?.renderFrame(
                textureId = frame.textureId,
                stMatrix = frame.matrix,
                timestampUs = frame.timestampUs,
                homography = homography,
                fenceSync = frame.fenceSync,
            )
            val renderFinishedNs = SystemClock.elapsedRealtimeNanos()
            val queueDelayMs = (renderStartedNs - frame.queuedAtNs) / 1_000_000
            val renderDurationMs = (renderFinishedNs - renderStartedNs) / 1_000_000
            if (queueDelayMs > 300 || renderDurationMs > 100) {
                PLog.w(
                    TAG,
                    "Live Photo render delay: queue=${queueDelayMs}ms, " +
                        "render=${renderDurationMs}ms, timestampUs=${frame.timestampUs}, capturing=$isCapturing"
                )
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to render Live Photo frame: timestampUs=${frame.timestampUs}", e)
            pendingCaptureStart.get()?.ready?.completeExceptionally(e)
        }
    }

    private fun discardPendingLookaheadFramesLocked() {
        while (pendingLookaheadFrames.isNotEmpty()) {
            pendingLookaheadFrames.removeFirst().release()
        }
    }

    private fun normalizeOrientationDegrees(degrees: Int): Int {
        return when (Math.floorMod(((degrees + 45) / 90) * 90, 360)) {
            90 -> 90
            180 -> 180
            270 -> 270
            else -> 0
        }
    }

    private fun selectHardwareVideoEncoderInfo(mimeType: String): MediaCodecInfo? {
        val codecInfos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        return codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        } ?: codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        }
    }

    private fun resolveEncodedDimensions(
        width: Int,
        height: Int,
        videoCapabilities: MediaCodecInfo.VideoCapabilities?,
    ): Pair<Int, Int> {
        val safeW = width.coerceAtLeast(2)
        val safeH = height.coerceAtLeast(2)
        val longEdge = maxOf(safeW, safeH)
        val scale = if (longEdge > MAX_VIDEO_LONG_EDGE) {
            MAX_VIDEO_LONG_EDGE.toFloat() / longEdge.toFloat()
        } else {
            1f
        }
        val alignW = (videoCapabilities?.widthAlignment ?: 2).coerceAtLeast(2)
        val alignH = (videoCapabilities?.heightAlignment ?: 2).coerceAtLeast(2)
        var targetW = (((safeW * scale) / alignW).roundToInt() * alignW).coerceAtLeast(alignW)
        var targetH = (((safeH * scale) / alignH).roundToInt() * alignH).coerceAtLeast(alignH)
        videoCapabilities?.let { caps ->
            targetW = caps.supportedWidths.clamp(targetW)
            targetH = caps.supportedHeights.clamp(targetH)
            targetW = (targetW / alignW * alignW).coerceAtLeast(alignW)
            targetH = (targetH / alignH * alignH).coerceAtLeast(alignH)
        }
        return targetW to targetH
    }

    private fun selectAvcProfileLevel(capabilities: MediaCodecInfo.CodecCapabilities?): Pair<Int, Int>? {
        val profileLevels = capabilities?.profileLevels ?: return null
        val preferredProfiles = intArrayOf(
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
            MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
        )
        for (preferred in preferredProfiles) {
            val maxLevel = profileLevels
                .filter { it.profile == preferred }
                .maxOfOrNull { it.level }
            if (maxLevel != null) {
                return preferred to maxLevel
            }
        }
        return null
    }

    private fun initEncoder(
        width: Int,
        height: Int,
        fps: Int,
        lutConfig: LutConfig?,
        params: ColorRecipeParams?,
        sharedContext: EGLContext,
        sharedDisplay: EGLDisplay
    ) {
        try {
            val codecInfo = selectHardwareVideoEncoderInfo(MIME_TYPE_VIDEO)
            val capabilities = codecInfo?.let {
                runCatching { it.getCapabilitiesForType(MIME_TYPE_VIDEO) }.getOrNull()
            }
            val videoCapabilities = capabilities?.videoCapabilities
            val (w, h) = resolveEncodedDimensions(width, height, videoCapabilities)
            val fpsFactor = (fps.toDouble() / 30.0).pow(0.6)
            val rawBitrate = (w.toLong() * h.toLong() * BITS_PER_PIXEL_AT_30FPS * fpsFactor)
                .roundToLong()
                .coerceIn(MIN_VIDEO_BITRATE.toLong(), MAX_VIDEO_BITRATE.toLong())
                .toInt()
            val bitrate = videoCapabilities?.bitrateRange?.clamp(rawBitrate) ?: rawBitrate
            val colorConfig = VideoEncoderColorConfig.sdrDisplay("live-photo-sdr")
            val profileLevel = selectAvcProfileLevel(capabilities)
            val supportsVbr = capabilities?.encoderCapabilities?.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            ) == true

            fun buildVideoFormat(includeAdvanced: Boolean): MediaFormat {
                return MediaFormat.createVideoFormat(MIME_TYPE_VIDEO, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    colorConfig.applyTo(this)
                    if (includeAdvanced) {
                        if (supportsVbr) {
                            setInteger(
                                MediaFormat.KEY_BITRATE_MODE,
                                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                            )
                        }
                        profileLevel?.let { (profile, level) ->
                            setInteger(MediaFormat.KEY_PROFILE, profile)
                            setInteger(MediaFormat.KEY_LEVEL, level)
                        }
                    }
                }
            }

            var codec: MediaCodec? = null
            try {
                val createdCodec = if (codecInfo != null) {
                    MediaCodec.createByCodecName(codecInfo.name)
                } else {
                    MediaCodec.createEncoderByType(MIME_TYPE_VIDEO)
                }
                codec = createdCodec
                var usedAdvancedProfile = true
                try {
                    createdCodec.configure(buildVideoFormat(includeAdvanced = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    inputSurface = createdCodec.createInputSurface()
                    createdCodec.start()
                } catch (primaryError: Exception) {
                    PLog.w(TAG, "Primary Live Photo encoder config failed (${primaryError.message}), falling back")
                    usedAdvancedProfile = false
                    inputSurface?.release()
                    inputSurface = null
                    createdCodec.reset()
                    createdCodec.configure(buildVideoFormat(includeAdvanced = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    inputSurface = createdCodec.createInputSurface()
                    createdCodec.start()
                }
                videoEncoder = createdCodec

                // Audio Record & Encoder
                initAudio()

                lutRenderer = HardwareLutVideoRenderer(w, h, lutConfig, params, colorConfig).apply {
                    initialize(inputSurface!!, sharedContext, sharedDisplay)
                }

                startDraining()
                PLog.i(
                    TAG,
                    "Encoders initialized: ${w}x${h}@${fps}fps (input=${width}x${height}), bitrate=$bitrate, " +
                        "codec=${codecInfo?.name ?: "default"}, profile=${if (usedAdvancedProfile) profileLevel?.first else null}, " +
                        "color=${colorConfig.colorStandard}/${colorConfig.colorTransfer}/${colorConfig.colorRange}"
                )
            } catch (e: Exception) {
                if (videoEncoder == null) {
                    runCatching { inputSurface?.release() }
                    inputSurface = null
                    runCatching { codec?.release() }
                }
                throw e
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to init encoders", e)
        }
    }

    private fun initAudio() {
        try {
            val bufferSize = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (bufferSize <= 0) return

            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize * 2
            ).apply {
                if (state == AudioRecord.STATE_INITIALIZED) {
                    startRecording()
                } else {
                    PLog.e(TAG, "AudioRecord state not initialized")
                    return
                }
            }

            val format = MediaFormat.createAudioFormat(MIME_TYPE_AUDIO, AUDIO_SAMPLE_RATE, AUDIO_CHANNEL_COUNT).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }

            audioEncoder = MediaCodec.createEncoderByType(MIME_TYPE_AUDIO).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            startAudioRecordingLoop()
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to init audio", e)
        }
    }

    private fun resolveAudioCaptureTimeUs(
        recorder: AudioRecord,
        firstFramePosition: Long,
        fallbackStartNs: Long,
    ): Long {
        val timestamp = AudioTimestamp()
        val timestampAvailable = recorder.getTimestamp(
            timestamp,
            AudioTimestamp.TIMEBASE_BOOTTIME,
        ) == AudioRecord.SUCCESS && timestamp.nanoTime > 0L
        val captureTimeNs = if (timestampAvailable) {
            timestamp.nanoTime + (firstFramePosition - timestamp.framePosition) * 1_000_000_000L / AUDIO_SAMPLE_RATE
        } else {
            fallbackStartNs + firstFramePosition * 1_000_000_000L / AUDIO_SAMPLE_RATE
        }
        return captureTimeNs / 1_000L + audioClockOffsetUs
    }

    private fun startAudioRecordingLoop() {
        audioRecordJob = scope.launch {
            val buffer = ByteArray(2048)
            var totalFramesRead = 0L
            var lastQueuedPtsUs = Long.MIN_VALUE
            var fallbackStartNs = 0L
            while (isActive && isRunning) {
                try {
                    val record = audioRecord ?: break
                    val encoder = audioEncoder ?: break
                    val len = record.read(buffer, 0, buffer.size)
                    if (len > 0 && isRunning) {
                        val validBytes = len - (len % AUDIO_BYTES_PER_FRAME)
                        if (validBytes <= 0) continue
                        val firstFramePosition = totalFramesRead
                        val framesRead = (validBytes / AUDIO_BYTES_PER_FRAME).toLong()
                        totalFramesRead += framesRead
                        if (fallbackStartNs == 0L) {
                            fallbackStartNs = SystemClock.elapsedRealtimeNanos() -
                                framesRead * 1_000_000_000L / AUDIO_SAMPLE_RATE
                        }
                        val chunkBasePtsUs = resolveAudioCaptureTimeUs(record, firstFramePosition, fallbackStartNs)
                        var offset = 0
                        while (offset < validBytes && isActive && isRunning) {
                            val inputBufferIndex = try {
                                encoder.dequeueInputBuffer(10_000L)
                            } catch (e: IllegalStateException) {
                                offset = validBytes
                                break
                            }
                            if (!isActive || !isRunning) break
                            if (inputBufferIndex < 0) continue
                            val inputBuffer = encoder.getInputBuffer(inputBufferIndex)
                            if (inputBuffer == null) {
                                try {
                                    encoder.queueInputBuffer(inputBufferIndex, 0, 0, 0L, 0)
                                } catch (e: IllegalStateException) {
                                    break
                                }
                                continue
                            }
                            inputBuffer.clear()
                            val maxChunkBytes = inputBuffer.remaining() - (inputBuffer.remaining() % AUDIO_BYTES_PER_FRAME)
                            if (maxChunkBytes <= 0) break
                            val chunkSize = minOf(validBytes - offset, maxChunkBytes)
                            val frameOffset = (offset / AUDIO_BYTES_PER_FRAME).toLong()
                            val rawPtsUs = chunkBasePtsUs + frameOffset * 1_000_000L / AUDIO_SAMPLE_RATE
                            val ptsUs = if (lastQueuedPtsUs == Long.MIN_VALUE) {
                                rawPtsUs
                            } else {
                                maxOf(rawPtsUs, lastQueuedPtsUs + 1L)
                            }
                            inputBuffer.put(buffer, offset, chunkSize)
                            try {
                                encoder.queueInputBuffer(inputBufferIndex, 0, chunkSize, ptsUs, 0)
                            } catch (e: IllegalStateException) {
                                break
                            }
                            lastQueuedPtsUs = ptsUs
                            offset += chunkSize
                        }
                    }
                } catch (e: Exception) {
                    if (e !is IllegalStateException) {
                        PLog.e(TAG, "Error in audio recording loop", e)
                    }
                    break
                }
            }
        }
    }

    fun setPreCaptureBufferingEnabled(enabled: Boolean) {
        preCaptureBufferingEnabled = enabled
    }

    fun finishTorchRecording(cancelled: Boolean = false) {
        acceptingTorchFrames = false
        if (cancelled) {
            isCapturing = false
            captureMinimumTimestampUs?.let(::releaseCaptureRetention)
        }
    }

    private fun retainCaptureFrom(timestampUs: Long) {
        circularVideoRecorder.retainFrom(timestampUs)
        circularAudioRecorder.retainFrom(timestampUs)
    }

    private fun releaseCaptureRetention(timestampUs: Long) {
        circularVideoRecorder.releaseRetention(timestampUs)
        circularAudioRecorder.releaseRetention(timestampUs)
    }

    fun cancelCapture(captureStartTimestampUs: Long) {
        releaseCaptureRetention(captureStartTimestampUs)
        captureOrientations.remove(captureStartTimestampUs)
        if (captureMinimumTimestampUs == captureStartTimestampUs) {
            isCapturing = false
        }
    }

    /** Begin a capture on a decodable frame after the camera confirms torch illumination. */
    fun startCaptureAfterTorch(minimumTimestampUs: Long, onReady: (Long?) -> Unit): Job {
        val pending = PendingCaptureStart(minimumTimestampUs)
        val orientation = latestOrientationDegrees
        retainCaptureFrom(minimumTimestampUs)
        captureMinimumTimestampUs = minimumTimestampUs
        snapshotOrientationDegrees = orientation
        pendingCaptureStart.getAndSet(pending)?.ready?.cancel()
        isCapturing = true
        acceptingTorchFrames = true
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var startTimestampUs: Long? = null
            try {
                check(isRunning) { "Live Photo recorder is not running" }
                startTimestampUs = withTimeout(CAPTURE_START_TIMEOUT_MS) { pending.ready.await() }
                if (startTimestampUs != minimumTimestampUs) {
                    retainCaptureFrom(startTimestampUs)
                    releaseCaptureRetention(minimumTimestampUs)
                }
                captureOrientations[startTimestampUs] = orientation
                captureMinimumTimestampUs = startTimestampUs
                snapshotTimestampUs = startTimestampUs
                PLog.i(TAG, "Torch video started: minimum=$minimumTimestampUs, keyframe=$startTimestampUs")
            } catch (e: TimeoutCancellationException) {
                PLog.e(TAG, "Timed out waiting for torch video keyframe", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to start torch video", e)
            } finally {
                if (pendingCaptureStart.compareAndSet(pending, null) && startTimestampUs == null) {
                    isCapturing = false
                    acceptingTorchFrames = false
                }
                if (startTimestampUs == null) releaseCaptureRetention(minimumTimestampUs)
            }
            onReady(startTimestampUs)
        }
    }

    /**
     * 触发快照 (拍照时调用)
     */
    fun snapshot(): Long? = synchronized(videoSamplesLock) {
        if (!isRunning) return@synchronized null

        // 使用最近一帧的时间戳作为基准，避免时钟源不一致问题
        val centerUs = lastFrameTimestampUs.takeIf { it != 0L }
            ?: android.os.SystemClock.elapsedRealtimeNanos() / 1000
        val retainedStartUs = findSnapshotStart(centerUs, latestStartUs = Long.MAX_VALUE)
        beginSnapshot(centerUs, retainedStartUs)
        retainedStartUs
    }

    /** Retains pre-roll for a cached still only when an earlier decodable start is available. */
    internal fun snapshotAt(imageTimestampUs: Long): Long? = synchronized(videoSamplesLock) {
        if (!isRunning || imageTimestampUs <= 0L) return@synchronized null
        val retainedStartUs = findSnapshotStart(imageTimestampUs, latestStartUs = imageTimestampUs)
            ?: return@synchronized null
        beginSnapshot(imageTimestampUs, retainedStartUs)
        retainedStartUs
    }

    private fun findSnapshotStart(centerUs: Long, latestStartUs: Long): Long? {
        val samples = circularVideoRecorder.snapshot()
        val desiredStartUs = minOf(centerUs - bufferDurationMs * 1000, latestStartUs)
        val keyframe = samples.lastOrNull {
            it.info.presentationTimeUs <= desiredStartUs &&
                (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        } ?: samples.firstOrNull {
            it.info.presentationTimeUs <= latestStartUs &&
                (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        }
        return keyframe?.info?.presentationTimeUs
    }

    private fun beginSnapshot(centerUs: Long, retainedStartUs: Long?) {
        val orientation = latestOrientationDegrees
        retainedStartUs?.let {
            retainCaptureFrom(it)
            captureOrientations[it] = orientation
        }
        snapshotOrientationDegrees = orientation
        snapshotTimestampUs = centerUs
        isCapturing = true
        captureMinimumTimestampUs = retainedStartUs
        PLog.i(TAG, "Live Photo snapshot: shutter=$centerUs, retainedStart=$retainedStartUs, orientation=$orientation")
    }

    /**
     * 完成并生成视频 (拍照后延迟调用)
     * @param imageTimestampUs 可选的图像精确时间戳（纳秒/1000），若不传则使用 snapshot 时的预览时间戳
     */
    fun recordVideo(
        imageTimestampUs: Long? = null,
        captureStartTimestampUs: Long? = null,
        onCaptured: (File, Long) -> Unit
    ) {
        val centerTs = imageTimestampUs ?: snapshotTimestampUs
        val startTimeUs = centerTs - bufferDurationMs * 1000
        val endTimeUs = centerTs + postCaptureDurationMs * 1000
        activePostRollCount.update { it + 1 }
        var postRollCounted = true
        fun finishPostRollWindow() {
            if (postRollCounted) {
                postRollCounted = false
                activePostRollCount.update { (it - 1).coerceAtLeast(0) }
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                PLog.i(TAG, "Waiting for Live Photo post-roll: center=$centerTs, end=$endTimeUs, " +
                    "preview=$lastFrameTimestampUs, encoded=${latestEncodedVideoTimestampUs.value}, " +
                    "retainedStart=$captureStartTimestampUs")
                // RAWmax processing can delay encoder output. Wait for the actual end
                // of the requested interval, or cut off the tail early if sustained
                // post-shutter phone lowering/whipping is detected via gyroscope.
                val cutoffEndUs = MutableStateFlow(endTimeUs)
                val sensorManager = if (postCaptureDurationMs * 1000L > MIN_POST_ROLL_BEFORE_CUTOFF_US) {
                    context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                } else {
                    null
                }
                val gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
                val gyroListener = if (gyroSensor != null) {
                    object : SensorEventListener {
                        private var highMotionStartUs = Long.MIN_VALUE
                        private var triggered = false

                        override fun onSensorChanged(event: SensorEvent) {
                            if (triggered) return
                            val eventTsUs = event.timestamp / 1_000L + audioClockOffsetUs
                            if (eventTsUs < centerTs + TAIL_MOTION_ARM_DELAY_US || eventTsUs >= endTimeUs) {
                                return
                            }
                            val wx = event.values[0]
                            val wy = event.values[1]
                            val wz = event.values[2]
                            val omega = sqrt(wx * wx + wy * wy + wz * wz)
                            if (omega >= TAIL_MOTION_ANGULAR_SPEED_RAD_S) {
                                if (highMotionStartUs == Long.MIN_VALUE) {
                                    highMotionStartUs = eventTsUs
                                }
                                if (eventTsUs >= centerTs + MIN_POST_ROLL_BEFORE_CUTOFF_US &&
                                    eventTsUs - highMotionStartUs >= TAIL_MOTION_SUSTAINED_US
                                ) {
                                    triggered = true
                                    val minEndUs = centerTs + MIN_POST_ROLL_BEFORE_CUTOFF_US
                                    val trimmedEndUs = (highMotionStartUs - TAIL_MOTION_ROLLBACK_US)
                                        .coerceIn(minEndUs, endTimeUs)
                                    cutoffEndUs.value = minOf(cutoffEndUs.value, trimmedEndUs)
                                }
                            } else if (omega < TAIL_MOTION_ANGULAR_SPEED_RAD_S * 0.7f) {
                                highMotionStartUs = Long.MIN_VALUE
                            }
                        }

                        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                    }
                } else {
                    null
                }
                if (gyroSensor != null && gyroListener != null) {
                    runCatching {
                        sensorManager.registerListener(gyroListener, gyroSensor, SensorManager.SENSOR_DELAY_GAME)
                    }
                }
                try {
                    withTimeout(postCaptureDurationMs + CAPTURE_START_TIMEOUT_MS) {
                        combine(latestEncodedVideoTimestampUs, cutoffEndUs) { encodedTs, targetEndTs ->
                            encodedTs >= targetEndTs
                        }.first { it }
                    }
                } finally {
                    if (gyroListener != null) {
                        runCatching { sensorManager?.unregisterListener(gyroListener) }
                    }
                }
                finishPostRollWindow()
                val effectiveEndTimeUs = cutoffEndUs.value
                if (effectiveEndTimeUs < endTimeUs) {
                    PLog.i(
                        TAG,
                        "Live Photo tail motion cutoff triggered: trimmed ${(endTimeUs - effectiveEndTimeUs) / 1000}ms " +
                            "(postRoll=${(effectiveEndTimeUs - centerTs) / 1000}ms, effectiveEnd=$effectiveEndTimeUs)"
                    )
                }

                val currentVideoSamples = circularVideoRecorder.snapshot()
                val currentAudioSamples = circularAudioRecorder.snapshot()
                if (currentVideoSamples.isEmpty()) {
                    PLog.e(TAG, "No video samples in buffer")
                    onCaptured(File("error"), 0L)
                    return@launch
                }

                val firstSampleTs = currentVideoSamples.first().info.presentationTimeUs
                val lastSampleTs = currentVideoSamples.last().info.presentationTimeUs
                check(centerTs in firstSampleTs..lastSampleTs && lastSampleTs >= effectiveEndTimeUs) {
                    "Live Photo interval unavailable: center=$centerTs, end=$effectiveEndTimeUs, " +
                        "available=[$firstSampleTs, $lastSampleTs], retainedStart=$captureStartTimestampUs"
                }

                PLog.i(TAG, "Live Photo interval: center=$centerTs, range=[$startTimeUs, $effectiveEndTimeUs], " +
                    "available=[$firstSampleTs, $lastSampleTs], retainedStart=$captureStartTimestampUs")

                // Retention protects old samples while RAWmax collects/processes its frames;
                // the photo timestamp still determines the 1.5s pre-roll to export.
                val earliestStartUs = captureStartTimestampUs ?: Long.MIN_VALUE
                var startIndex = currentVideoSamples.indexOfLast {
                    it.info.presentationTimeUs in earliestStartUs..startTimeUs &&
                        (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                }

                // A newly opened camera or torch capture may not have a full pre-roll yet.
                if (startIndex == -1) {
                    startIndex = currentVideoSamples.indexOfFirst {
                        it.info.presentationTimeUs >= earliestStartUs &&
                            (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    }
                }

                if (startIndex == -1 || videoFormat == null) {
                    PLog.e(TAG, "No keyframe or format to mux (format=${videoFormat != null})")
                    onCaptured(File("error"), 0L) // Notify failure to prevent hang
                    return@launch
                }

                // 构建最终视频样本列表，直到 effectiveEndTimeUs
                val muxVideoSamples = mutableListOf<CircularSampleRecorder.Sample>()
                for (i in startIndex until currentVideoSamples.size) {
                    val sample = currentVideoSamples[i]
                    muxVideoSamples.add(sample)
                    if (sample.info.presentationTimeUs >= effectiveEndTimeUs) break
                }

                if (muxVideoSamples.size < 2) {
                    PLog.e(TAG, "Too few video samples for video: ${muxVideoSamples.size}")
                    onCaptured(File("error"), 0L) // Notify failure
                    return@launch
                }

                val finalVideoStartTs = muxVideoSamples.first().info.presentationTimeUs
                val finalVideoEndTs = muxVideoSamples.last().info.presentationTimeUs
                check(captureStartTimestampUs == null || centerTs in finalVideoStartTs..finalVideoEndTs) {
                    "Still timestamp $centerTs outside Live Photo video [$finalVideoStartTs, $finalVideoEndTs]"
                }

                // 过滤出相同时间段的音频样本
                val muxAudioSamples = currentAudioSamples.filter {
                    it.info.presentationTimeUs in finalVideoStartTs..finalVideoEndTs
                }

                if (muxAudioSamples.isEmpty() && !currentAudioSamples.isEmpty()) {
                    PLog.w(
                        TAG,
                        "Audio samples exist but none match video range. Video: [$finalVideoStartTs, $finalVideoEndTs], Audio range: [${currentAudioSamples.first().info.presentationTimeUs}, ${currentAudioSamples.last().info.presentationTimeUs}]"
                    )
                }

                PLog.d(TAG, "Selected ${muxVideoSamples.size} video, ${muxAudioSamples.size} audio samples")
                PLog.d(
                    TAG,
                    "Selected range: [$finalVideoStartTs, $finalVideoEndTs], duration: ${(finalVideoEndTs - finalVideoStartTs) / 1000}ms"
                )

                val videoFile = File(context.cacheDir, "livephoto_${java.util.UUID.randomUUID()}.mp4")
                val orientationDegrees = captureStartTimestampUs?.let { captureOrientations.remove(it) }
                    ?: snapshotOrientationDegrees

                // 封装 MP4
                muxVideo(videoFile, muxVideoSamples, muxAudioSamples, orientationDegrees)

                // 计算拍照时刻在视频中的相对时间戳
                val presentationTimestampUs = centerTs - finalVideoStartTs

                onCaptured(videoFile, presentationTimestampUs)

            } catch (e: Exception) {
                PLog.e(TAG, "Failed to finish Live Photo capture: center=$centerTs, end=$endTimeUs, " +
                    "preview=$lastFrameTimestampUs, encoded=${latestEncodedVideoTimestampUs.value}, " +
                    "retainedStart=$captureStartTimestampUs, running=$isRunning, " +
                    "draining=${videoDrainJob?.isActive}", e)
                onCaptured(File("error"), 0L)
            } finally {
                finishPostRollWindow()
                captureStartTimestampUs?.let {
                    releaseCaptureRetention(it)
                    captureOrientations.remove(it)
                }
                if (captureMinimumTimestampUs == captureStartTimestampUs) {
                    isCapturing = false
                }
                if (pendingRelease) {
                    PLog.d(TAG, "Executing delayed encoder release")
                    synchronized(videoSamplesLock) {
                        if (!isRunning) {
                            gyroStabilizer.stop()
                        }
                    }
                    release()
                    pendingRelease = false
                }
            }
        }
    }

    private fun startDraining() {
        videoDrainJob = scope.launch {
            val bufferInfo = MediaCodec.BufferInfo()
            while (isActive && isRunning) {
                try {
                    val encoderRef = videoEncoder ?: break
                    val outputBufferIndex = try {
                        encoderRef.dequeueOutputBuffer(bufferInfo, 10_000L)
                    } catch (e: IllegalStateException) {
                        // 编码器可能在 dequeue 时被 stop 了
                        PLog.d(TAG, "Video encoder dequeue cancelled (encoder stopped)")
                        break
                    }
                    if (!isActive || !isRunning) break

                    if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(this@LivePhotoRecorder) {
                            videoFormat = encoderRef.outputFormat
                        }
                        PLog.d(TAG, "Video encoder format changed: $videoFormat")
                    } else if (outputBufferIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        //PLog.v(TAG, "Video encoder dequeue timeout")
                    } else if (outputBufferIndex >= 0) {
                        val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val outputBuffer = encoderRef.getOutputBuffer(outputBufferIndex)
                        if (!isCodecConfig && outputBuffer != null && bufferInfo.size > 0) {
                            synchronized(videoSamplesLock) {
                                circularVideoRecorder.addSample(outputBuffer, bufferInfo)
                            }
                            latestEncodedVideoTimestampUs.value = bufferInfo.presentationTimeUs
                            pendingCaptureStart.get()?.let { pending ->
                                if (bufferInfo.presentationTimeUs >= pending.minimumTimestampUs &&
                                    (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                ) {
                                    pending.ready.complete(bufferInfo.presentationTimeUs)
                                }
                            }
                        }
                        encoderRef.releaseOutputBuffer(outputBufferIndex, false)
                    }
                } catch (e: Exception) {
                    PLog.e(TAG, "Error draining video encoder", e)
                    break
                }
            }
        }

        audioDrainJob = scope.launch {
            val bufferInfo = MediaCodec.BufferInfo()
            while (isActive && isRunning) {
                try {
                    val encoderRef = audioEncoder ?: break
                    val outputBufferIndex = try {
                        encoderRef.dequeueOutputBuffer(bufferInfo, 10_000L)
                    } catch (e: IllegalStateException) {
                        PLog.d(TAG, "Audio encoder dequeue cancelled (encoder stopped)")
                        break
                    }
                    if (!isActive || !isRunning) break

                    if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(this@LivePhotoRecorder) {
                            audioFormat = encoderRef.outputFormat
                        }
                        PLog.d(TAG, "Audio encoder format changed: $audioFormat")
                    } else if (outputBufferIndex >= 0) {
                        val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val outputBuffer = encoderRef.getOutputBuffer(outputBufferIndex)
                        if (!isCodecConfig && outputBuffer != null && bufferInfo.size > 0) {
                            circularAudioRecorder.addSample(outputBuffer, bufferInfo)
                        }
                        encoderRef.releaseOutputBuffer(outputBufferIndex, false)
                    }
                } catch (e: IllegalStateException) {
                    PLog.w(TAG, "Error draining audio encoder", e)
                    break
                } catch (e: Exception) {
                    PLog.e(TAG, "Error draining audio encoder", e)
                    break
                }
            }
        }
    }

    private fun muxVideo(
        outputFile: File,
        videoSamples: List<CircularSampleRecorder.Sample>,
        audioSamples: List<CircularSampleRecorder.Sample>,
        orientationDegrees: Int,
    ) {
        val vFormat = synchronized(this) { videoFormat }
        val aFormat = synchronized(this) { audioFormat }
        if (vFormat == null) {
            PLog.e(TAG, "Cannot mux video: videoFormat is null")
            return
        }
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        try {
            muxer.setOrientationHint(normalizeOrientationDegrees(orientationDegrees))
            val videoTrackIndex = muxer.addTrack(vFormat)
            val audioTrackIndex = if (aFormat != null && audioSamples.isNotEmpty()) muxer.addTrack(aFormat) else -1
            muxer.start()
            started = true

            val baseTimeUs = videoSamples.first().info.presentationTimeUs
            var lastVideoPtsUs = -1L
            videoSamples.forEach { sample ->
                val relPtsUs = sample.info.presentationTimeUs - baseTimeUs
                if (relPtsUs < 0L || relPtsUs <= lastVideoPtsUs) return@forEach
                val info = MediaCodec.BufferInfo()
                info.set(0, sample.info.size, relPtsUs, sample.info.flags)
                val buffer = ByteBuffer.wrap(sample.data)
                muxer.writeSampleData(videoTrackIndex, buffer, info)
                lastVideoPtsUs = relPtsUs
            }

            if (audioTrackIndex != -1) {
                var lastAudioPtsUs = -1L
                audioSamples.forEach { sample ->
                    val relPtsUs = sample.info.presentationTimeUs - baseTimeUs
                    if (relPtsUs < 0L || relPtsUs <= lastAudioPtsUs) return@forEach
                    val info = MediaCodec.BufferInfo()
                    info.set(0, sample.info.size, relPtsUs, sample.info.flags)
                    val buffer = ByteBuffer.wrap(sample.data)
                    muxer.writeSampleData(audioTrackIndex, buffer, info)
                    lastAudioPtsUs = relPtsUs
                }
            }
            muxer.stop()
            started = false
            PLog.d(
                TAG,
                "Muxed ${videoSamples.size} video and ${audioSamples.size} audio samples " +
                    "(orientation=${normalizeOrientationDegrees(orientationDegrees)}) to ${outputFile.name}"
            )
        } finally {
            if (started) {
                runCatching { muxer.stop() }
            }
            runCatching { muxer.release() }
        }
    }

    fun release() {
        synchronized(videoSamplesLock) {
            isRunning = false
        }
        // 不要在这里立刻置空 videoFormat，因为异步的 recordVideo 还需要它进行 mux
        scope.launch(renderDispatcher) {
            hardwareMutex.withLock {
                releaseHardwareLocked()
            }
        }
    }

    private suspend fun releaseHardwareLocked() {
        val jobs = listOfNotNull(videoDrainJob, audioDrainJob, audioRecordJob)
        videoDrainJob = null
        audioDrainJob = null
        audioRecordJob = null

        jobs.forEach { it.cancel() }
        jobs.joinAll()

        internalReleaseLocked()
    }

    private fun internalReleaseLocked() {
        discardPendingLookaheadFramesLocked()
        videoEncoder?.let {
            try {
                it.stop()
                it.release()
            } catch (e: Exception) {
                PLog.w(TAG, "Error releasing video encoder: ${e.message}")
            }
        }
        videoEncoder = null
        inputSurface = null

        audioEncoder?.let {
            try {
                it.stop()
                it.release()
            } catch (e: Exception) {
                PLog.w(TAG, "Error releasing audio encoder: ${e.message}")
            }
        }
        audioEncoder = null

        audioRecord?.let {
            try {
                it.stop()
                it.release()
            } catch (e: Exception) {
                PLog.w(TAG, "Error releasing audio record: ${e.message}")
            }
        }
        audioRecord = null

        lutRenderer?.release()
        lutRenderer = null

        // 核心修复：不要在这里调用 circularVideoRecorder.release()。
        // 因为 release() 是异步执行的，如果此时用户已经重新打开了相机（Session B），
        // 调用 circularVideoRecorder.release() 会把已经开始的 Session B 也关掉（isRecording=false）。
        // 样本缓冲区的生命周期应由 startRecording / stopRecording 同步控制。

        lastSharedContext = EGL14.EGL_NO_CONTEXT
        PLog.d(TAG, "Live Photo hardware resources released")
    }

    // 简单透出状态
    fun isRecording(): Boolean = isRunning
    fun isCapturing(): Boolean = isCapturing
}
