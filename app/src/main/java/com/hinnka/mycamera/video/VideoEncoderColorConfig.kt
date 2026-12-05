package com.hinnka.mycamera.video

import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.hinnka.mycamera.raw.ColorSpace

enum class VideoEncodedColorPipeline {
    SDR_DISPLAY,
    CUSTOM_LOG,
    HDR_HLG10
}

data class VideoEncoderColorRequest(
    val logProfile: VideoLogProfile = VideoLogProfile.OFF,
    val hasActiveLut: Boolean = false
)

data class VideoEncoderColorConfig(
    val pipeline: VideoEncodedColorPipeline,
    val colorStandard: Int?,
    val colorTransfer: Int?,
    val colorRange: Int = MediaFormat.COLOR_RANGE_LIMITED,
    val codecProfile: Int? = null,
    val prefer10BitInputSurface: Boolean = false,
    val debugName: String
) {
    fun applyTo(format: MediaFormat) {
        colorStandard?.let { format.setInteger(MediaFormat.KEY_COLOR_STANDARD, it) }
        colorTransfer?.let { format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, it) }
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, colorRange)
        codecProfile?.let { format.setInteger(MediaFormat.KEY_PROFILE, it) }
    }

    companion object {
        fun sdrDisplay(debugName: String = "sdr-display"): VideoEncoderColorConfig {
            return VideoEncoderColorConfig(
                pipeline = VideoEncodedColorPipeline.SDR_DISPLAY,
                colorStandard = MediaFormat.COLOR_STANDARD_BT709,
                colorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
                colorRange = MediaFormat.COLOR_RANGE_LIMITED,
                codecProfile = null,
                prefer10BitInputSurface = false,
                debugName = debugName
            )
        }
    }
}

fun resolveVideoEncoderColorConfig(
    codecInfo: MediaCodecInfo,
    codecMime: String,
    request: VideoEncoderColorRequest
): VideoEncoderColorConfig {
    val codecProfile = runCatching { codecInfo.getCapabilitiesForType(codecMime) }.getOrNull()
        ?.let { VideoEncoderSelector.tenBitProfile(it, codecMime) }
    if (request.logProfile.isHdrHlg) {
        if (codecMime != MediaFormat.MIMETYPE_VIDEO_HEVC || codecProfile == null || request.hasActiveLut) {
            return VideoEncoderColorConfig.sdrDisplay()
        }
        return VideoEncoderColorConfig(
            pipeline = VideoEncodedColorPipeline.HDR_HLG10,
            colorStandard = MediaFormat.COLOR_STANDARD_BT2020,
            colorTransfer = MediaFormat.COLOR_TRANSFER_HLG,
            codecProfile = codecProfile,
            prefer10BitInputSurface = true,
            debugName = "hdr-hlg10",
        )
    }
    val customLogRequested = request.logProfile.isCustomLog && !request.hasActiveLut
    if (!customLogRequested) {
        val debugName = if (request.logProfile.isEnabled && request.hasActiveLut) {
            "baked-display-from-log"
        } else {
            "sdr-display"
        }
        return VideoEncoderColorConfig.sdrDisplay(debugName = debugName)
    }

    val colorStandard = resolveContainerColorStandard(request.logProfile.colorSpace)
    return VideoEncoderColorConfig(
        pipeline = VideoEncodedColorPipeline.CUSTOM_LOG,
        colorStandard = colorStandard,
        // Android/ISO container metadata没有 Apple Log / V-Log / LogC4 等传递函数枚举。
        // 为了让播放器不对 Log 视频进行 HDR 色调映射而丢失灰片效果，
        // 必须将其显式标记为 SDR 传递函数（避免 10-bit 编码时被默认当成 HLG/PQ）
        colorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
        colorRange = MediaFormat.COLOR_RANGE_LIMITED,
        codecProfile = codecProfile,
        prefer10BitInputSurface = codecProfile != null,
        debugName = "custom-log-${request.logProfile.name.lowercase()}"
    )
}

private fun resolveContainerColorStandard(colorSpace: ColorSpace): Int {
    return when (colorSpace) {
        ColorSpace.SRGB -> MediaFormat.COLOR_STANDARD_BT709
        else -> MediaFormat.COLOR_STANDARD_BT2020
    }
}
