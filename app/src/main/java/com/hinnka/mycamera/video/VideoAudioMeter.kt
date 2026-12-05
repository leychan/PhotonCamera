package com.hinnka.mycamera.video

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

data class VideoAudioMeterState(
    val leftRmsDbfs: Float = MIN_DBFS,
    val rightRmsDbfs: Float = MIN_DBFS,
    val leftPeakDbfs: Float = MIN_DBFS,
    val rightPeakDbfs: Float = MIN_DBFS,
    val isStereo: Boolean = false,
    val isClipping: Boolean = false,
    val isActive: Boolean = false,
) {
    companion object {
        const val MIN_DBFS = -60f
        val SILENT = VideoAudioMeterState()
    }
}

/** Owned by the audio thread. PCM reads allocate only when publishing a 50 ms window. */
internal class VideoAudioMeter(private val stereo: Boolean) {
    private var sumL = 0.0
    private var sumR = 0.0
    private var peakL = 0
    private var peakR = 0
    private var frames = 0
    private var lastEmissionMs = 0L
    private var clipUntilMs = 0L
    private var displayedPeakL = VideoAudioMeterState.MIN_DBFS
    private var displayedPeakR = VideoAudioMeterState.MIN_DBFS

    fun sample(pcm: ByteArray, size: Int, nowMs: Long): VideoAudioMeterState? {
        var offset = 0
        while (offset < size) {
            val left = sample16(pcm, offset)
            sumL += left.toDouble() * left
            peakL = maxOf(peakL, abs(left))
            offset += 2
            if (stereo) {
                val right = sample16(pcm, offset)
                sumR += right.toDouble() * right
                peakR = maxOf(peakR, abs(right))
                offset += 2
            }
            frames++
        }
        if (frames <= 0) return null
        if (lastEmissionMs == 0L) lastEmissionMs = nowMs
        val intervalMs = nowMs - lastEmissionMs
        if (intervalMs < 50L) return null
        if (maxOf(peakL, peakR) >= 32760) clipUntilMs = nowMs + 1000L
        // Peaks attack immediately and decay in dB over time, independent of the audio read size.
        val decayDb = intervalMs * 0.03f
        displayedPeakL = maxOf(dbfs(peakL.toDouble()), displayedPeakL - decayDb)
        displayedPeakR = maxOf(dbfs(peakR.toDouble()), displayedPeakR - decayDb)
        val state = VideoAudioMeterState(
            leftRmsDbfs = dbfs(sqrt(sumL / frames)),
            rightRmsDbfs = dbfs(sqrt(sumR / frames)),
            leftPeakDbfs = displayedPeakL,
            rightPeakDbfs = displayedPeakR,
            isStereo = stereo,
            isClipping = nowMs < clipUntilMs,
            isActive = true,
        )
        clearWindow(nowMs)
        return state
    }

    fun reset() {
        clearWindow(0L)
        clipUntilMs = 0L
        displayedPeakL = VideoAudioMeterState.MIN_DBFS
        displayedPeakR = VideoAudioMeterState.MIN_DBFS
    }

    private fun clearWindow(nowMs: Long) {
        sumL = 0.0
        sumR = 0.0
        peakL = 0
        peakR = 0
        frames = 0
        lastEmissionMs = nowMs
    }

    private fun sample16(pcm: ByteArray, offset: Int): Int =
        ((pcm[offset].toInt() and 0xff) or (pcm[offset + 1].toInt() shl 8)).toShort().toInt()

    private fun dbfs(amplitude: Double): Float =
        (20.0 * log10(amplitude / 32768.0)).toFloat().coerceIn(VideoAudioMeterState.MIN_DBFS, 0f)
}
