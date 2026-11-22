package org.survos.stonecam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import org.json.JSONObject

/** Device azimuth/pitch/roll from the rotation-vector sensor, sampled at the shutter. */
class PoseTracker(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(SensorManager::class.java)
    private val rotation = FloatArray(9)
    private val angles = FloatArray(3)
    @Volatile private var last: Triple<FloatArray, Int, Long>? = null

    fun start() {
        sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }
    fun stop() = sm.unregisterListener(this)

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotation, event.values)
        SensorManager.getOrientation(rotation, angles)
        last = Triple(angles.copyOf(), event.accuracy, SystemClock.elapsedRealtime())
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun snapshotJson(width: Int, height: Int): JSONObject {
        val sample = last
        val fresh = sample != null && SystemClock.elapsedRealtime() - sample.third < 2000
        val sensor = if (fresh) {
            val (a, acc, _) = sample!!
            fun deg(r: Float) = Math.toDegrees(r.toDouble())
            JSONObject().put("azimuthDegrees", (deg(a[0]) + 360) % 360).put("pitchDegrees", deg(a[1]))
                .put("rollDegrees", deg(a[2])).put("accuracy", acc).put("source", "android-rotation-vector")
        } else JSONObject.NULL
        return JSONObject()
            .put("version", 1)
            .put("sensor", sensor)
            .put("sensorStatus", if (fresh) "available" else if (sample != null) "stale" else "unavailable")
            .put("camera", JSONObject().put("facingMode", "environment").put("width", width).put("height", height))
            .put("distance", JSONObject.NULL)
    }
}
