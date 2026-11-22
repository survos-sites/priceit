package org.survos.stonecam

import android.content.Context
import java.util.UUID

/** Pairing, stone grouping and batch state. Small, so SharedPreferences is enough. */
class Prefs(context: Context) {
    private val p = context.getSharedPreferences("stonecam", Context.MODE_PRIVATE)

    var server: String? get() = p.getString("server", null); set(v) = p.edit().putString("server", v).apply()
    var token: String? get() = p.getString("token", null); set(v) = p.edit().putString("token", v).apply()
    var user: String? get() = p.getString("user", null); set(v) = p.edit().putString("user", v).apply()
    val paired get() = !server.isNullOrBlank() && !token.isNullOrBlank()

    var stoneNumber: Int get() = p.getInt("stoneNumber", 0); set(v) = p.edit().putInt("stoneNumber", v).apply()

    /** Cemetery chosen in the picker; stamped on every photo until changed. */
    var cemeteryName: String get() = p.getString("cemeteryName", "") ?: ""; set(v) = p.edit().putString("cemeteryName", v).apply()
    var cemeteryId: String get() = p.getString("cemeteryId", "") ?: ""; set(v) = p.edit().putString("cemeteryId", v).apply()
    /** Names typed under "Other…", kept so they show up in the list next time. */
    var customCemeteries: Set<String> get() = p.getStringSet("customCemeteries", emptySet()) ?: emptySet(); set(v) = p.edit().putStringSet("customCemeteries", v).apply()

    /** One batch per calendar day on this phone: a day in the cemetery is one session. */
    fun batchId(today: String): String {
        if (p.getString("batchDay", null) != today) {
            p.edit().putString("batchDay", today).putString("batchId", UUID.randomUUID().toString()).apply()
        }
        return p.getString("batchId", null)!!
    }

    fun unpair() = p.edit().remove("server").remove("token").remove("user").apply()
}
