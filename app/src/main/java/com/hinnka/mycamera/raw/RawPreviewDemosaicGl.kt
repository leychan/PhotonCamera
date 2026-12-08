package com.hinnka.mycamera.raw

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import android.opengl.GLES30
import android.opengl.GLES31
import android.util.Half
import com.hinnka.mycamera.camera.PreviewRawFrame
import com.hinnka.mycamera.camera.RawBlackBorderCrop
import com.hinnka.mycamera.lut.VideoRenderTiming
import com.hinnka.mycamera.lut.compute
import com.hinnka.mycamera.lut.cpu
import com.hinnka.mycamera.processor.GlesComputeWorkGroup
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.utils.RawProcessor
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.roundToInt

/** Develops preview-size, un-white-balanced camera RGB from a matched Camera2 RAW frame. */
internal class RawPreviewDemosaicGl(private val timing: VideoRenderTiming? = null) {
    data class Frame(
        val textureId: Int,
        val width: Int,
        val height: Int,
        val metadata: RawMetadata,
        val crop: RawPhysicalCrop,
        val faceSamplingArea: PhotonPgtmSamplingArea?,
        val warmingLiveTargets: Boolean,
        val highResolutionReady: Boolean,
    )

    private data class CropKey(
        val width: Int,
        val height: Int,
        val characteristics: CameraCharacteristics,
        val scalerCrop: Rect?,
        val zoomRatio: Float?,
        val distortionMode: Int?,
        val streamAspectRatio: Float?,
        val rawBlackBorderCrop: RawBlackBorderCrop?,
    )

    private class Texture(private val filter: Int, private val label: String) {
        var id = 0
            private set
        private var format = 0
        private var width = 0
        private var height = 0

        fun matches(width: Int, height: Int) = id != 0 && this.width == width && this.height == height

        fun ensure(format: Int, width: Int, height: Int) {
            if (id != 0 && this.format == format && this.width == width && this.height == height) return
            release()
            id = MgcGlesSurfaces.texture(format, width, height, label, filter)
            this.format = format
            this.width = width
            this.height = height
        }

        fun release() {
            MgcGlesSurfaces.deleteTextures(id)
            reset()
        }

        fun reset() {
            id = 0
            format = 0
            width = 0
            height = 0
        }
    }

    private class InputSlot {
        val texture = Texture(GLES30.GL_NEAREST, "RAW preview input")
        private var fence = 0L

        fun retire() {
            check(fence == 0L)
            fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            if (fence == 0L) {
                val glError = GLES30.glGetError()
                release()
                error("Unable to fence RAW preview input, GL error 0x${glError.toString(16)}")
            }
        }

        fun awaitReuse(isCurrent: () -> Boolean): Boolean {
            if (fence == 0L) return isCurrent()
            var flags = GLES30.GL_SYNC_FLUSH_COMMANDS_BIT
            var result: Int
            do {
                // Leave the fence attached to the slot when Camera2 retires this RAW stream.
                if (!isCurrent()) return false
                result = GLES30.glClientWaitSync(fence, flags, 5_000_000L)
                flags = 0
            } while (result == GLES30.GL_TIMEOUT_EXPIRED)
            if (result != GLES30.GL_ALREADY_SIGNALED && result != GLES30.GL_CONDITION_SATISFIED) {
                val glError = GLES30.glGetError()
                release()
                error("RAW preview upload slot fence wait failed: $result, GL error 0x${glError.toString(16)}")
            }
            GLES30.glDeleteSync(fence)
            fence = 0L
            return isCurrent()
        }

        fun release() {
            if (fence != 0L) GLES30.glDeleteSync(fence)
            texture.release()
            reset()
        }

        fun reset() {
            fence = 0L
            texture.reset()
        }
    }

    private class Program(val id: Int) {
        private fun uniform(name: String) = GLES31.glGetUniformLocation(id, name)

        val raw = uniform("uRaw")
        val rawPacking = uniform("uRawPacking")
        val shading = uniform("uLensShading")
        val cellSize = uniform("uCellSize")
        val previewSize = uniform("uPreviewSize")
        val blackLevel = uniform("uBlackLevel")
        val whiteLevel = uniform("uWhiteLevel")
        val cameraWhite = uniform("uCameraWhite")
        val cfaOffsets = uniform("uCfaOffsets")
        val shadingEnabled = uniform("uShadingEnabled")
        val shadingActiveSize = uniform("uShadingActiveSize")
        val shadingOrigin = uniform("uShadingOrigin")
        val sensorRowPhase = uniform("uSensorRowPhase")
    }

    private val inputs = Array(2) { InputSlot() }
    private var activeInput: InputSlot? = null
    private var nextInput = 0
    private val shading = Texture(GLES30.GL_LINEAR, "RAW preview shading")
    private val liveOutput = Texture(GLES30.GL_LINEAR, "Live RAW preview output")
    private val output = Texture(GLES30.GL_LINEAR, "RAW preview output")
    private var program: Program? = null
    private var mhcProgram: Program? = null
    private var mhcAttempted = false
    private var initializationAttempted = false
    val hasFailedInitialization: Boolean
        get() = initializationAttempted && program == null
    private var maxTextureSize = 0
    private var cropKey: CropKey? = null
    private var lastCrop: RawPhysicalCrop? = null
    private var lastShadingMap: FloatArray? = null
    private var lastShadingWidth = 0
    private var lastShadingHeight = 0
    private var packedShadingMap: ShortBuffer? = null
    private var rejectedBlackLevelOverrideBits: Int? = null

    /** Uploads the borrowed image. The returned textures remain valid until the next render call. */
    fun render(
        frame: PreviewRawFrame,
        maxLongEdge: Int = 1280,
        streamAspectRatio: Float? = null,
        warmLiveTargets: ((Int, Int) -> Boolean)? = null,
        isCurrent: () -> Boolean = { true },
    ): Frame? = timing.cpu("raw.demosaic.total") {
        require(maxLongEdge > 0)
        if (!isCurrent()) return@cpu null
        try {
            // A redraw can re-meter the latest frame, so retire its Bayer texture only at
            // the next ingest, after all demosaic and AE reads have been submitted.
            val previousInput = activeInput
            activeInput = null
            previousInput?.retire()
            val image = frame.image.image
            val characteristics = frame.characteristics
            val width = image.width
            val height = image.height
            val format = image.format
            val groupShift = when (format) {
                ImageFormat.RAW_SENSOR -> 0
                ImageFormat.RAW10 -> 2
                ImageFormat.RAW12 -> 1
                else -> return@cpu null
            }
            val isPacked = groupShift != 0
            val groupPixels = 1 shl groupShift
            // RAW frames from monochrome or non-Bayer sources have a different sample layout.
            val cfa = frame.cfaPatternOverride
                ?: characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
                ?: return@cpu null
            if (cfa !in CFA_OFFSETS.indices) return@cpu null
            val cellProgram = getProgram() ?: return@cpu null
            val crop = timing.cpu("raw.demosaic.crop") {
                resolveCrop(width, height, characteristics, frame.result, streamAspectRatio, frame.rawBlackBorderCrop)
            }
            val source = crop.sourceBounds
            // Packed rows must start on a whole group. The shader skips any leading sites.
            val groupBytes = groupPixels + 1
            val inputRegion = if (isPacked) {
                Rect(
                    (source.left shr groupShift) * groupBytes,
                    source.top,
                    ((source.right + groupPixels - 1) shr groupShift) * groupBytes,
                    source.bottom,
                )
            } else {
                source
            }
            val sourceRowWidth = if (isPacked) (width shr groupShift) * groupBytes else width
            val inputWidth = sourceRowWidth.coerceAtMost(maxTextureSize)
            val inputHeight = height.coerceAtMost(maxTextureSize)
            if (inputRegion.width() > inputWidth || inputRegion.height() > inputHeight) return@cpu null
            val metadata = timing.cpu("raw.demosaic.metadata") { resolveMetadata(frame, width, height, format) }
            if (metadata.blackLevel.any { !it.isFinite() || it >= metadata.whiteLevel }) return@cpu null

            val cellWidth = crop.width / 2
            val cellHeight = crop.height / 2
            val cellLongEdge = maxOf(cellWidth, cellHeight)
            val sensorLongEdge = maxOf(crop.width, crop.height)
            val highResolution = maxLongEdge > 1280 && sensorLongEdge > 1280
            val mhc = if (highResolution) getMhcProgram() else null
            val desiredScale = minOf(1.0, minOf(maxLongEdge, 1920).toDouble() / sensorLongEdge)
            val desiredWidth = ((crop.width * desiredScale / 2).roundToInt() * 2).coerceAtLeast(2)
            val desiredHeight = ((crop.height * desiredScale / 2).roundToInt() * 2).coerceAtLeast(2)
            val warming = when {
                mhc == null -> false
                !liveOutput.matches(desiredWidth, desiredHeight) -> {
                    liveOutput.ensure(GLES30.GL_RGBA16F, desiredWidth, desiredHeight)
                    true
                }
                else -> warmLiveTargets?.invoke(desiredWidth, desiredHeight) == false
            }
            val useMhc = mhc != null && !warming
            val cellScale = minOf(1.0, minOf(1280, maxLongEdge).toDouble() / cellLongEdge)
            val previewWidth = if (useMhc) desiredWidth else (cellWidth * cellScale).roundToInt().coerceAtLeast(1)
            val previewHeight = if (useMhc) desiredHeight else (cellHeight * cellScale).roundToInt().coerceAtLeast(1)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            val slot = inputs[nextInput]
            if (!timing.cpu("raw.demosaic.uploadReuseWait") { slot.awaitReuse(isCurrent) }) return@cpu null
            activeInput = slot
            nextInput = (nextInput + 1) % inputs.size
            // A zoom change only modifies the uploaded rectangle, so RAW storage is reused.
            val inputTexture = slot.texture
            val target = if (useMhc) liveOutput else output
            timing.cpu("raw.demosaic.targets") {
                val inputFormat = if (isPacked) GLES30.GL_R8UI else GLES30.GL_R16UI
                inputTexture.ensure(inputFormat, inputWidth, inputHeight)
                target.ensure(GLES30.GL_RGBA16F, previewWidth, previewHeight)
            }
            timing.cpu("raw.demosaic.upload") {
                uploadRaw(image, inputTexture.id, inputRegion, sourceRowWidth, isPacked)
            }
            val useShading = timing.cpu("raw.demosaic.shading") { uploadShading(metadata) }
            checkGl("upload")
            val packedXOffset = source.left and (groupPixels - 1)
            dispatch(
                if (useMhc) checkNotNull(mhc) else cellProgram, inputTexture.id, groupShift, packedXOffset, metadata, crop, previewWidth,
                previewHeight, useShading, target.id,
            )
            checkGl("demosaic")
            val faceSamplingArea = crop.samplingArea.takeIf { metadata.faceRects.isNotEmpty() }
            Frame(target.id, previewWidth, previewHeight, metadata, crop, faceSamplingArea, warming, useMhc)
        } catch (error: IllegalStateException) {
            PLog.w(TAG, "RAW preview frame unavailable: ${error.message}")
            null
        } catch (error: IllegalArgumentException) {
            PLog.w(TAG, "RAW preview frame layout rejected: ${error.message}")
            null
        }
    }

    private fun resolveMetadata(
        frame: PreviewRawFrame,
        width: Int,
        height: Int,
        format: Int,
    ): RawMetadata {
        val result = frame.result
        val metadata = RawMetadata.create(
            width, height, frame.characteristics, result, colorSpace = ColorSpace.ProPhoto, sourceFormat = format,
            captureExposureCompensationEv = frame.exposureCompensationEv,
            useDynamicWhiteLevel = true,
            includeLensShadingMap = frame.lensShadingCorrectionEnabled,
        )
        val blackLevelOverride = frame.levelOverrides?.black
        val white = frame.levelOverrides?.white?.takeIf { candidate ->
            val maximum = RawWhiteLevelCorrection.packedWhiteLevelMaximum(format) ?: UShort.MAX_VALUE.toInt()
            candidate > 0f && candidate <= maximum &&
                (blackLevelOverride?.isValidBlackLevel(candidate) == true ||
                    metadata.blackLevel.all { it.isValidBlackLevel(candidate) })
        } ?: metadata.whiteLevel
        val validOverride = blackLevelOverride?.takeIf { it.isValidBlackLevel(white) }
        val rejectedOverrideBits = blackLevelOverride?.takeIf { validOverride == null }?.toBits()
        if (rejectedOverrideBits != rejectedBlackLevelOverrideBits) {
            rejectedBlackLevelOverrideBits = rejectedOverrideBits
            if (rejectedOverrideBits != null) {
                PLog.w(TAG, "RAW preview black level override $blackLevelOverride is outside [0, $white)")
            }
        }
        val cfa = frame.cfaPatternOverride ?: metadata.cfaPattern
        val black = when {
            validOverride != null -> FloatArray(4) { validOverride }
            cfa == metadata.cfaPattern -> metadata.blackLevel
            else -> {
                val originalOffsets = CFA_OFFSETS[metadata.cfaPattern]
                val offsets = CFA_OFFSETS[cfa]
                FloatArray(4) { channel -> metadata.blackLevel[originalOffsets.indexOf(offsets[channel])] }
            }
        }
        return metadata.copy(
            cfaPattern = cfa,
            blackLevel = black,
            whiteLevel = white,
            postRawSensitivityBoost = 1f,
            baselineExposure = DngBaselineExposure.fromPostRawSensitivityBoost(
                result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST),
            ),
        )
    }

    private fun Float.isValidBlackLevel(white: Float): Boolean = this >= 0f && this < white

    private fun resolveCrop(
        width: Int,
        height: Int,
        characteristics: CameraCharacteristics,
        result: CaptureResult,
        streamAspectRatio: Float?,
        rawBlackBorderCrop: RawBlackBorderCrop?,
    ): RawPhysicalCrop {
        val key = CropKey(
            width, height, characteristics,
            result.get(CaptureResult.SCALER_CROP_REGION),
            result.get(CaptureResult.CONTROL_ZOOM_RATIO),
            result.get(CaptureResult.DISTORTION_CORRECTION_MODE),
            streamAspectRatio,
            rawBlackBorderCrop,
        )
        if (key == cropKey) lastCrop?.let { return it }
        val physical = RawProcessor.resolveCameraRawPhysicalCrop(width, height, characteristics, result)
        val cropped = rawBlackBorderCrop?.let {
            // Capture interprets the ISZ margins relative to the Camera2 crop.
            RawDefaultCropOverride.resolveRawBlackBorderDefaultCrop(
                width = physical.width,
                height = physical.height,
                rawBlackBorderCrop = it,
                metadataDefaultCrop = physical.outputBounds,
            )
        }?.let { localBounds ->
            localBounds.offset(physical.sourceBounds.left, physical.sourceBounds.top)
            PLog.d(TAG, "RAW preview ISZ crop: cameraBounds=${physical.sourceBounds} iszBounds=$localBounds")
            physical.withSourceBounds(localBounds)
        } ?: physical
        return matchStreamAspect(cropped, streamAspectRatio).also {
            cropKey = key
            lastCrop = it
        }
    }

    private fun matchStreamAspect(crop: RawPhysicalCrop, streamAspectRatio: Float?): RawPhysicalCrop {
        if (streamAspectRatio == null || !streamAspectRatio.isFinite() || streamAspectRatio <= 0f) return crop
        val source = crop.sourceBounds
        val targetWidth = (crop.height * streamAspectRatio).roundToInt().coerceAtMost(crop.width)
        val targetHeight = (crop.width / streamAspectRatio).roundToInt().coerceAtMost(crop.height)
        if (targetWidth == crop.width && targetHeight == crop.height) return crop
        val left = source.left + (crop.width - targetWidth) / 2
        val top = source.top + (crop.height - targetHeight) / 2
        val aligned = RawDefaultCropOverride.alignToBayerPhase(
            crop = Rect(left, top, left + targetWidth, top + targetHeight),
            width = crop.sourceWidth,
            height = crop.sourceHeight,
            phaseOriginX = crop.activeSourceBounds.left,
            phaseOriginY = crop.activeSourceBounds.top,
        ) ?: return crop
        return crop.withSourceBounds(aligned)
    }

    private fun uploadRaw(image: Image, textureId: Int, crop: Rect, sourceRowWidth: Int, isPacked: Boolean) {
        val plane = image.planes.single()
        val pixels = plane.buffer.duplicate().apply { position(0) }
        val rowStride = plane.rowStride
        val bytesPerTexel = if (isPacked) 1 else Short.SIZE_BYTES
        if (!isPacked) {
            check(plane.pixelStride == bytesPerTexel) { "RAW_SENSOR pixel stride ${plane.pixelStride}" }
        }
        val start = crop.top.toLong() * rowStride + crop.left.toLong() * bytesPerTexel
        val end = start + (crop.height() - 1).toLong() * rowStride + crop.width().toLong() * bytesPerTexel
        check(pixels.isDirect && rowStride % bytesPerTexel == 0 &&
            rowStride >= sourceRowWidth.toLong() * bytesPerTexel && start >= 0 && end <= pixels.limit()) {
            "RAW plane rowStride=$rowStride limit=${pixels.limit()} crop=$crop"
        }
        pixels.limit(end.toInt())
        pixels.position(start.toInt())
        val slice = pixels.slice().order(ByteOrder.nativeOrder())
        val region: Buffer = if (isPacked) slice else slice.asShortBuffer()
        val type = if (isPacked) GLES30.GL_UNSIGNED_BYTE else GLES30.GL_UNSIGNED_SHORT
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textureId)
        configureUnpack(alignment = bytesPerTexel, rowLength = rowStride / bytesPerTexel)
        try {
            timing.cpu("raw.demosaic.uploadSubmit") {
                GLES31.glTexSubImage2D(
                    GLES31.GL_TEXTURE_2D, 0, 0, 0, crop.width(), crop.height(),
                    GLES30.GL_RED_INTEGER, type, region,
                )
            }
        } finally {
            configureUnpack()
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
        }
    }

    private fun uploadShading(metadata: RawMetadata): Boolean {
        val map = metadata.lensShadingMap
        val width = metadata.lensShadingMapWidth
        val height = metadata.lensShadingMapHeight
        if (map == null || width <= 0 || height <= 0 || map.size != width * height * 4) {
            // Keep a complete sampler bound even when the shader skips lens shading.
            if (shading.id == 0) shading.ensure(GLES30.GL_RGBA16F, 1, 1)
            return false
        }
        if (lastShadingWidth == width && lastShadingHeight == height && map.contentEquals(lastShadingMap)) return true
        // Reject invalid HAL gains before converting to half: infinity times a dark site produces NaN.
        if (map.any { !it.isFinite() || it !in 0f..65504f }) {
            if (shading.id == 0) shading.ensure(GLES30.GL_RGBA16F, 1, 1)
            return false
        }
        shading.ensure(GLES30.GL_RGBA16F, width, height)
        val staging = packedShadingMap?.takeIf { it.capacity() >= map.size }
            ?: ByteBuffer.allocateDirect(map.size * Short.SIZE_BYTES).order(ByteOrder.nativeOrder())
                .asShortBuffer().also { packedShadingMap = it }
        staging.clear()
        for (gain in map) staging.put(Half.toHalf(gain))
        staging.flip()
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, shading.id)
        configureUnpack()
        GLES31.glTexSubImage2D(
            GLES31.GL_TEXTURE_2D, 0, 0, 0, width, height,
            GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, staging,
        )
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
        checkGl("lens shading upload")
        lastShadingMap = map
        lastShadingWidth = width
        lastShadingHeight = height
        return true
    }

    private fun dispatch(
        program: Program,
        inputTextureId: Int,
        groupShift: Int,
        packedXOffset: Int,
        metadata: RawMetadata,
        crop: RawPhysicalCrop,
        previewWidth: Int,
        previewHeight: Int,
        useShading: Boolean,
        outputId: Int,
    ) {
        val source = crop.sourceBounds
        val active = crop.activeSourceBounds
        GLES31.glUseProgram(program.id)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, inputTextureId)
        GLES31.glUniform1i(program.raw, 0)
        GLES31.glUniform2i(program.rawPacking, groupShift, packedXOffset)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE1)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, shading.id)
        GLES31.glUniform1i(program.shading, 1)
        GLES31.glUniform2i(program.cellSize, crop.width / 2, crop.height / 2)
        GLES31.glUniform2i(program.previewSize, previewWidth, previewHeight)
        GLES31.glUniform4fv(program.blackLevel, 1, metadata.blackLevel, 0)
        GLES31.glUniform1f(program.whiteLevel, metadata.whiteLevel)
        val cameraWhite = metadata.cameraWhite
        GLES31.glUniform4f(program.cameraWhite, cameraWhite[0], cameraWhite[1], cameraWhite[1], cameraWhite[2])
        GLES31.glUniform4iv(program.cfaOffsets, 1, CFA_OFFSETS[metadata.cfaPattern], 0)
        GLES31.glUniform1i(program.shadingEnabled, if (useShading) 1 else 0)
        GLES31.glUniform2f(program.shadingActiveSize, active.width().toFloat(), active.height().toFloat())
        GLES31.glUniform2i(program.shadingOrigin, source.left - active.left, source.top - active.top)
        GLES31.glUniform1i(program.sensorRowPhase, crop.sensorOriginY and 1)
        GLES31.glBindImageTexture(0, outputId, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        // Complete previous shader reads of the reusable output before its next image writes.
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
        timing.compute("raw.demosaic.compute") {
            val pairedWidth = (previewWidth + 1) / 2
            GLES31.glDispatchCompute(
                GlesComputeWorkGroup.imageGroupCount(pairedWidth),
                GlesComputeWorkGroup.imageGroupCount(previewHeight),
                1,
            )
            GLES31.glMemoryBarrier(
                GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or
                    GLES31.GL_FRAMEBUFFER_BARRIER_BIT,
            )
        }
        GLES31.glBindImageTexture(0, 0, 0, false, 0, GLES31.GL_READ_ONLY, GLES30.GL_RGBA16F)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
    }

    private fun getProgram(): Program? {
        if (initializationAttempted) return program
        initializationAttempted = true
        val limit = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, limit, 0)
        val major = limit[0]
        GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, limit, 0)
        if (major < 3 || (major == 3 && limit[0] < 1)) return null
        GLES31.glGetIntegerv(GLES31.GL_MAX_TEXTURE_SIZE, limit, 0)
        maxTextureSize = limit[0]
        GLES31.glGetIntegerv(GLES31.GL_MAX_COMPUTE_IMAGE_UNIFORMS, limit, 0)
        if (limit[0] < 1) return null
        GLES31.glGetIntegerv(GLES31.GL_MAX_IMAGE_UNITS, limit, 0)
        if (limit[0] < 1) return null
        val id = timing.cpu("raw.demosaic.program") {
            RawGlesProgram.compileCompute(SHADER, "RAW preview Bayer develop")
        }
        if (id == 0) return null
        return Program(id).also { program = it }
    }

    private fun getMhcProgram(): Program? {
        if (!mhcAttempted) {
            mhcAttempted = true
            val id = RawGlesProgram.compileCompute(MHC_SHADER, "RAW preview MHC develop")
            if (id != 0) mhcProgram = Program(id)
        }
        return mhcProgram
    }

    private fun configureUnpack(alignment: Int = 4, rowLength: Int = 0) {
        GLES31.glBindBuffer(GLES31.GL_PIXEL_UNPACK_BUFFER, 0)
        GLES31.glPixelStorei(GLES31.GL_UNPACK_ALIGNMENT, alignment)
        GLES31.glPixelStorei(GLES31.GL_UNPACK_ROW_LENGTH, rowLength)
        GLES31.glPixelStorei(GLES31.GL_UNPACK_SKIP_PIXELS, 0)
        GLES31.glPixelStorei(GLES31.GL_UNPACK_SKIP_ROWS, 0)
    }

    private fun checkGl(operation: String) {
        val error = GLES31.glGetError()
        check(error == GLES31.GL_NO_ERROR) { "$operation GL error 0x${error.toString(16)}" }
    }

    fun releaseLiveTarget() = liveOutput.release()

    fun release() {
        program?.let { GLES31.glDeleteProgram(it.id) }
        mhcProgram?.let { GLES31.glDeleteProgram(it.id) }
        inputs.forEach(InputSlot::release)
        shading.release()
        liveOutput.release()
        output.release()
        resetAfterContextLoss()
    }

    fun resetAfterContextLoss() {
        program = null
        mhcProgram = null
        mhcAttempted = false
        initializationAttempted = false
        maxTextureSize = 0
        inputs.forEach(InputSlot::reset)
        activeInput = null
        nextInput = 0
        shading.reset()
        liveOutput.reset()
        output.reset()
        cropKey = null
        lastCrop = null
        lastShadingMap = null
        lastShadingWidth = 0
        lastShadingHeight = 0
        packedShadingMap = null
        rejectedBlackLevelOverrideBits = null
    }

    companion object {
        private const val TAG = "RawPreviewDemosaic"
        // Locations of R, Gr, Gb, B in the four samples of each Bayer cell.
        private val CFA_OFFSETS = Array(4) { pattern ->
            IntArray(4).also { offsets ->
                for (site in offsets.indices) {
                    val channel = RawCfaCorrection.channelIndexForPixel(pattern, site and 1, site shr 1)
                    offsets[channel] = site
                }
            }
        }

        private val BAYER_INPUT = """
            #version 310 es
            layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;
            precision highp float;
            precision highp int;

            uniform highp usampler2D uRaw;
            // X is log2(pixels per group), or zero for unpacked RAW. Y is the crop phase.
            uniform ivec2 uRawPacking;
            uniform highp sampler2D uLensShading;
            uniform ivec2 uCellSize;
            uniform ivec2 uPreviewSize;
            uniform vec4 uBlackLevel;
            uniform float uWhiteLevel;
            uniform vec4 uCameraWhite;
            uniform ivec4 uCfaOffsets;
            uniform bool uShadingEnabled;
            uniform vec2 uShadingActiveSize;
            uniform ivec2 uShadingOrigin;
            uniform int uSensorRowPhase;
            layout(rgba16f, binding = 0) writeonly uniform highp image2D uOutput;

            uvec2 rawPair(ivec2 p) {
                int groupShift = uRawPacking.x;
                if (groupShift == 0) {
                    return uvec2(texelFetch(uRaw, p, 0).r, texelFetch(uRaw, p + ivec2(1, 0), 0).r);
                }

                int groupPixels = 1 << groupShift;
                int lowBitCount = 8 >> groupShift;
                int x = p.x + uRawPacking.y;
                int groupStart = (x >> groupShift) * (groupPixels + 1);
                int siteIndex = x & (groupPixels - 1);
                int highX = groupStart + siteIndex;
                int lowX = groupStart + groupPixels;
                uint firstHigh = texelFetch(uRaw, ivec2(highX, p.y), 0).r;
                uint firstLow = texelFetch(uRaw, ivec2(lowX, p.y), 0).r;
                bool crossesGroup = siteIndex + 1 == groupPixels;
                uint secondHigh = texelFetch(uRaw, ivec2(highX + (crossesGroup ? 2 : 1), p.y), 0).r;
                uint secondLow = crossesGroup
                    ? texelFetch(uRaw, ivec2(lowX + groupPixels + 1, p.y), 0).r
                    : firstLow;
                uint lowMask = (1u << lowBitCount) - 1u;
                ivec2 shifts = ivec2(siteIndex, crossesGroup ? 0 : siteIndex + 1) * lowBitCount;
                return (uvec2(firstHigh, secondHigh) << lowBitCount) |
                       ((uvec2(firstLow, secondLow) >> shifts) & lowMask);
            }

            vec2 site(ivec2 origin, int channel, int offset, uint rawSample) {
                ivec2 p = origin + ivec2(offset & 1, offset >> 1);
                float value = float(rawSample);
                float black = uBlackLevel[channel];
                float rawSignal = clamp((value - black) / (uWhiteLevel - black), 0.0, 1.0);
                // Match Spatial RGB resolve: source CameraWhite bounds the unshaded sensor signal.
                float signal = min(rawSignal, uCameraWhite[channel]);
                if (uShadingEnabled) {
                    // Camera2 map vertices span the first and last active pixel centers.
                    vec2 sensorUv = vec2(p + uShadingOrigin) / max(uShadingActiveSize - 1.0, 1.0);
                    vec2 mapSize = vec2(textureSize(uLensShading, 0));
                    vec2 uv = (sensorUv * (mapSize - 1.0) + 0.5) / mapSize;
                    int mapChannel = channel == 1 || channel == 2 ? 1 + ((p.y + uSensorRowPhase) & 1) : channel;
                    signal *= textureLod(uLensShading, uv, 0.0)[mapChannel];
                }
                return vec2(signal, rawSignal);
            }

            vec4 bayerCell(ivec2 cell) {
                ivec2 p = 2 * cell;
                uvec4 samples = uvec4(rawPair(p), rawPair(p + ivec2(0, 1)));
                vec2 red = site(p, 0, uCfaOffsets.r, samples[uCfaOffsets.r]);
                vec2 greenRed = site(p, 1, uCfaOffsets.g, samples[uCfaOffsets.g]);
                vec2 greenBlue = site(p, 2, uCfaOffsets.b, samples[uCfaOffsets.b]);
                vec2 blue = site(p, 3, uCfaOffsets.a, samples[uCfaOffsets.a]);
                // Carry the coverage usable for exposure projection in alpha. A clipped CFA
                // site makes this cell unreliable even if lens shading or RGB hides the clip.
                float rawPeak = max(max(red.y, greenRed.y), max(greenBlue.y, blue.y));
                return vec4(
                    red.x, 0.5 * (greenRed.x + greenBlue.x), blue.x,
                    1.0 - smoothstep(0.95, 1.0, rawPeak)
                );
            }

        """.trimIndent()

        internal val SHADER = BAYER_INPUT + "\n" + """
            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy) * ivec2(2, 1);
                if (any(greaterThanEqual(p, uPreviewSize))) return;
                if (uPreviewSize == uCellSize) {
                    imageStore(uOutput, ivec2(p.x, uPreviewSize.y - 1 - p.y), bayerCell(p));
                    return;
                }
                vec2 ratio = vec2(uCellSize) / vec2(uPreviewSize);
                vec2 lo = vec2(p) * ratio;
                vec2 hi = min(vec2(p + 1) * ratio, vec2(uCellSize));
                bool hasRight = p.x + 1 < uPreviewSize.x;
                float rightLo = hi.x;
                float rightHi = min(float(p.x + 2) * ratio.x, float(uCellSize.x));
                ivec2 first = ivec2(floor(lo));
                ivec2 end = ivec2(ceil(hi));
                int rightFirst = hasRight ? int(floor(rightLo)) : end.x;
                int rightEnd = hasRight ? int(ceil(rightHi)) : end.x;
                bool overlaps = rightFirst < end.x;
                vec4 leftSum = vec4(0.0);
                vec4 rightSum = vec4(0.0);
                for (int y = first.y; y < end.y; ++y) {
                    float wy = min(hi.y, float(y + 1)) - max(lo.y, float(y));
                    for (int x = first.x; x < min(rightFirst, end.x); ++x) {
                        float wx = min(hi.x, float(x + 1)) - max(lo.x, float(x));
                        leftSum += bayerCell(ivec2(x, y)) * (wx * wy);
                    }
                    // Neighbors share at most one cell in a row. Each sum retains its
                    // original per-row sample order, including the shared boundary.
                    if (overlaps) {
                        float x = float(rightFirst);
                        vec4 value = bayerCell(ivec2(rightFirst, y));
                        float leftWeight = hi.x - max(lo.x, x);
                        float rightWeight = min(rightHi, x + 1.0) - rightLo;
                        leftSum += value * (leftWeight * wy);
                        rightSum += value * (rightWeight * wy);
                    }
                    for (int x = end.x; x < rightEnd; ++x) {
                        float wx = min(rightHi, float(x + 1)) - max(rightLo, float(x));
                        rightSum += bayerCell(ivec2(x, y)) * (wx * wy);
                    }
                }
                ivec2 target = ivec2(p.x, uPreviewSize.y - 1 - p.y);
                imageStore(uOutput, target, leftSum / ((hi.x - lo.x) * (hi.y - lo.y)));
                if (hasRight) {
                    imageStore(uOutput, target + ivec2(1, 0), rightSum / ((rightHi - rightLo) * (hi.y - lo.y)));
                }
            }
        """.trimIndent()

        // Separate compute programs keep shared memory and MHC work out of ordinary preview.
        internal val MHC_SHADER = BAYER_INPUT + "\n" + """
            // 6728 bytes of Bayer data plus 3072 bytes of packed reconstructions and rounding residuals.
            shared vec2 tile[29 * 29];
            shared uint reconstructed[16 * 16 * 3];
            ivec2 tileOrigin;
            bool cached;

            int phase(ivec2 p) {
                return (p.x & 1) + 2 * (p.y & 1);
            }

            vec2 readSite(ivec2 p) {
                // RAW upload starts at the crop origin. Extend each CFA phase separately so
                // border taps stay inside that crop and never substitute red for green.
                ivec2 parity = p & ivec2(1);
                ivec2 cell = clamp(p >> 1, ivec2(0), uCellSize - 1);
                int offset = phase(parity);
                int channel = offset == uCfaOffsets.r ? 0 : offset == uCfaOffsets.g ? 1 :
                              offset == uCfaOffsets.b ? 2 : 3;
                return site(2 * cell, channel, offset);
            }

            vec2 sampleSite(ivec2 p) {
                if (!cached) return readSite(p);
                ivec2 local = p - tileOrigin;
                return tile[local.y * 29 + local.x];
            }

            vec4 reconstruct(ivec2 p) {
                float c = sampleSite(p).x;
                float h = sampleSite(p + ivec2(-1,0)).x + sampleSite(p + ivec2(1,0)).x;
                float v = sampleSite(p + ivec2(0,-1)).x + sampleSite(p + ivec2(0,1)).x;
                float hh = sampleSite(p + ivec2(-2,0)).x + sampleSite(p + ivec2(2,0)).x;
                float vv = sampleSite(p + ivec2(0,-2)).x + sampleSite(p + ivec2(0,2)).x;
                float d = sampleSite(p + ivec2(-1,-1)).x + sampleSite(p + ivec2(1,1)).x +
                          sampleSite(p + ivec2(-1,1)).x + sampleSite(p + ivec2(1,-1)).x;
                vec3 rgb;
                int offset = phase(p);
                if (offset == uCfaOffsets.r || offset == uCfaOffsets.a) {
                    float green = (4.0*c + 2.0*(h+v) - hh-vv) * 0.125;
                    float opposite = (6.0*c + 2.0*d - 1.5*(hh+vv)) * 0.125;
                    rgb = offset == uCfaOffsets.r ? vec3(c,green,opposite) : vec3(opposite,green,c);
                } else {
                    float horizontal = (5.0*c + 4.0*h - hh - d + 0.5*vv) * 0.125;
                    float vertical = (5.0*c + 4.0*v - vv - d + 0.5*hh) * 0.125;
                    bool redRow = (p.y & 1) == (uCfaOffsets.r >> 1);
                    rgb = redRow ? vec3(horizontal,c,vertical) : vec3(vertical,c,horizontal);
                }
                // Use normalized, unshaded sensor signals for the original Bayer-cell exposure coverage.
                ivec2 base = p - (p & ivec2(1));
                float peak = max(max(sampleSite(base).y, sampleSite(base + ivec2(1,0)).y),
                                 max(sampleSite(base + ivec2(0,1)).y, sampleSite(base + ivec2(1)).y));
                return vec4(rgb, 1.0 - smoothstep(0.95, 1.0, peak));
            }

            vec2 sensorPosition(ivec2 outputPixel) {
                // Both paths cover the same crop edges. Integer sensor coordinates denote pixel centers.
                return (vec2(outputPixel) + 0.5) * (vec2(2 * uCellSize) / vec2(uPreviewSize)) - 0.5;
            }

            void storeRgb(ivec2 slot, ivec2 site) {
                vec4 v = reconstruct(site) * vec4(0.25,0.25,0.25,1.0);
                int i = (slot.y * 16 + slot.x) * 3;
                // Explicitly split the float mantissa. A pack/unpack round trip in this
                // expression can be folded by a driver before the shared store rounds it.
                vec4 approx = uintBitsToFloat(floatBitsToUint(v) & uvec4(0xffffe000u));
                uvec2 bits = uvec2(packHalf2x16(approx.rg), packHalf2x16(approx.ba));
                reconstructed[i] = bits.x;
                reconstructed[i + 1] = bits.y;
                // Preserve the low bits across interpolation and the final RGBA16F store.
                reconstructed[i + 2] = packSnorm4x8((v - approx) * (1024.0 / max(abs(approx), vec4(0.25))));
            }

            vec4 loadRgb(ivec2 p) {
                int i = (p.y * 16 + p.x) * 3;
                uvec2 bits = uvec2(reconstructed[i], reconstructed[i + 1]);
                vec4 approx = vec4(unpackHalf2x16(bits.x), unpackHalf2x16(bits.y));
                vec4 low = unpackSnorm4x8(reconstructed[i + 2]) * (max(abs(approx), vec4(0.25)) / 1024.0);
                return (approx + low) * vec4(4.0,4.0,4.0,1.0);
            }

            void main() {
                ivec2 group = ivec2(gl_WorkGroupID.xy) * 8;
                ivec2 first = ivec2(floor(sensorPosition(group)));
                tileOrigin = first - 2;
                ivec2 last = min(group + 7, uPreviewSize - 1);
                ivec2 end = ivec2(floor(sensorPosition(last)));
                ivec2 extent = end + 4 - tileOrigin;
                cached = all(lessThanEqual(extent, ivec2(29)));
                int lane = int(gl_LocalInvocationIndex);
                if (cached) {
                    for (int i = lane; i < extent.x * extent.y; i += 64) {
                        ivec2 local = ivec2(i % extent.x, i / extent.x);
                        tile[local.y * 29 + local.x] = readSite(tileOrigin + local);
                    }
                }
                barrier();

                // Below 2:1, adjacent source pairs overlap or touch. Above it they can have gaps:
                // compact the required pairs instead of reconstructing unused pixels in those gaps.
                bvec2 sparse = greaterThanEqual(uCellSize, uPreviewSize);
                // Integer odd ratios map to exact Bayer centers, so their second tap has zero weight.
                ivec2 sensorSize = 2 * uCellSize;
                ivec2 ratio = sensorSize / uPreviewSize;
                ivec2 taps = ivec2(2);
                if (ratio.x * uPreviewSize.x == sensorSize.x && (ratio.x & 1) != 0) taps.x = 1;
                if (ratio.y * uPreviewSize.y == sensorSize.y && (ratio.y & 1) != 0) taps.y = 1;
                ivec2 count = mix(end - first + taps, taps * (last - group + 1), sparse);
                if (cached) {
                    // A fixed 16-column lane grid avoids integer division by a variable tile width.
                    int x = lane & 15;
                    for (int y = lane >> 4; y < count.y; y += 4) {
                        if (x < count.x) {
                            ivec2 slot = ivec2(x,y);
                            ivec2 pairIndex = mix(slot, slot >> 1, equal(taps, ivec2(2)));
                            ivec2 pair = ivec2(floor(sensorPosition(group + pairIndex))) + (slot & (taps - 1));
                            storeRgb(slot, mix(first + slot, pair, sparse));
                        }
                    }
                }
                // Edge lanes must participate even when their own output coordinate is out of bounds.
                barrier();
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                if (any(greaterThanEqual(p, uPreviewSize))) return;
                vec2 pos = sensorPosition(p);
                ivec2 q = ivec2(floor(pos));
                vec2 f = fract(pos);
                vec4 value;
                if (cached) {
                    ivec2 k = mix(q - first, taps * ivec2(gl_LocalInvocationID.xy), sparse);
                    ivec2 step = taps - 1;
                    value = mix(mix(loadRgb(k), loadRgb(k + ivec2(step.x,0)), f.x),
                                mix(loadRgb(k + ivec2(0,step.y)), loadRgb(k + step), f.x), f.y);
                } else {
                    value = mix(mix(reconstruct(q), reconstruct(q + ivec2(1,0)), f.x),
                                mix(reconstruct(q + ivec2(0,1)), reconstruct(q + ivec2(1)), f.x), f.y);
                }
                imageStore(uOutput, ivec2(p.x, uPreviewSize.y - 1 - p.y), clamp(value, 0.0, 65504.0));
            }
        """.trimIndent()
    }
}
