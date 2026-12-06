package com.hinnka.mycamera.lut

import android.util.Size

/** Fits the complete source into the preview budget without upscaling or changing orientation. */
internal fun cameraPreviewTextureSize(
    width: Int, height: Int,
    maxLongEdge: Int = 1920, maxShortEdge: Int = 1080,
): Size {
    require(width > 0 && height > 0)
    val longEdge = maxOf(width, height)
    val shortEdge = minOf(width, height)
    if (longEdge <= maxLongEdge && shortEdge <= maxShortEdge) return Size(width, height)
    val outputLong: Int
    val outputShort: Int
    if (longEdge.toLong() * maxShortEdge > shortEdge.toLong() * maxLongEdge) {
        outputLong = maxLongEdge
        outputShort = (shortEdge.toLong() * maxLongEdge / longEdge).toInt().coerceAtLeast(1)
    } else {
        outputShort = maxShortEdge
        outputLong = (longEdge.toLong() * maxShortEdge / shortEdge).toInt().coerceAtLeast(1)
    }
    return if (width >= height) Size(outputLong, outputShort) else Size(outputShort, outputLong)
}

/** Photo YUV keeps its capture-session budget even when Live Photo is stopped. */
internal fun photoPreviewTextureSize(width: Int, height: Int, stabilized: Boolean): Size =
    if (stabilized) cameraPreviewTextureSize(width, height, 1920, 1440)
    else cameraPreviewTextureSize(width, height, 2048, 1536)
