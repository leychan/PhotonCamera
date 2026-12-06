package com.hinnka.mycamera.livephoto

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.hinnka.mycamera.utils.PLog
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Optical configuration for the active camera used to project 3D gyroscope rotations into
 * portrait NDC homographies for Live Photo EIS.
 */
data class LivePhotoOpticalConfig(
    val cameraKey: String = "",
    val focalLengthMm: Float = 0f,
    val sensorWidthMm: Float = 0f,
    val sensorHeightMm: Float = 0f,
    val focalLength35mmEq: Float = 24f,
    val zoomRatio: Float = 1f,
    val frontFacing: Boolean = false,
    val oisEnabled: Boolean = true,
    val upstreamStabilized: Boolean = false,
)

/**
 * Dedicated 3-axis gyroscope EIS for Live Photo encoding.
 *
 * Runs solely on the Live Photo encoding side with a short lookahead window so viewfinder latency
 * remains zero and hardware OIS stays enabled for still captures.
 *
 * When hardware OIS is active, applies a zero-phase frequency split on pitch/yaw so EIS stabilizes
 * handheld sway and shutter-press dip without over-compensating high-frequency OIS motion, while
 * stabilizing roll (Z) across the full band. When OIS is unavailable (e.g. ultrawide or front
 * camera), applies full-band 3-axis stabilization.
 */
internal class LivePhotoGyroStabilizer(
    private val context: Context,
    private val cropFraction: Float = DEFAULT_CROP_FRACTION,
) {
    companion object {
        private const val TAG = "LivePhotoGyroStabilizer"
        const val LOOKAHEAD_FRAMES = 4
        const val DEFAULT_CROP_FRACTION = 0.06f // 3% per side (zoom ≈ 1.064x)

        private const val MAX_POSE_HISTORY = 1200
        private const val MAX_SAMPLE_DT_S = 0.05
        private const val MAX_LOOKAHEAD_US = 140_000L
        private const val MAX_STALE_GAP_US = 60_000L
        private const val STILL_PAST_WINDOW_US = 220_000f
        private const val STILL_SIGMA_US = 120_000f
        private const val PAN_SIGMA_US = 55_000f
        private const val OIS_SPLIT_WINDOW_US = 65_000L
        private const val OIS_SPLIT_SIGMA_US = 32_000f
        private const val OIS_PITCH_YAW_GAIN = 0.78f
        private const val PAN_OMEGA_LOW_RAD_S = 0.20f
        private const val PAN_OMEGA_HIGH_RAD_S = 0.75f
        private const val SMOOTH_SAMPLE_STEPS = 16
        private const val OIS_SAMPLE_STEPS = 8
        private const val MAX_CORNER_NDC = 0.998f
        private const val FEASIBILITY_ITERATIONS = 8

        val IDENTITY_HOMOGRAPHY = floatArrayOf(
            1f, 0f, 0f,
            0f, 1f, 0f,
            0f, 0f, 1f,
        )
    }

    private val sensorManager: SensorManager? by lazy {
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }
    private val gyroSensor: Sensor? by lazy {
        sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    }

    private val lock = Any()
    private val timestampsUs = LongArray(MAX_POSE_HISTORY)
    private val qw = DoubleArray(MAX_POSE_HISTORY)
    private val qx = DoubleArray(MAX_POSE_HISTORY)
    private val qy = DoubleArray(MAX_POSE_HISTORY)
    private val qz = DoubleArray(MAX_POSE_HISTORY)
    private var ringHead = 0
    private var ringSize = 0
    private var lastSensorTsNs = 0L

    private var curW = 1.0
    private var curX = 0.0
    private var curY = 0.0
    private var curZ = 0.0

    @Volatile
    private var opticalConfig = LivePhotoOpticalConfig()

    @Volatile
    private var started = false

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    private val zoomFactor: Float = 1f / (1f - cropFraction.coerceIn(0f, 0.20f))

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.values.size < 3) return
            val tsNs = event.timestamp
            val tsUs = tsNs / 1_000L
            val wx = event.values[0].toDouble()
            val wy = event.values[1].toDouble()
            val wz = event.values[2].toDouble()
            if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) return

            synchronized(lock) {
                if (!started) return
                val prevTsNs = lastSensorTsNs
                if (prevTsNs > 0L) {
                    if (tsNs <= prevTsNs) return
                    val dt = (tsNs - prevTsNs) * 1e-9
                    if (dt > MAX_SAMPLE_DT_S) {
                        // Large gap: keep continuity without huge integration jump.
                        lastSensorTsNs = tsNs
                        pushPoseLocked(tsUs, curW, curX, curY, curZ)
                        return
                    }
                    integrateGyroLocked(wx * dt, wy * dt, wz * dt)
                }
                lastSensorTsNs = tsNs
                pushPoseLocked(tsUs, curW, curX, curY, curZ)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    // Only volatile configuration and registration state are read by the preview GL thread.
    fun isStabilizationExpected(): Boolean = shouldStabilize()

    fun shouldStabilize(): Boolean {
        val cfg = opticalConfig
        return started && !cfg.upstreamStabilized && cropFraction > 0f
    }

    fun updateOpticalConfig(config: LivePhotoOpticalConfig) {
        val previous = opticalConfig
        opticalConfig = config
        if (previous.cameraKey != config.cameraKey || previous.frontFacing != config.frontFacing) {
            resetPoseHistory()
            PLog.i(
                TAG,
                "Live Photo EIS optical config updated: camera=${config.cameraKey}, " +
                    "fl=${config.focalLengthMm}mm, sensor=${config.sensorWidthMm}x${config.sensorHeightMm}mm, " +
                    "fl35=${config.focalLength35mmEq}mm, zoom=${config.zoomRatio}, " +
                    "front=${config.frontFacing}, ois=${config.oisEnabled}, " +
                    "upstreamEis=${config.upstreamStabilized}",
            )
        }
    }

    fun start() {
        val sensor = gyroSensor ?: return
        val mgr = sensorManager ?: return
        synchronized(lock) {
            if (started) return
            resetPoseHistoryLocked()
            val thread = HandlerThread("LivePhotoGyro").apply { start() }
            val handler = Handler(thread.looper)
            sensorThread = thread
            sensorHandler = handler
            val registered = runCatching {
                mgr.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_FASTEST, handler) ||
                    mgr.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_GAME, handler)
            }.getOrDefault(false)
            if (registered) {
                started = true
                PLog.i(TAG, "Live Photo gyro EIS started (crop=${(cropFraction * 100f).toInt()}%, lookahead=$LOOKAHEAD_FRAMES)")
            } else {
                thread.quitSafely()
                sensorThread = null
                sensorHandler = null
                PLog.w(TAG, "Unable to register gyroscope for Live Photo EIS")
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!started && sensorThread == null) return
            started = false
            runCatching { sensorManager?.unregisterListener(sensorListener) }
            sensorThread?.quitSafely()
            sensorThread = null
            sensorHandler = null
            resetPoseHistoryLocked()
        }
    }

    fun resetPoseHistory() {
        synchronized(lock) {
            resetPoseHistoryLocked()
        }
    }

    /**
     * Computes a column-major 3x3 OpenGL homography matrix mapping stabilized output NDC
     * `[-1, 1] x [-1, 1]` to shaken input NDC `[-1, 1] x [-1, 1]`.
     */
    fun computeHomography(
        frameTimestampUs: Long,
        width: Int,
        height: Int,
        clockOffsetUs: Long,
    ): FloatArray {
        val cfg = opticalConfig
        if (!shouldStabilize() || width <= 0 || height <= 0) {
            return IDENTITY_HOMOGRAPHY
        }

        val queryTsUs = frameTimestampUs - clockOffsetUs
        val (fxNdc, fyNdc) = resolveNormalizedFocalLengths(cfg, width, height)
        val zSign = if (cfg.frontFacing) 1.0 else -1.0

        val compVec = synchronized(lock) {
            computeCompensationVectorLocked(queryTsUs, cfg.oisEnabled)
        } ?: return buildNeutralZoomHomography()

        val outMatrix = FloatArray(9)
        fillHomography(
            rx = compVec[0],
            ry = compVec[1],
            rz = compVec[2],
            fxNdc = fxNdc,
            fyNdc = fyNdc,
            zoom = zoomFactor.toDouble(),
            zSign = zSign,
            out = outMatrix,
        )
        if (isFeasible(outMatrix)) {
            return outMatrix
        }

        // Binary search largest feasible scale in [0, 1] so all 4 corners stay inside [-0.998, 0.998].
        var low = 0.0
        var high = 1.0
        val candidate = FloatArray(9)
        for (i in 0 until FEASIBILITY_ITERATIONS) {
            val mid = 0.5 * (low + high)
            fillHomography(
                rx = compVec[0] * mid,
                ry = compVec[1] * mid,
                rz = compVec[2] * mid,
                fxNdc = fxNdc,
                fyNdc = fyNdc,
                zoom = zoomFactor.toDouble(),
                zSign = zSign,
                out = candidate,
            )
            if (isFeasible(candidate)) {
                low = mid
                candidate.copyInto(outMatrix)
            } else {
                high = mid
            }
        }
        if (low <= 0.0) {
            return buildNeutralZoomHomography()
        }
        return outMatrix
    }

    private fun buildNeutralZoomHomography(): FloatArray {
        val invZoom = 1f / zoomFactor
        return floatArrayOf(
            invZoom, 0f, 0f,
            0f, invZoom, 0f,
            0f, 0f, 1f,
        )
    }

    private fun resolveNormalizedFocalLengths(
        cfg: LivePhotoOpticalConfig,
        width: Int,
        height: Int,
    ): Pair<Double, Double> {
        val zoom = cfg.zoomRatio.coerceIn(0.5f, 50f).toDouble()
        val outAspect = height.toDouble() / width.toDouble()
        val hasPhysical = cfg.focalLengthMm > 0.1f && cfg.sensorWidthMm > 0.1f && cfg.sensorHeightMm > 0.1f
        val (flMm, sensorLongMm, sensorShortMm) = if (hasPhysical) {
            val longEdge = max(cfg.sensorWidthMm, cfg.sensorHeightMm).toDouble()
            val shortEdge = min(cfg.sensorWidthMm, cfg.sensorHeightMm).toDouble()
            Triple(cfg.focalLengthMm.toDouble(), longEdge, shortEdge)
        } else {
            val fl35 = cfg.focalLength35mmEq.takeIf { it > 5f }?.toDouble() ?: 24.0
            // 4:3 sensor with 43.27mm diagonal (34.61mm x 25.96mm)
            Triple(fl35, 34.613, 25.960)
        }
        val sensorAspect = sensorLongMm / sensorShortMm
        val visibleHeightMm: Double
        val visibleWidthMm: Double
        if (outAspect >= sensorAspect) {
            // Vertical-dominant crop (e.g. 9:16 from 3:4 sensor)
            visibleHeightMm = sensorLongMm / zoom
            visibleWidthMm = (sensorLongMm / outAspect) / zoom
        } else {
            // Horizontal-dominant crop (e.g. 1:1 from 3:4 sensor)
            visibleWidthMm = sensorShortMm / zoom
            visibleHeightMm = (sensorShortMm * outAspect) / zoom
        }
        val fxNdc = (2.0 * flMm / visibleWidthMm).coerceIn(0.4, 80.0)
        val fyNdc = (2.0 * flMm / visibleHeightMm).coerceIn(0.4, 80.0)
        return fxNdc to fyNdc
    }

    private fun computeCompensationVectorLocked(
        queryTsUs: Long,
        oisEnabled: Boolean,
    ): DoubleArray? {
        if (ringSize < 2) return null
        val oldestTs = timestampAtLogicalLocked(0)
        val newestTs = timestampAtLogicalLocked(ringSize - 1)
        if (queryTsUs < oldestTs - MAX_STALE_GAP_US || queryTsUs > newestTs + MAX_STALE_GAP_US) {
            return null
        }

        val clampedQueryTs = queryTsUs.coerceIn(oldestTs, newestTs)
        val q0 = samplePoseAtLocked(clampedQueryTs) ?: return null
        val availableFutureUs = (newestTs - clampedQueryTs).coerceIn(0L, MAX_LOOKAHEAD_US)
        val availablePastUs = (clampedQueryTs - oldestTs).coerceAtLeast(0L)

        // Estimate local angular speed to adaptively tighten past window during intentional panning.
        val probePastUs = min(80_000L, availablePastUs)
        val probeFutureUs = min(80_000L, availableFutureUs)
        val probeSpanUs = probePastUs + probeFutureUs
        var meanOmega = 0.0
        if (probeSpanUs >= 15_000L) {
            val qa = samplePoseAtLocked(clampedQueryTs - probePastUs)
            val qb = samplePoseAtLocked(clampedQueryTs + probeFutureUs)
            if (qa != null && qb != null) {
                val rel = quatLog(quatMul(quatConj(qa), qb))
                val angle = sqrt(rel[0] * rel[0] + rel[1] * rel[1] + rel[2] * rel[2])
                meanOmega = angle / (probeSpanUs * 1e-6)
            }
        }
        val panFactor = smoothstep(PAN_OMEGA_LOW_RAD_S.toDouble(), PAN_OMEGA_HIGH_RAD_S.toDouble(), meanOmega)

        val minPastWindow = max(availableFutureUs.toDouble(), 65_000.0)
        val pastWindowUs = lerp(STILL_PAST_WINDOW_US.toDouble(), minPastWindow, panFactor)
            .toLong()
            .coerceAtMost(availablePastUs)
        val sigmaUs = lerp(STILL_SIGMA_US.toDouble(), PAN_SIGMA_US.toDouble(), panFactor)

        val rSmooth = gaussianTangentMeanLocked(
            centerTsUs = clampedQueryTs,
            q0 = q0,
            pastWindowUs = pastWindowUs,
            futureWindowUs = availableFutureUs,
            sigmaUs = sigmaUs,
            steps = SMOOTH_SAMPLE_STEPS,
        )

        if (!oisEnabled) {
            return rSmooth
        }

        // Frequency-split OIS+EIS fusion: subtract high-frequency band already handled by 2-axis OIS
        // on pitch/yaw while keeping 100% full-band stabilization on roll (Z).
        val oisHalfWindow = min(OIS_SPLIT_WINDOW_US, min(availablePastUs, max(availableFutureUs, 15_000L)))
        val rOisBase = if (oisHalfWindow >= 10_000L) {
            gaussianTangentMeanLocked(
                centerTsUs = clampedQueryTs,
                q0 = q0,
                pastWindowUs = oisHalfWindow,
                futureWindowUs = min(oisHalfWindow, availableFutureUs),
                sigmaUs = OIS_SPLIT_SIGMA_US.toDouble(),
                steps = OIS_SAMPLE_STEPS,
            )
        } else {
            doubleArrayOf(0.0, 0.0, 0.0)
        }

        return doubleArrayOf(
            (rSmooth[0] - rOisBase[0]) * OIS_PITCH_YAW_GAIN,
            (rSmooth[1] - rOisBase[1]) * OIS_PITCH_YAW_GAIN,
            rSmooth[2],
        )
    }

    private fun gaussianTangentMeanLocked(
        centerTsUs: Long,
        q0: DoubleArray,
        pastWindowUs: Long,
        futureWindowUs: Long,
        sigmaUs: Double,
        steps: Int,
    ): DoubleArray {
        val totalSpan = pastWindowUs + futureWindowUs
        if (totalSpan <= 0L) return doubleArrayOf(0.0, 0.0, 0.0)
        val q0Inv = quatConj(q0)
        val invTwoSigmaSq = 0.5 / (sigmaUs * sigmaUs)
        var sumX = 0.0
        var sumY = 0.0
        var sumZ = 0.0
        var weightSum = 0.0

        for (i in 0..steps) {
            val frac = i.toDouble() / steps.toDouble()
            val dtUs = -pastWindowUs + frac * totalSpan
            val sampleTs = centerTsUs + dtUs.toLong()
            val qk = samplePoseAtLocked(sampleTs) ?: continue
            val rel = quatLog(quatMul(q0Inv, qk))
            val w = exp(-(dtUs * dtUs) * invTwoSigmaSq)
            sumX += w * rel[0]
            sumY += w * rel[1]
            sumZ += w * rel[2]
            weightSum += w
        }
        if (weightSum <= 1e-9) return doubleArrayOf(0.0, 0.0, 0.0)
        val invW = 1.0 / weightSum
        return doubleArrayOf(sumX * invW, sumY * invW, sumZ * invW)
    }

    private fun fillHomography(
        rx: Double,
        ry: Double,
        rz: Double,
        fxNdc: Double,
        fyNdc: Double,
        zoom: Double,
        zSign: Double,
        out: FloatArray,
    ) {
        val q = quatExp(rx, ry, rz)
        val w = q[0]
        val x = q[1]
        val y = q[2]
        val z = q[3]

        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val wx = w * x
        val wy = w * y
        val wz = w * z

        val r00 = 1.0 - 2.0 * (yy + zz)
        val r01 = 2.0 * (xy - wz)
        val r02 = 2.0 * (xz + wy)
        val r10 = 2.0 * (xy + wz)
        val r11 = 1.0 - 2.0 * (xx + zz)
        val r12 = 2.0 * (yz - wx)
        val r20 = 2.0 * (xz - wy)
        val r21 = 2.0 * (yz + wx)
        val r22 = 1.0 - 2.0 * (xx + yy)

        val invZoom = 1.0 / zoom
        val fxOverFy = fxNdc / fyNdc
        val fyOverFx = fyNdc / fxNdc

        // Column-major 3x3 matrix for GLES30.glUniformMatrix3fv(..., transpose = false, ...)
        // Column 0
        out[0] = (r00 * invZoom).toFloat()
        out[1] = (r10 * fyOverFx * invZoom).toFloat()
        out[2] = ((zSign * r20) / (fxNdc * zoom)).toFloat()
        // Column 1
        out[3] = (r01 * fxOverFy * invZoom).toFloat()
        out[4] = (r11 * invZoom).toFloat()
        out[5] = ((zSign * r21) / (fyNdc * zoom)).toFloat()
        // Column 2
        out[6] = (fxNdc * r02 * zSign).toFloat()
        out[7] = (fyNdc * r12 * zSign).toFloat()
        out[8] = r22.toFloat()
    }

    private fun isFeasible(m: FloatArray): Boolean {
        for (i in 0 until 4) {
            val cx = if ((i and 1) == 0) -1f else 1f
            val cy = if ((i and 2) == 0) -1f else 1f
            val px = m[0] * cx + m[3] * cy + m[6]
            val py = m[1] * cx + m[4] * cy + m[7]
            val pz = m[2] * cx + m[5] * cy + m[8]
            if (pz <= 0.1f) return false
            val nx = px / pz
            val ny = py / pz
            if (!nx.isFinite() || !ny.isFinite()) return false
            if (abs(nx) > MAX_CORNER_NDC || abs(ny) > MAX_CORNER_NDC) return false
        }
        return true
    }

    private fun integrateGyroLocked(dx: Double, dy: Double, dz: Double) {
        val dq = quatExp(dx, dy, dz)
        val nw = curW * dq[0] - curX * dq[1] - curY * dq[2] - curZ * dq[3]
        val nx = curW * dq[1] + curX * dq[0] + curY * dq[3] - curZ * dq[2]
        val ny = curW * dq[2] - curX * dq[3] + curY * dq[0] + curZ * dq[1]
        val nz = curW * dq[3] + curX * dq[2] - curY * dq[1] + curZ * dq[0]
        val norm = sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
        if (norm > 1e-12) {
            val inv = 1.0 / norm
            curW = nw * inv
            curX = nx * inv
            curY = ny * inv
            curZ = nz * inv
        }
    }

    private fun pushPoseLocked(tsUs: Long, w: Double, x: Double, y: Double, z: Double) {
        val idx = (ringHead + ringSize) % MAX_POSE_HISTORY
        if (ringSize == MAX_POSE_HISTORY) {
            ringHead = (ringHead + 1) % MAX_POSE_HISTORY
        } else {
            ringSize++
        }
        timestampsUs[idx] = tsUs
        qw[idx] = w
        qx[idx] = x
        qy[idx] = y
        qz[idx] = z
    }

    private fun resetPoseHistoryLocked() {
        ringHead = 0
        ringSize = 0
        lastSensorTsNs = 0L
        curW = 1.0
        curX = 0.0
        curY = 0.0
        curZ = 0.0
    }

    private fun physicalIndexLocked(logicalIndex: Int): Int =
        (ringHead + logicalIndex) % MAX_POSE_HISTORY

    private fun timestampAtLogicalLocked(logicalIndex: Int): Long =
        timestampsUs[physicalIndexLocked(logicalIndex)]

    private fun poseAtLogicalLocked(logicalIndex: Int): DoubleArray {
        val idx = physicalIndexLocked(logicalIndex)
        return doubleArrayOf(qw[idx], qx[idx], qy[idx], qz[idx])
    }

    private fun samplePoseAtLocked(targetTsUs: Long): DoubleArray? {
        if (ringSize == 0) return null
        if (targetTsUs <= timestampAtLogicalLocked(0)) {
            return poseAtLogicalLocked(0)
        }
        val lastLogical = ringSize - 1
        if (targetTsUs >= timestampAtLogicalLocked(lastLogical)) {
            return poseAtLogicalLocked(lastLogical)
        }
        var lo = 0
        var hi = lastLogical
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (timestampAtLogicalLocked(mid) <= targetTsUs) {
                lo = mid
            } else {
                hi = mid
            }
        }
        val t0 = timestampAtLogicalLocked(lo)
        val t1 = timestampAtLogicalLocked(hi)
        if (t1 <= t0) return poseAtLogicalLocked(lo)
        val alpha = (targetTsUs - t0).toDouble() / (t1 - t0).toDouble()
        return quatSlerp(poseAtLogicalLocked(lo), poseAtLogicalLocked(hi), alpha)
    }

    private fun quatConj(q: DoubleArray): DoubleArray =
        doubleArrayOf(q[0], -q[1], -q[2], -q[3])

    private fun quatMul(a: DoubleArray, b: DoubleArray): DoubleArray = doubleArrayOf(
        a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
        a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
        a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
        a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0],
    )

    private fun quatExp(rx: Double, ry: Double, rz: Double): DoubleArray {
        val theta = sqrt(rx * rx + ry * ry + rz * rz)
        if (theta < 1e-7) {
            val w = 1.0
            val x = 0.5 * rx
            val y = 0.5 * ry
            val z = 0.5 * rz
            val inv = 1.0 / sqrt(w * w + x * x + y * y + z * z)
            return doubleArrayOf(w * inv, x * inv, y * inv, z * inv)
        }
        val half = 0.5 * theta
        val k = sin(half) / theta
        return doubleArrayOf(cos(half), rx * k, ry * k, rz * k)
    }

    private fun quatLog(q: DoubleArray): DoubleArray {
        var w = q[0]
        var x = q[1]
        var y = q[2]
        var z = q[3]
        if (w < 0.0) {
            w = -w
            x = -x
            y = -y
            z = -z
        }
        val vNorm = sqrt(x * x + y * y + z * z)
        if (vNorm < 1e-8) {
            return doubleArrayOf(2.0 * x, 2.0 * y, 2.0 * z)
        }
        val theta = 2.0 * atan2(vNorm, w)
        val k = theta / vNorm
        return doubleArrayOf(x * k, y * k, z * k)
    }

    private fun quatSlerp(a: DoubleArray, b: DoubleArray, t: Double): DoubleArray {
        var bw = b[0]
        var bx = b[1]
        var by = b[2]
        var bz = b[3]
        var dot = a[0] * bw + a[1] * bx + a[2] * by + a[3] * bz
        if (dot < 0.0) {
            dot = -dot
            bw = -bw
            bx = -bx
            by = -by
            bz = -bz
        }
        if (dot > 0.9995) {
            val w = a[0] + t * (bw - a[0])
            val x = a[1] + t * (bx - a[1])
            val y = a[2] + t * (by - a[2])
            val z = a[3] + t * (bz - a[3])
            val inv = 1.0 / sqrt(w * w + x * x + y * y + z * z)
            return doubleArrayOf(w * inv, x * inv, y * inv, z * inv)
        }
        val theta0 = acos(dot.coerceIn(-1.0, 1.0))
        val sinTheta0 = sin(theta0)
        val w0 = sin((1.0 - t) * theta0) / sinTheta0
        val w1 = sin(t * theta0) / sinTheta0
        return doubleArrayOf(
            w0 * a[0] + w1 * bw,
            w0 * a[1] + w1 * bx,
            w0 * a[2] + w1 * by,
            w0 * a[3] + w1 * bz,
        )
    }

    private fun smoothstep(edge0: Double, edge1: Double, x: Double): Double {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t
}
