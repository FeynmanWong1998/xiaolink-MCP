package wtf.mahdi.glassesconnect.agentbridge

import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Auto-release executor (r8, official mode): deletes one file from the glasses over the same
 * HTTP file API the sync download uses (`GET /v1/files/<url>` -> `DELETE /v1/files/?id=<id>`),
 * after the synced copy has passed its MD5 check and is saved on the phone.
 *
 * Called from GlassesController's sync loop via AgentBridge.releaseNow: by auto-clean (every sync)
 * and by the "Clean up now" sync (cleanVerified); the agent has no delete tool.
 */

/** 10 s end-to-end budget for one DELETE (connect + write + read); a failure only logs. */
private const val RELEASE_TIMEOUT_S = 10L

private val releaseClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(RELEASE_TIMEOUT_S, TimeUnit.SECONDS)
    .writeTimeout(RELEASE_TIMEOUT_S, TimeUnit.SECONDS)
    .readTimeout(RELEASE_TIMEOUT_S, TimeUnit.SECONDS)
    .callTimeout(RELEASE_TIMEOUT_S, TimeUnit.SECONDS)
    .build()

/**
 * Sends `DELETE <baseUrl>/v1/files/?id=<id>` where [baseUrl] is the glasses' Wi-Fi Direct HTTP
 * endpoint (`http://<glasses-ip>:8080`) and [id] is the glasses identifier from the file list.
 * Returns true on a 2xx response. Never throws: network errors, timeouts and non-2xx are false.
 */
fun deleteOnGlasses(baseUrl: String, id: String): Boolean {
    if (baseUrl.isBlank() || id.isBlank()) return false
    val url = baseUrl.trim().trimEnd('/') + "/v1/files/?id=" + URLEncoder.encode(id, "UTF-8")
    return runCatching {
        val request = Request.Builder().url(url).delete().build()
        releaseClient.newCall(request).execute().use { response -> response.isSuccessful }
    }.getOrDefault(false)
}
