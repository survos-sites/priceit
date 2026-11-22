package org.survos.stonecam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * What the ready check knows right now.
 * - [motion]: smoothed gyroscope rate, rad/s (0 = perfectly still).
 * - [sharpness]: Laplacian variance of the centre of the preview, relative to the sharpest
 *   frame of the last few seconds (1.0 = as sharp as it has been).
 * - [rotation]: Surface.ROTATION_* derived from gravity, NOT the (portrait-locked) display,
 *   so a phone held upside down on a monopod still saves upright photos.
 */
data class ReadyState(
    val motion: Float = 1f,
    val sharpness: Float = 0f,
    val brightness: Float = 0.5f,
    val rotation: Int = Surface.ROTATION_0,
) {
    val still get() = motion < STILL_RAD_S
    val sharp get() = sharpness >= SHARP_RATIO
    val exposed get() = brightness in 0.08f..0.92f
    val ready get() = still && sharp && exposed

    companion object {
        const val STILL_RAD_S = 0.10f
        /** Below this the phone is "settling": close enough to start the parking-sensor tick. */
        const val SETTLING_RAD_S = 0.45f
        /** Moving faster than this re-arms auto capture after a shot. */
        const val REARM_RAD_S = 0.6f
        const val SHARP_RATIO = 0.65f
    }
}

/** Gyro + gravity sensor listener and a CameraX analyzer for sharpness/exposure. */
class ReadyDetector(context: Context) : SensorEventListener, ImageAnalysis.Analyzer {
    private val sm = context.getSystemService(SensorManager::class.java)
    private val _state = MutableStateFlow(ReadyState())
    val state: StateFlow<ReadyState> = _state

    private var motionEma = 1f
    private var gx = 0f
    private var gy = 9.8f

    /** Recent sharpness samples (time ms → variance) for the adaptive "as sharp as it gets" baseline. */
    private val recent = ArrayDeque<Pair<Long, Double>>()

    fun start() {
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        (sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))
            ?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() = sm.unregisterListener(this)

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val m = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
                motionEma = motionEma * 0.8f + m * 0.2f
                _state.value = _state.value.copy(motion = motionEma)
            }
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> {
                gx = gx * 0.7f + e.values[0] * 0.3f
                gy = gy * 0.7f + e.values[1] * 0.3f
                // Keep the last rotation when the phone points straight down/up (gravity mostly on z).
                if (abs(gx) > 4f || abs(gy) > 4f) {
                    val rotation = if (abs(gy) >= abs(gx)) {
                        if (gy > 0) Surface.ROTATION_0 else Surface.ROTATION_180
                    } else {
                        if (gx > 0) Surface.ROTATION_90 else Surface.ROTATION_270
                    }
                    if (rotation != _state.value.rotation) _state.value = _state.value.copy(rotation = rotation)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /**
     * Laplacian variance over the centre half of the luma plane, every 2nd pixel. Cheap enough
     * for every preview frame at 640×480. Compared against the best of the last 4 s, because
     * absolute values depend on how much texture the stone has.
     */
    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes[0]
            val buf = plane.buffer
            val stride = plane.rowStride
            val w = image.width; val h = image.height
            val x0 = w / 4; val x1 = w * 3 / 4; val y0 = h / 4; val y1 = h * 3 / 4
            var n = 0; var sum = 0.0; var sumSq = 0.0; var lum = 0L
            var y = y0 + 2
            while (y < y1 - 2) {
                var x = x0 + 2
                val row = y * stride
                while (x < x1 - 2) {
                    val c = buf.get(row + x).toInt() and 0xFF
                    val l = buf.get(row + x - 2).toInt() and 0xFF
                    val r = buf.get(row + x + 2).toInt() and 0xFF
                    val u = buf.get(row - 2 * stride + x).toInt() and 0xFF
                    val d = buf.get(row + 2 * stride + x).toInt() and 0xFF
                    val lap = (l + r + u + d - 4 * c).toDouble()
                    sum += lap; sumSq += lap * lap; lum += c; n++
                    x += 2
                }
                y += 2
            }
            if (n == 0) return
            val mean = sum / n
            val variance = sumSq / n - mean * mean
            val now = SystemClock.elapsedRealtime()
            recent.addLast(now to variance)
            while (recent.isNotEmpty() && now - recent.first().first > 4000) recent.removeFirst()
            val best = recent.maxOf { it.second }.coerceAtLeast(30.0) // floor: a featureless frame is never "sharp"
            _state.value = _state.value.copy(
                sharpness = (variance / best).toFloat().coerceIn(0f, 1f),
                brightness = (lum.toDouble() / n / 255.0).toFloat(),
            )
        } finally {
            image.close()
        }
    }
}
