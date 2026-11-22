package org.survos.stonecam

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.IOException
import java.util.UUID

/**
 * Reads NMEA-0183 from an external Bluetooth GNSS receiver over classic Bluetooth serial
 * (SPP), e.g. the Columbus P-7 Pro (L1+L5, SBAS; 0.5 m CEP50; pairs as "P-7 Pro SPP";
 * GGA/RMC/GSA/GSV at 1 Hz by default).
 *
 * The receiver must be paired in Android's Bluetooth settings first. The device is chosen
 * by [Prefs.gnssDevice] (a Bluetooth name or MAC address); blank means "use a paired device
 * whose name contains P-7 or GNSS, if there is one", and stays silent when there isn't.
 *
 * [onLinkChange] fires with false when a working link drops (socket closed, or no NMEA for
 * [SILENCE_MS]) and true when it comes back, so the screen can beep.
 */
class ExternalGnss(
    private val context: Context,
    private val gps: GpsTracker,
    private val prefs: Prefs,
    private val onLinkChange: (connected: Boolean) -> Unit = {},
) {
    @Volatile private var running = false
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var lastLineAt = 0L
    @Volatile private var linked = false
    private var thread: Thread? = null
    private var watchdog: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread(::loop, "external-gnss").also { it.isDaemon = true; it.start() }
        // A receiver that loses power can leave the socket open and silent; readLine() would
        // block forever. Close it after SILENCE_MS without data so the drop is noticed.
        watchdog = Thread({
            while (running) {
                pause(1000)
                val started = connectStartedAt
                if (started > 0 && SystemClock.elapsedRealtime() - started > CONNECT_TIMEOUT_MS) {
                    Log.w(TAG, "connect timed out, closing"); connectStartedAt = 0L; runCatching { socket?.close() }
                }
                if (linked && SystemClock.elapsedRealtime() - lastLineAt > SILENCE_MS) { Log.w(TAG, "no NMEA for ${SILENCE_MS}ms, closing"); runCatching { socket?.close() } }
            }
        }, "external-gnss-watchdog").also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        thread?.interrupt()
        thread = null
        watchdog?.interrupt()
        watchdog = null
        linked = false // a deliberate stop is not a dropout: no beep
        gps.onExternalStatus(null)
    }

    /** Pick up a changed device setting without restarting the screen. */
    fun restart() { stop(); start() }

    private fun pause(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}

    private fun hasPermission() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun loop() {
        while (running) {
            val wanted = prefs.gnssDevice.trim()
            val explicit = wanted.isNotEmpty()
            val target = if (explicit) wanted else DEFAULT_NAME
            if (!hasPermission()) {
                gps.onExternalStatus(if (explicit) "Allow Nearby devices to use $target" else null); pause(5000); continue
            }
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) {
                gps.onExternalStatus(if (explicit) "Bluetooth is off ($target)" else null); pause(5000); continue
            }
            val device = if (explicit) adapter.bondedDevices.firstOrNull { it.address.equals(target, true) || it.name == target }
                else adapter.bondedDevices.firstOrNull { d -> AUTO_NAMES.any { d.name?.contains(it, ignoreCase = true) == true } }
            if (device == null) {
                gps.onExternalStatus(if (explicit) "$target is not paired" else null); pause(5000); continue
            }
            val label = device.name ?: target
            try {
                gps.onExternalStatus("Connecting to $label…")
                // Needs BLUETOOTH_SCAN on Android 12+; only an optimisation for an already-paired device.
                runCatching { adapter.cancelDiscovery() }
                val s = connectAny(device)
                socket = s
                gps.onExternalStatus("$label: waiting for fix")
                val reader = s.inputStream.bufferedReader(Charsets.US_ASCII)
                var lines = 0
                while (running) {
                    val line = reader.readLine() ?: break
                    lastLineAt = SystemClock.elapsedRealtime()
                    if (lines++ < 40) Log.d(TAG, "nmea: ${line.take(100)}")
                    if (!linked) { linked = true; onLinkChange(true) }
                    parseGga(line)?.let { fix ->
                        if (fix.quality == 0) gps.onExternalStatus("$label: no fix yet")
                        else { gps.onExternalStatus(label); gps.onExternalFix(fix) }
                    }
                }
            } catch (e: SecurityException) {
                if (running) gps.onExternalStatus("$label: permission denied (${e.message?.take(60)})")
            } catch (e: IOException) {
                Log.w(TAG, "link error: ${e.message}")
                if (running) gps.onExternalStatus("$label: ${e.message ?: "disconnected"}")
            } finally {
                runCatching { socket?.close() }
                socket = null
                if (linked) {
                    linked = false
                    if (running) { gps.onExternalStatus("$label: disconnected"); onLinkChange(false) }
                }
            }
            pause(3000)
        }
    }

    @Volatile private var connectStartedAt = 0L

    /**
     * Cheap SPP receivers differ in what they accept, so try in order: secure SPP by UUID,
     * insecure SPP by UUID, then RFCOMM channel 1 directly. Each attempt is cut off after
     * [CONNECT_TIMEOUT_MS] by the watchdog, because connect() can otherwise hang for minutes.
     */
    @SuppressLint("MissingPermission")
    private fun connectAny(device: android.bluetooth.BluetoothDevice): BluetoothSocket {
        val attempts = listOf<Pair<String, () -> BluetoothSocket>>(
            "secure" to { device.createRfcommSocketToServiceRecord(SPP) },
            "insecure" to { device.createInsecureRfcommSocketToServiceRecord(SPP) },
            "channel1" to { device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(device, 1) as BluetoothSocket },
        )
        var last: Exception? = null
        for ((name, make) in attempts) {
            if (!running) break
            val s = try { make() } catch (e: Exception) { last = e; continue }
            socket = s
            connectStartedAt = SystemClock.elapsedRealtime()
            try {
                s.connect()
                connectStartedAt = 0L
                Log.i(TAG, "connected ($name)")
                return s
            } catch (e: IOException) {
                connectStartedAt = 0L
                Log.w(TAG, "connect $name failed: ${e.message}")
                runCatching { s.close() }
                last = e
            }
        }
        throw (last as? IOException) ?: IOException(last?.message ?: "could not connect")
    }

    companion object {
        private const val TAG = "StoneCamGnss"
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val DEFAULT_NAME = "P-7 Pro SPP"
        /** Blank setting: first paired device whose name contains one of these. */
        private val AUTO_NAMES = listOf("P-7", "GNSS")
        private const val SILENCE_MS = 5_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L

        /** $xxGGA → fix; null for other sentences or a bad checksum. Quality 0 is returned so the UI can say "no fix". */
        fun parseGga(raw: String): ExternalFix? {
            val line = raw.trim()
            if (line.length < 7 || line[0] != '$' || line.substring(3, 6) != "GGA") return null
            val star = line.lastIndexOf('*')
            if (star > 0 && star + 3 <= line.length) {
                val sum = line.substring(1, star).fold(0) { acc, c -> acc xor c.code }
                if (line.substring(star + 1, star + 3).toIntOrNull(16) != sum) return null
            }
            val f = line.substring(0, if (star > 0) star else line.length).split(',')
            if (f.size < 10) return null
            val quality = f[6].toIntOrNull() ?: 0
            val sats = f[7].toIntOrNull() ?: 0
            val hdop = f[8].toDoubleOrNull()
            val loc = Location("external-gnss")
            if (quality > 0) {
                loc.latitude = degrees(f[2], f[3]) ?: return null
                loc.longitude = degrees(f[4], f[5]) ?: return null
                f[9].toDoubleOrNull()?.let { loc.altitude = it }
                // GGA has no accuracy field. HDOP x 1 m is a rough 1-sigma estimate for an
                // SBAS dual-frequency fix (vendor spec: 0.5 m CEP50, 1.5 m CEP95).
                loc.accuracy = ((hdop ?: 2.0) * 1.0).coerceAtLeast(0.5).toFloat()
            }
            loc.time = System.currentTimeMillis()
            loc.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            return ExternalFix(loc, quality, sats, hdop)
        }

        /** NMEA ddmm.mmmm / dddmm.mmmm plus hemisphere → signed decimal degrees. */
        private fun degrees(value: String, hemisphere: String): Double? {
            val v = value.toDoubleOrNull() ?: return null
            val deg = (v / 100).toInt()
            val result = deg + (v - deg * 100) / 60.0
            return if (hemisphere == "S" || hemisphere == "W") -result else result
        }
    }
}
