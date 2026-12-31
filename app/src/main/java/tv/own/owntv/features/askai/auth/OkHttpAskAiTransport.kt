package tv.own.owntv.features.askai.auth

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tv.own.owntv.core.diagnostics.SafeLog
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * HTTPS to the Ask AI service. [baseUrl] must be https (the service is not deployed yet; nothing constructs this in
 * any build until the owner approves the deployment). Response bodies are read up to 64 KiB and never logged.
 */
class OkHttpAskAiTransport(
    private val baseUrl: String,
    client: OkHttpClient,
) : AskAiTransport {
    init {
        // https only; plain http is accepted for this device's own loopback (an adb-reversed local test server).
        require(baseUrl.startsWith("https://") || LOOPBACK.matches(baseUrl)) { "Ask AI service must be https" }
    }

    // The shared client turns retryOnConnectionFailure off (stream sync owns its retries). Ask AI needs it on: between
    // the challenge and /v1/session the device generates a Keystore key (seconds on slow boxes), and a server, proxy
    // or router that closes the idle pooled connection in that gap made the session call fail at once as OFFLINE
    // ("unexpected end of stream", reproduced on Android 7.0 and 8.1). A re-sent call is still signed, its nonce and
    // challenge single-use; a spent challenge is already retried once with a fresh one by AskAiAuthClient.
    private val http = client.newBuilder()
        .retryOnConnectionFailure(true)
        .callTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    override suspend fun send(method: String, pathWithQuery: String, body: ByteArray?, headers: Map<String, String>): AskAiHttpResponse =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(baseUrl.trimEnd('/') + pathWithQuery)
                .method(method, body?.toRequestBody(JSON_TYPE))
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
            val max = maxBodyBytes(pathWithQuery)
            try {
                http.newCall(request).execute().use { r ->
                    val text = r.body?.source()?.let { src ->
                        src.request(max)
                        src.buffer.readUtf8(minOf(src.buffer.size, max))
                    }.orEmpty()
                    AskAiHttpResponse(r.code, text)
                }
            } catch (e: IOException) {
                // Only the method, the path without its query and the exception class: never the host, body or headers.
                SafeLog.w(TAG, "call failed $method ${pathWithQuery.substringBefore('?')} ${e.javaClass.simpleName}")
                throw e
            }
        }

    companion object {
        private const val TAG = "AskAiTransport"
        private val JSON_TYPE = "application/json".toMediaType()
        private val LOOPBACK = Regex("""^http://(127\.0\.0\.1|localhost):[0-9]{2,5}/?$""")
        private const val MAX_BODY_BYTES = 64L * 1024

        /**
         * Premium AI Voice returns the spoken reply as base64 WAV: about 0.8 MB at the 160-character limit
         * (~12 s, 24 kHz mono). The 64 KB cap cut it off on the onn, so every reply fell back to the standard voice.
         */
        private const val MAX_SPEECH_BODY_BYTES = 3L * 1024 * 1024

        /** How much of a reply is read: text replies stay small; only speech is large. */
        fun maxBodyBytes(pathWithQuery: String): Long =
            if (pathWithQuery.substringBefore('?') == RemoteAskAiEngine.PATH_SPEAK) MAX_SPEECH_BODY_BYTES else MAX_BODY_BYTES
    }
}

private val Context.askAiInstallStore: DataStore<Preferences> by preferencesDataStore(name = "askai_install")

/**
 * Ask AI's own random per-install id (128 bits). Deliberately separate from the metadata client id, so the two
 * services cannot link their records. Clearing the app's data creates a new one; the service caps that through its
 * per-subscription and per-network limits.
 */
class AskAiInstallId(private val context: Context) {
    private val key = stringPreferencesKey("install_id")
    private val mutex = Mutex()

    @Volatile
    private var cached: String? = null

    suspend fun get(): String = cached ?: mutex.withLock {
        cached ?: run {
            val stored = context.askAiInstallStore.data.first()[key]
            val id = stored?.takeIf { it.isNotBlank() } ?: run {
                val fresh = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
                context.askAiInstallStore.edit { if (it[key].isNullOrBlank()) it[key] = fresh }
                context.askAiInstallStore.data.first()[key] ?: fresh
            }
            cached = id
            id
        }
    }
}
