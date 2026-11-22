package org.survos.stonecam

import android.content.Context
import android.net.Uri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Uploads every queued photo to {server}{api}/upload. Runs in the background
 * whenever there is a network, retries with backoff, and only marks a photo done when
 * the server's receipt matches its captureId and SHA-256.
 */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = Prefs(applicationContext)
        val server = prefs.server ?: return@withContext Result.success() // not paired: photos wait
        val token = prefs.token ?: return@withContext Result.success()
        var transient = false

        for ((file, json) in CaptureQueue.pending(applicationContext)) {
            val metadata = json.getJSONObject("metadata")
            val captureId = metadata.getString("captureId")
            val bytes = try {
                applicationContext.contentResolver.openInputStream(Uri.parse(json.getString("uri")))!!.use { it.readBytes() }
            } catch (e: Exception) {
                json.put("rejected", true).put("error", "Photo file missing from gallery: ${e.message}")
                CaptureQueue.update(applicationContext, file, json); continue
            }
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", "$captureId.jpg", bytes.toRequestBody("image/jpeg".toMediaType()))
                .addFormDataPart("metadata", metadata.toString())
                .build()
            val request = Request.Builder().url(server.trimEnd('/') + prefs.api + "/upload")
                .header("Authorization", "Bearer $token").header("Accept", "application/json").post(body).build()

            try {
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    val result = runCatching { JSONObject(text) }.getOrNull()
                    when {
                        response.code == 401 -> {
                            json.put("error", "Not signed in. Pair the app again.")
                            CaptureQueue.update(applicationContext, file, json)
                            return@withContext Result.failure()
                        }
                        response.isSuccessful && result != null && result.optBoolean("stored")
                            && result.optString("captureId") == captureId && result.optString("sha256") == sha -> {
                            json.put("receipt", result).remove("error")
                        }
                        response.code == 422 || response.code == 409 || response.code == 413 -> {
                            json.put("rejected", true).put("error", result?.optString("error") ?: "Rejected (${response.code})")
                        }
                        else -> {
                            transient = true
                            json.put("error", result?.optString("error")?.takeIf { it.isNotBlank() } ?: "Server error ${response.code}")
                        }
                    }
                    CaptureQueue.update(applicationContext, file, json)
                }
            } catch (e: Exception) {
                transient = true
                json.put("error", "Network: ${e.message}")
                CaptureQueue.update(applicationContext, file, json)
            }
        }
        if (transient) Result.retry() else Result.success()
    }

    companion object {
        private val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS).writeTimeout(90, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS)
            .build()

        /**
         * [now] = true replaces any queued attempt, cancelling a long retry backoff (e.g. after
         * the server was unreachable for an hour). Use it when the app opens; captures append so
         * a rapid series of shots doesn't keep restarting the upload in progress.
         */
        fun enqueue(context: Context, now: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("stone-upload", if (now) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        /** Confirms a freshly paired token works; returns the user it belongs to. */
        fun whoAmI(server: String, api: String, token: String): String {
            val request = Request.Builder().url(server.trimEnd('/') + api + "/me")
                .header("Authorization", "Bearer $token").header("Accept", "application/json").build()
            client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("Server said ${r.code}")
                return JSONObject(r.body!!.string()).optString("user")
            }
        }
    }
}
