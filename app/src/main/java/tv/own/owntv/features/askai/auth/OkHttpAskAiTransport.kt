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

    private val http = client.newBuilder()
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
            http.newCall(request).execute().use { r ->
                val text = r.body?.source()?.let { src ->
                    src.request(MAX_BODY_BYTES)
                    src.buffer.readUtf8(minOf(src.buffer.size, MAX_BODY_BYTES))
                }.orEmpty()
                AskAiHttpResponse(r.code, text)
            }
        }

    private companion object {
        val JSON_TYPE = "application/json".toMediaType()
        val LOOPBACK = Regex("""^http://(127\.0\.0\.1|localhost):[0-9]{2,5}/?$""")
        const val MAX_BODY_BYTES = 64L * 1024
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
