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

    var newStoneEachShot: Boolean get() = p.getBoolean("newStoneEachShot", true); set(v) = p.edit().putBoolean("newStoneEachShot", v).apply()
    var stoneId: String? get() = p.getString("stoneId", null); set(v) = p.edit().putString("stoneId", v).apply()
    var stoneNumber: Int get() = p.getInt("stoneNumber", 0); set(v) = p.edit().putInt("stoneNumber", v).apply()
    var photosOfStone: Int get() = p.getInt("photosOfStone", 0); set(v) = p.edit().putInt("photosOfStone", v).apply()

    /** One batch per calendar day on this phone: a day in the cemetery is one session. */
    fun batchId(today: String): String {
        if (p.getString("batchDay", null) != today) {
            p.edit().putString("batchDay", today).putString("batchId", UUID.randomUUID().toString()).apply()
        }
        return p.getString("batchId", null)!!
    }

    fun unpair() = p.edit().remove("server").remove("token").remove("user").apply()
}
