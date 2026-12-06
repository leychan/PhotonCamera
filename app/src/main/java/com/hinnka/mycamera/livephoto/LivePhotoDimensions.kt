package com.hinnka.mycamera.livephoto

import kotlin.math.ceil

internal data class LivePhotoSizePlan(
    val slotWidth: Int, val slotHeight: Int,
    val encodeWidth: Int, val encodeHeight: Int,
)

internal object LivePhotoDimensions {
    const val MAX_LIVE_PHOTO_ENCODE_LONG_EDGE = 1920
    const val MAX_LIVE_PHOTO_SUPERSAMPLE_LONG_EDGE = 2048

    // The viewport supplies only the aspect ratio. All pixel budgets derive from the source crop.
    fun resolveSizePlan(
        sourceWidth: Int, sourceHeight: Int, targetAspectRatio: Float, gyroStabilizationActive: Boolean,
        widthAlignment: Int = 2, heightAlignment: Int = 2,
        maxEncodeLongEdge: Int = MAX_LIVE_PHOTO_ENCODE_LONG_EDGE,
    ): LivePhotoSizePlan {
        val ratio = targetAspectRatio.toDouble()
        val width = minOf(sourceWidth.toDouble(), sourceHeight * ratio)
        val height = minOf(sourceHeight.toDouble(), sourceWidth / ratio)
        val longEdge = maxOf(width, height).coerceAtLeast(1.0)
        fun aligned(value: Double, alignment: Int) = ((value + 0.0002).toInt() / alignment).coerceAtLeast(1) * alignment
        val encodeLimit = if (width == height) minOf(1536, maxEncodeLongEdge) else maxEncodeLongEdge
        val encodeScale = minOf(1.0, encodeLimit / longEdge)
        // Align the short side of a reduced encode to an AVC transform block (XPAN: 1920 x 704).
        // A source already within budget keeps its native pixels, subject only to codec alignment.
        val shortAlignment = if (longEdge >= encodeLimit && minOf(width, height) * encodeScale >= 8) 8 else 2
        val w = aligned(width * encodeScale, if (width < height) maxOf(widthAlignment, shortAlignment) else widthAlignment)
        val h = aligned(height * encodeScale, if (height < width) maxOf(heightAlignment, shortAlignment) else heightAlignment)
        if (!gyroStabilizationActive) return LivePhotoSizePlan(w, h, w, h)
        // Round the crop budget up to a macroblock before capping it at the real source extent.
        val cropScale = 1.0 - LivePhotoGyroStabilizer.DEFAULT_CROP_FRACTION
        val desiredEdge = ceil(maxOf(w, h) / cropScale / 16) * 16
        val slotEdge = minOf(longEdge, desiredEdge, MAX_LIVE_PHOTO_SUPERSAMPLE_LONG_EDGE.toDouble())
        return LivePhotoSizePlan(aligned(width * (slotEdge / longEdge), 2), aligned(height * (slotEdge / longEdge), 2), w, h)
    }
}
