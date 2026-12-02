package com.hinnka.mycamera.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.hinnka.mycamera.utils.PLog
import java.util.ArrayDeque

class BurstGyroRecorder(context: Context) {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
        ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val samples = ArrayDeque<GyroSample>(MAX_SAMPLES)
    private val lock = Any()
    private val threadLock = Any()
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    @Volatile
    private var recording = false

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!recording || event.values.size < 3) return
            val hasBias = event.sensor.type == Sensor.TYPE_GYROSCOPE_UNCALIBRATED && event.values.size >= 6
            val sample = GyroSample(
                timestampNs = event.timestamp,
                x = event.values[0] - if (hasBias) event.values[3] else 0f,
                y = event.values[1] - if (hasBias) event.values[4] else 0f,
                z = event.values[2] - if (hasBias) event.values[5] else 0f,
            )
            synchronized(lock) {
                // 按容量和时间窗口（保留最近 2.5s）共同淘汰旧样本，支持预览常驻供 ZSL 与连拍第 0 帧直接查询
                val minTimestampNs = sample.timestampNs - MAX_RETENTION_NS
                while (samples.size >= MAX_SAMPLES ||
                    (samples.isNotEmpty() && samples.peekFirst()!!.timestampNs < minTimestampNs)
                ) {
                    samples.removeFirst()
                }
                samples.addLast(sample)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /**
     * 启动高频陀螺仪采集。优先绑定独立轻量传感器线程，避免与 cameraHandler 争抢相机回调；
     * 已在采集中时保持原有环形缓冲，不清空历史样本，使 ZSL 缓存帧也能获得完整防抖窗口。
     */
    fun start(handler: Handler? = null): Boolean {
        if (recording) return true
        val gyro = sensor ?: run {
            PLog.w(TAG, "Burst Gyro unavailable")
            return false
        }
        val targetHandler = ensureSensorHandler() ?: handler
        recording = sensorManager.registerListener(
            listener,
            gyro,
            SensorManager.SENSOR_DELAY_FASTEST,
            targetHandler,
        )
        if (!recording) PLog.w(TAG, "Failed to register burst Gyro listener")
        return recording
    }

    fun stop() {
        if (!recording) return
        recording = false
        sensorManager.unregisterListener(listener)
    }

    fun exposureWindow(startTimestampNs: Long, exposureTimeNs: Long): GyroExposureWindow {
        val safeExposureNs = exposureTimeNs.coerceAtLeast(0L)
        val endTimestampNs = startTimestampNs.saturatingAdd(safeExposureNs)
        if (safeExposureNs == 0L) {
            return GyroExposureWindow.unavailable(startTimestampNs, endTimestampNs)
        }
        val guardStart = (startTimestampNs - WINDOW_GUARD_NS).coerceAtLeast(0L)
        val guardEnd = endTimestampNs.saturatingAdd(WINDOW_GUARD_NS)
        // 样本按时间戳递增，刚曝光完的帧集中在队尾，从尾部反向扫描可快速定位窗口并提前结束
        val snapshot = synchronized(lock) {
            val reversed = ArrayList<GyroSample>()
            val iterator = samples.descendingIterator()
            while (iterator.hasNext()) {
                val sample = iterator.next()
                if (sample.timestampNs > guardEnd) continue
                if (sample.timestampNs < guardStart) break
                reversed.add(sample)
            }
            reversed.reverse()
            reversed
        }
        return GyroExposureWindowIntegrator.integrate(snapshot, startTimestampNs, endTimestampNs)
    }

    fun release() {
        stop()
        synchronized(lock) { samples.clear() }
        synchronized(threadLock) {
            sensorThread?.quitSafely()
            sensorThread = null
            sensorHandler = null
        }
    }

    private fun ensureSensorHandler(): Handler? = synchronized(threadLock) {
        val existing = sensorHandler
        if (existing != null && sensorThread?.isAlive == true) {
            return existing
        }
        val thread = HandlerThread("BurstGyroRecorder", Process.THREAD_PRIORITY_MORE_FAVORABLE).apply {
            start()
        }
        sensorThread = thread
        Handler(thread.looper).also { sensorHandler = it }
    }

    private fun Long.saturatingAdd(value: Long): Long {
        return if (value > 0L && this > Long.MAX_VALUE - value) Long.MAX_VALUE else this + value
    }

    private companion object {
        const val TAG = "BurstGyroRecorder"
        const val MAX_SAMPLES = 8_192
        const val MAX_RETENTION_NS = 2_500_000_000L
        const val WINDOW_GUARD_NS = 2_000_000L
    }
}
