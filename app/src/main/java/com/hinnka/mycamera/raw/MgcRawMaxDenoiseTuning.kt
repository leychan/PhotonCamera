package com.hinnka.mycamera.raw

/** Per-level adjustments to the interpolated FinishRaw binarypb tuning for observed RAWmax SNR. */
internal object MgcRawMaxDenoiseTuning {
    data class Scales(
        val lumaStrength: FloatArray,
        val chromaStrength: FloatArray,
        val lumaRevert: FloatArray,
    )

    private data class Point(val snr: Float, val scales: Scales)

    // Fine to coarse. Both merge modes use these factors with their own luma assets.
    // The SNR 5 point retains the knee of the shared chroma asset.
    // 优化高频层（L0/L1）的亮度降噪强度与细节找回率（lumaRevert），重点保留毛发、织物等微纹理，
    // 同时维持中低频层与色度降噪对暗光大块噪点和彩斑的抑制能力，避免涂抹感。
    private val points = listOf(
        Point(3.5f, Scales(
            lumaStrength = floatArrayOf(0.85f, 0.95f, 1.50f, 1.75f, 1.65f),
            chromaStrength = floatArrayOf(2.20f, 2.15f, 2.10f, 1.85f, 1.70f),
            lumaRevert = floatArrayOf(0.55f, 0.68f, 0.86f, 0.98f, 1.0f),
        )),
        Point(5f, Scales(
            lumaStrength = floatArrayOf(0.80f, 0.90f, 1.45f, 1.70f, 1.65f),
            chromaStrength = floatArrayOf(2.15f, 2.10f, 2.05f, 2.60f, 2.05f),
            lumaRevert = floatArrayOf(0.60f, 0.72f, 0.88f, 0.98f, 1.0f),
        )),
        Point(6f, Scales(
            lumaStrength = floatArrayOf(0.76f, 0.88f, 1.42f, 1.68f, 1.65f),
            chromaStrength = floatArrayOf(2.10f, 2.05f, 2.05f, 2.50f, 2.05f),
            lumaRevert = floatArrayOf(0.65f, 0.76f, 0.88f, 0.98f, 1.0f),
        )),
        Point(9f, Scales(
            lumaStrength = floatArrayOf(0.78f, 0.90f, 1.40f, 1.65f, 1.70f),
            chromaStrength = floatArrayOf(1.98f, 1.98f, 2.15f, 2.35f, 2.15f),
            lumaRevert = floatArrayOf(0.72f, 0.82f, 0.90f, 0.98f, 1.0f),
        )),
        Point(12f, Scales(
            lumaStrength = floatArrayOf(0.74f, 0.86f, 1.32f, 1.55f, 1.70f),
            chromaStrength = floatArrayOf(1.90f, 1.92f, 2.10f, 2.25f, 2.15f),
            lumaRevert = floatArrayOf(0.80f, 0.88f, 0.95f, 1.02f, 1.0f),
        )),
        Point(18f, Scales(
            lumaStrength = floatArrayOf(0.68f, 0.80f, 1.15f, 1.35f, 1.75f),
            chromaStrength = floatArrayOf(1.75f, 1.95f, 2.00f, 2.25f, 2.20f),
            lumaRevert = floatArrayOf(0.88f, 0.94f, 0.96f, 1.02f, 1.0f),
        )),
        Point(36f, Scales(
            lumaStrength = floatArrayOf(0.55f, 0.72f, 1.10f, 1.15f, 1.35f),
            chromaStrength = floatArrayOf(1.30f, 1.50f, 1.45f, 1.85f, 1.90f),
            lumaRevert = floatArrayOf(0.95f, 1.00f, 1.00f, 1.05f, 1.0f),
        )),
    )

    fun atSnr(snr: Float): Scales {
        val clamped = snr.coerceIn(points.first().snr, points.last().snr)
        val upper = points.indexOfFirst { it.snr >= clamped }.coerceAtLeast(1)
        val low = points[upper - 1]
        val high = points[upper]
        val rate = (clamped - low.snr) / (high.snr - low.snr)
        fun mix(a: FloatArray, b: FloatArray) = FloatArray(a.size) { a[it] + (b[it] - a[it]) * rate }
        return Scales(
            mix(low.scales.lumaStrength, high.scales.lumaStrength),
            mix(low.scales.chromaStrength, high.scales.chromaStrength),
            mix(low.scales.lumaRevert, high.scales.lumaRevert),
        )
    }
}
