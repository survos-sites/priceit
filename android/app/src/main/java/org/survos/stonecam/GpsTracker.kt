package org.survos.stonecam

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

data class GpsState(
    val fix: Location? = null,
    val satellitesUsed: Int = 0,
    val satellitesVisible: Int = 0,
    val providerEnabled: Boolean = true,
) {
    /** Age of the last fix, measured on the monotonic clock (immune to wall-clock jumps). */
    fun ageMs(): Long? = fix?.let { (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000 }
    fun isFresh(): Boolean = (ageMs() ?: Long.MAX_VALUE) < FRESH_MS

    companion object { const val FRESH_MS = 5_000L }
}

/**
 * Keeps the GNSS receiver hot for as long as the camera screen is open: raw GPS_PROVIDER
 * at 1 Hz (like GPS Logger), never a one-shot lock per photo. Each photo takes the latest
 * fix plus the recent track, so accuracy can be re-estimated later.
 */
class GpsTracker(context: Context) {
    private val lm = context.getSystemService(LocationManager::class.java)
    private val _state = MutableStateFlow(GpsState())
    val state: StateFlow<GpsState> = _state
    private val recent = ArrayDeque<Location>()

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            synchronized(recent) {
                recent.addLast(location)
                while (recent.size > 30) recent.removeFirst()
            }
            _state.value = _state.value.copy(fix = location, providerEnabled = true)
        }
        override fun onProviderEnabled(provider: String) { _state.value = _state.value.copy(providerEnabled = true) }
        override fun onProviderDisabled(provider: String) { _state.value = _state.value.copy(providerEnabled = false) }
    }

    private val gnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            var used = 0
            for (i in 0 until status.satelliteCount) if (status.usedInFix(i)) used++
            _state.value = _state.value.copy(satellitesUsed = used, satellitesVisible = status.satelliteCount)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        _state.value = _state.value.copy(providerEnabled = lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
        lm.registerGnssStatusCallback(gnss, android.os.Handler(Looper.getMainLooper()))
    }

    fun stop() {
        lm.removeUpdates(listener)
        lm.unregisterGnssStatusCallback(gnss)
    }

    /** The "gps" object SSAI stores verbatim: latest fix plus up to 10 s of track. */
    fun snapshotJson(): JSONObject? {
        val s = _state.value
        val fix = s.fix ?: return null
        if (!s.isFresh()) return null
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val track = JSONArray()
        synchronized(recent) {
            recent.filter { (nowNanos - it.elapsedRealtimeNanos) < 10_000_000_000L }.forEach {
                track.put(JSONObject().put("latitude", it.latitude).put("longitude", it.longitude)
                    .put("accuracy", it.accuracy.toDouble()).put("timestamp", it.time))
            }
        }
        return JSONObject()
            .put("source", "android-gnss")
            .put("provider", fix.provider)
            .put("latitude", fix.latitude)
            .put("longitude", fix.longitude)
            .put("accuracy", fix.accuracy.toDouble())
            .put("altitude", if (fix.hasAltitude()) fix.altitude else JSONObject.NULL)
            .put("altitudeAccuracy", if (fix.hasVerticalAccuracy()) fix.verticalAccuracyMeters.toDouble() else JSONObject.NULL)
            .put("timestamp", fix.time)
            .put("ageMs", s.ageMs())
            .put("satellitesUsed", s.satellitesUsed)
            .put("satellitesVisible", s.satellitesVisible)
            .put("track", track)
    }
}
