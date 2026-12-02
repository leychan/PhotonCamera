package com.hinnka.mycamera.camera

import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal object HdrBracketConfig {
    const val YUV_LONG_EV = 2.2f
    const val YUV_SHORT_EV = -1.5f
    const val YUV_LONG_MAX_SHUTTER_NS = 10_000_000L

    fun planManualExposure(
        baseIso: Int,
        baseShutterNs: Long,
        evOffset: Float,
        isoLower: Int,
        isoUpper: Int,
        shutterLowerNs: Long,
        shutterUpperNs: Long,
    ): Pair<Int, Long> {
        val multiplier = 2.0.pow(evOffset.toDouble())
        val targetProduct = baseIso.toDouble() * baseShutterNs.toDouble() * multiplier
        // +EV 长帧的快门上限不低于基准帧快门，避免暗光下强行砍短快门导致 ISO 暴涨引入严重涂抹与噪点。
        val effectiveShutterUpperNs = if (evOffset > 0f) {
            minOf(shutterUpperNs, maxOf(YUV_LONG_MAX_SHUTTER_NS, baseShutterNs))
                .coerceAtLeast(shutterLowerNs)
        } else {
            shutterUpperNs
        }
        val shutterFirst = (baseShutterNs.toDouble() * multiplier)
            .roundToLong()
            .coerceIn(shutterLowerNs, effectiveShutterUpperNs)
        val isoForShutter = (targetProduct / shutterFirst.toDouble())
            .roundToInt()
            .coerceIn(isoLower, isoUpper)
        val shutterForIso = (targetProduct / isoForShutter.toDouble())
            .roundToLong()
            .coerceIn(shutterLowerNs, effectiveShutterUpperNs)

        return Pair(isoForShutter, shutterForIso)
    }
}
