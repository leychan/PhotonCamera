package com.hinnka.mycamera.video

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import java.util.concurrent.ConcurrentHashMap

internal object VideoEncoderSelector {
    private val encoders by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
    }
    private val surfaceEncoderCache = ConcurrentHashMap<String, List<Pair<MediaCodecInfo, CodecCapabilities>>>()

    fun selectEncoder(
        mimeType: String,
        width: Int,
        height: Int,
        fps: Int,
        prefer10Bit: Boolean,
        requireHardwareRate: Boolean = false,
    ): MediaCodecInfo? =
        surfaceEncoders(mimeType).asSequence().filter { (info, caps) ->
            !requireHardwareRate || supportsHardwareRate(info, caps, width, height, fps)
        }.maxByOrNull { (info, caps) ->
            val video = caps.videoCapabilities
            val sizeScore = when {
                video?.areSizeAndRateSupported(width, height, fps.toDouble()) == true -> 200
                video?.isSizeSupported(width, height) == true -> 100
                else -> 0
            }
            (if (info.isHardwareAccelerated && !info.isSoftwareOnly) 1000 else if (info.isSoftwareOnly) -1000 else 0) +
                (if (prefer10Bit && tenBitProfile(caps, mimeType) != null) 500 else 0) +
                sizeScore + if (info.isAlias) 0 else 50
        }?.first

    fun supports10BitHardwareEncoder(mimeType: String): Boolean =
        surfaceEncoders(mimeType).any { (info, caps) ->
            info.isHardwareAccelerated && !info.isSoftwareOnly && tenBitProfile(caps, mimeType) != null
        }

    fun supportsHardwareCaptureRate(mimeType: String, width: Int, height: Int, fps: Int): Boolean =
        surfaceEncoders(mimeType).any { (info, caps) -> supportsHardwareRate(info, caps, width, height, fps) }

    fun supportsHardwareRate(info: MediaCodecInfo, caps: CodecCapabilities, width: Int, height: Int, fps: Int): Boolean =
        info.isHardwareAccelerated && !info.isSoftwareOnly &&
            caps.videoCapabilities?.areSizeAndRateSupported(width, height, fps.toDouble()) == true

    fun tenBitProfile(caps: CodecCapabilities, mimeType: String): Int? {
        val profile = when (mimeType) {
            MediaFormat.MIMETYPE_VIDEO_HEVC -> CodecProfileLevel.HEVCProfileMain10
            MediaFormat.MIMETYPE_VIDEO_AVC -> CodecProfileLevel.AVCProfileHigh10
            else -> return null
        }
        return profile.takeIf { caps.profileLevels.any { it.profile == profile } }
    }

    private fun surfaceEncoders(mimeType: String): List<Pair<MediaCodecInfo, CodecCapabilities>> =
        surfaceEncoderCache.computeIfAbsent(mimeType) {
            encoders.mapNotNull { info ->
                val caps = runCatching { info.getCapabilitiesForType(mimeType) }.getOrNull()
                if (caps != null && CodecCapabilities.COLOR_FormatSurface in caps.colorFormats) info to caps
                else null
            }
        }
}
