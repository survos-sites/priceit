package org.survos.stonecam

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File

data class QueueCounts(val waiting: Int = 0, val uploaded: Int = 0, val failed: Int = 0, val lastError: String? = null)

/**
 * One JSON file per photo in filesDir/queue: { uri, metadata, receipt?, error? }.
 * The JPEG itself lives in the phone's gallery (DCIM/StoneCam), so it survives an
 * uninstall; this file only tracks whether the server has confirmed it.
 */
object CaptureQueue {
    private val _counts = MutableStateFlow(QueueCounts())
    val counts: StateFlow<QueueCounts> = _counts

    private fun dir(context: Context) = File(context.filesDir, "queue").apply { mkdirs() }

    fun add(context: Context, captureId: String, uri: String, metadata: JSONObject) {
        val tmp = File(dir(context), "$captureId.json.tmp")
        tmp.writeText(JSONObject().put("uri", uri).put("metadata", metadata).toString())
        tmp.renameTo(File(dir(context), "$captureId.json"))
        refresh(context)
    }

    fun all(context: Context): List<Pair<File, JSONObject>> =
        dir(context).listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }
            .mapNotNull { f -> runCatching { f to JSONObject(f.readText()) }.getOrNull() }

    /** Waiting = no receipt and not permanently rejected by the server. */
    fun pending(context: Context) = all(context).filter { (_, j) -> !j.has("receipt") && !j.optBoolean("rejected") }

    fun update(context: Context, file: File, json: JSONObject) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.toString())
        tmp.renameTo(file)
        refresh(context)
    }

    /** Give rejected photos another chance (e.g. after a server-side fix). */
    fun resetRejected(context: Context) {
        all(context).filter { it.second.optBoolean("rejected") }.forEach { (f, j) -> j.remove("rejected"); update(context, f, j) }
    }

    fun refresh(context: Context) {
        val items = all(context).map { it.second }
        _counts.value = QueueCounts(
            waiting = items.count { !it.has("receipt") && !it.optBoolean("rejected") },
            uploaded = items.count { it.has("receipt") },
            failed = items.count { it.optBoolean("rejected") },
            lastError = items.lastOrNull { !it.has("receipt") && it.has("error") }?.optString("error"),
        )
    }
}
