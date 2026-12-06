package com.hinnka.mycamera.livephoto

/** GL-thread clock in the camera timestamp domain. Only a submitted frame advances the deadline. */
internal class LivePhotoFrameCadence {
    private val periodNs = 1_000_000_000L / LivePhotoRecorder.ENCODE_FPS
    private var generation = -1L
    private var nextNs = 0L
    private var lastNs = 0L

    fun reset() {
        generation = -1L
        nextNs = 0L
        lastNs = 0L
    }

    fun isDue(timestampNs: Long, session: Long): Boolean {
        if (session < 0L || timestampNs <= 0L) return false
        if (session != generation) {
            reset()
            generation = session
        }
        // Allow normal sensor jitter without discarding every second frame of a 30 Hz stream.
        return timestampNs > lastNs && timestampNs + periodNs / 4 >= nextNs
    }

    fun submitted(timestampNs: Long) {
        nextNs = if (nextNs == 0L || timestampNs >= nextNs + periodNs) timestampNs + periodNs else nextNs + periodNs
        lastNs = timestampNs
    }
}
