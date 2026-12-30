package io.github.sama01coreplayops.windroid32

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.SystemClock

/** Keep the hardware inventory and sample indices in the same order as nt/motion.cpp. */
private val phoneSensorTypes = intArrayOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE,
    Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_LIGHT, Sensor.TYPE_PRESSURE,
    Sensor.TYPE_PROXIMITY, Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_GRAVITY)

/** Windows has its own sampling requests. A request can outlive the screen, its readings cannot. */
internal class PhoneSensors(context: Context, private val main: Handler, private val send: (String) -> Unit) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensors by lazy { phoneSensorTypes.map(manager::getDefaultSensor) }
    private val requested = IntArray(phoneSensorTypes.size)
    private val periods = IntArray(phoneSensorTypes.size)
    private val times = LongArray(phoneSensorTypes.size)
    private val quaternion = FloatArray(4)
    private var magneticAccuracy = -1
    private var rotationStart = 0L
    private var visible = false
    private var enabled = false
    private var since = 0L

    fun begin(tell: (String) -> Unit) {
        enabled = true
        // Capability information can be replayed on connection, samples never are.
        tell(buildString {
            append("M have")
            for (s in sensors) {
                append(' ').append(s?.maximumRange?.toRawBits() ?: 0)
                append(' ').append(s?.resolution?.toRawBits() ?: 0)
                append(' ').append(s?.minDelay ?: -1)
            }
        })
    }

    fun end() {
        if (!enabled) return
        enabled = false
        disconnected()
        send("M off")
    }

    fun disconnected() {
        requested.fill(0)
        if (enabled || periods.any { it != 0 }) sync()
    }

    fun foreground(yes: Boolean) {
        if (visible == yes) return
        visible = yes
        since = SystemClock.elapsedRealtimeNanos()
        if (!enabled) return
        sync()
        if (!yes) send("M clear")
    }

    fun demand(periodsMs: String) {
        if (!enabled) return
        val intervals = periodsMs.split(' ')
        if (intervals.size != requested.size) return
        val values = intervals.map { it.toIntOrNull()?.takeIf { t -> t in 0..10000 } ?: return }
        for (i in requested.indices) requested[i] = values[i]
        sync()
    }

    private fun sync() {
        for (i in requested.indices) {
            val sensor = sensors[i] ?: continue
            // The Windows orientation type also requires magnetometer accuracy. When
            // only rotation is requested, keep just the accuracy and send no field data.
            val interval = if (i == 2 && requested[2] == 0 && requested[3] > 0) 200 else requested[i]
            val wanted = if (enabled && visible && interval > 0) maxOf(20, interval) else 0
            if (periods[i] == wanted) continue
            if (periods[i] != 0) manager.unregisterListener(this, sensor)
            periods[i] = 0
            times[i] = 0
            if (i == 2) magneticAccuracy = -1
            if (i == 3) rotationStart = SystemClock.elapsedRealtimeNanos()
            if (wanted == 0) continue
            if (runCatching { manager.registerListener(this, sensor, wanted * 1000, main) }.getOrDefault(false))
                periods[i] = wanted
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (!enabled || !visible) return
        val i = phoneSensorTypes.indexOf(event.sensor.type)
        if (i < 0 || periods[i] == 0 || event.timestamp <= times[i]) return
        val onChange = event.sensor.reportingMode == Sensor.REPORTING_MODE_ON_CHANGE
        val now = SystemClock.elapsedRealtimeNanos()
        // An on-change sensor often returns its current state with an older timestamp.
        if (!onChange && (event.timestamp < since || now - event.timestamp > 1_000_000_000L)) return
        if (i == 2) {
            magneticAccuracy = event.accuracy
            if (requested[i] == 0) return
        }
        // Give the field sensor up to 60 ms for its first reading, then report
        // Unknown instead of blocking if the device has no calibration status.
        if (i == 3 && magneticAccuracy < 0 && periods[2] != 0 && periods[3] < 60 &&
            now - rotationStart < 60_000_000L) return
        if (!onChange && event.timestamp - times[i] < periods[i] * 800_000L) return
        if (event.values.size < if (i in 4..6) 1 else 3) return
        val v = if (i == 3) {
            SensorManager.getQuaternionFromVector(quaternion, event.values)
            quaternion
        } else event.values
        val n = when (i) { 3 -> 4; in 4..6 -> 1; else -> 3 }
        for (j in 0 until n) if (!v[j].isFinite()) return
        times[i] = event.timestamp
        send(buildString {
            append("M ").append(i).append(' ').append(if (onChange) 0L else (now - event.timestamp).coerceAtLeast(0) / 1000)
            append(' ').append(if (i == 3) magneticAccuracy else event.accuracy)
            for (j in 0..3) append(' ').append(if (j < n) v[j].toRawBits() else 0)
        })
    }
}
