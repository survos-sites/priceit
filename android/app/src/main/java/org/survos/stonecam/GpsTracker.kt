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

/** Latest fix from the external Bluetooth receiver (Columbus P-7 Pro), with its own quality fields. */
data class ExternalFix(val location: Location, val quality: Int, val satellites: Int, val hdop: Double?) {
    /** GGA fix quality 1 = autonomous, 2 = SBAS/DGPS, 4/5 = RTK fixed/float. */
    val qualityLabel get() = when (quality) { 2 -> "SBAS"; 4 -> "RTK fixed"; 5 -> "RTK float"; else -> "GPS" }
}

data class GpsState(
    /** The fix photos use: the external receiver's when it is fresh, otherwise the phone's. */
    val fix: Location? = null,
    val source: String = "phone",
    val satellitesUsed: Int = 0,
    val satellitesVisible: Int = 0,
    val providerEnabled: Boolean = true,
    val external: ExternalFix? = null,
    /** null when no receiver is configured; otherwise a short status for the GPS bar. */
    val externalStatus: String? = null,
) {
    /** Age of the last fix, measured on the monotonic clock (immune to wall-clock jumps). */
    fun ageMs(): Long? = fix?.let { (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000 }
    fun isFresh(): Boolean = (ageMs() ?: Long.MAX_VALUE) < FRESH_MS

    companion object { const val FRESH_MS = 5_000L }
}

/**
 * Keeps the phone's GNSS hot for as long as the camera screen is open (raw GPS_PROVIDER at
 * 1 Hz, never a one-shot lock per photo) and, when an external receiver is connected, prefers
 * its fixes. Each photo takes the latest fix plus the recent track.
 */
class GpsTracker(context: Context) {
    private val lm = context.getSystemService(LocationManager::class.java)
    private val _state = MutableStateFlow(GpsState())
    val state: StateFlow<GpsState> = _state
    private val recent = ArrayDeque<Location>()

    @Volatile private var phoneFix: Location? = null
    @Volatile private var external: ExternalFix? = null

    private fun remember(location: Location) = synchronized(recent) {
        recent.addLast(location)
        while (recent.size > 30) recent.removeFirst()
    }

    private fun fresh(l: Location?) = l != null && (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) < 3_000_000_000L

    /** Recompute which fix photos should use. External wins while it is fresh (< 3 s). */
    private fun publish() {
        val ext = external
        val useExternal = ext != null && fresh(ext.location)
        _state.value = _state.value.copy(
            fix = if (useExternal) ext!!.location else phoneFix,
            source = if (useExternal) "external" else "phone",
            external = ext,
        )
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            phoneFix = location
            if (!fresh(external?.location)) remember(location)
            _state.value = _state.value.copy(providerEnabled = true)
            publish()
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

    /** Called by [ExternalGnss] for every valid GGA fix. */
    fun onExternalFix(fix: ExternalFix) {
        external = fix
        remember(fix.location)
        publish()
    }

    fun onExternalStatus(status: String?) {
        _state.value = _state.value.copy(externalStatus = status)
        publish()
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
            recent.filter { it.provider == fix.provider && (nowNanos - it.elapsedRealtimeNanos) < 10_000_000_000L }.forEach {
                track.put(JSONObject().put("latitude", it.latitude).put("longitude", it.longitude)
                    .put("accuracy", it.accuracy.toDouble()).put("timestamp", it.time))
            }
        }
        val json = JSONObject()
            .put("latitude", fix.latitude)
            .put("longitude", fix.longitude)
            .put("accuracy", fix.accuracy.toDouble())
            .put("altitude", if (fix.hasAltitude()) fix.altitude else JSONObject.NULL)
            .put("altitudeAccuracy", if (fix.hasVerticalAccuracy()) fix.verticalAccuracyMeters.toDouble() else JSONObject.NULL)
            .put("timestamp", fix.time)
            .put("ageMs", s.ageMs())
            .put("track", track)
        val ext = s.external
        if (s.source == "external" && ext != null) {
            json.put("source", "external-gnss").put("provider", fix.provider)
                .put("fixQuality", ext.quality).put("fixType", ext.qualityLabel)
                .put("hdop", ext.hdop ?: JSONObject.NULL).put("satellitesUsed", ext.satellites)
                // NMEA GGA carries no accuracy; this is HDOP × 1 m, an estimate, not a measurement.
                .put("accuracySource", "estimated from HDOP")
                .put("phone", phoneFix?.let { JSONObject().put("latitude", it.latitude).put("longitude", it.longitude).put("accuracy", it.accuracy.toDouble()) } ?: JSONObject.NULL)
        } else {
            json.put("source", "android-gnss").put("provider", fix.provider)
                .put("satellitesUsed", s.satellitesUsed).put("satellitesVisible", s.satellitesVisible)
        }
        return json
    }
}
