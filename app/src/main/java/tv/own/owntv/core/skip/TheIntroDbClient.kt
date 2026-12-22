package tv.own.owntv.core.skip

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * P2-A: TheIntroDB's API (`api.theintrodb.org/v4`), called straight from this device. Hand-ported from upstream
 * OwnTV_Core 283e783b without the personal API key (GoatTV asks keyless only).
 *
 * The service's API is meant for client-side use, so this never goes through a GoatTV server. Only a TMDB id,
 * season, episode and the playing file's length leave the device: no account, profile, provider or stream detail.
 * Logs carry the HTTP status at most, never the URL.
 */
class TheIntroDbClient(
    private val http: OkHttpClient,
    private val baseUrl: String = BASE,
) {
    sealed interface Lookup {
        data class Found(val segments: List<RawSkipSegment>) : Lookup
        /** The service knows the title but has no times for this film or episode yet. */
        data object NotFound : Lookup
        /** The service does not list the title at all. */
        data object Unlisted : Lookup
        /** Over the limit: ask again no earlier than [untilMs]. */
        data class Limited(val untilMs: Long) : Lookup
        data object Failed : Lookup
    }

    /** [tmdbId] is the film's, or the show's for an episode; season and episode are in TMDB's numbering. */
    suspend fun media(
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        durationMs: Long?,
        nowMs: Long = System.currentTimeMillis(),
    ): Lookup = withContext(Dispatchers.IO) {
        val url = buildString {
            append(baseUrl).append("/media?tmdb_id=").append(tmdbId)
            if (season != null && episode != null) append("&season=").append(season).append("&episode=").append(episode)
            if (durationMs != null && durationMs > 0) append("&duration_ms=").append(durationMs)
        }
        try {
            val request = Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            http.newCall(request).execute().use { response ->
                when {
                    response.code == 404 ->
                        if (runCatching { JSONObject(response.body.string()).optString("code") }.getOrNull() == "media_not_found") Lookup.Unlisted
                        else Lookup.NotFound
                    response.code == 429 -> Lookup.Limited(nowMs + retryAfterMs(response))
                    !response.isSuccessful -> {
                        SafeLog.w(TAG, "lookup answered HTTP ${response.code}")
                        Lookup.Failed
                    }
                    else -> {
                        val segments = SkipSegments.parse(response.body.string())
                        if (segments.isEmpty()) Lookup.NotFound else Lookup.Found(segments)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // The exception's class only: an OkHttp message can carry the host and path.
            SafeLog.w(TAG, "lookup failed: ${e.javaClass.simpleName}")
            Lookup.Failed
        }
    }

    /** How long a 429 asks us to wait: the longest window the headers name, at least a minute. */
    private fun retryAfterMs(response: Response): Long {
        val seconds = listOfNotNull(
            response.header("Retry-After")?.toLongOrNull(),
            response.header("X-RateLimit-Reset")?.toLongOrNull(),
            response.header("X-UsageLimit-Reset")?.toLongOrNull(),
            response.header("X-UsageLimit-SpecificMedia-Reset")?.toLongOrNull(),
        ).maxOrNull() ?: 0L
        return maxOf(seconds * 1000, MIN_BACKOFF_MS)
    }

    companion object {
        private const val TAG = "TheIntroDB"
        const val BASE = "https://api.theintrodb.org/v4"
        /** The service asks clients to name the app in the User-Agent. */
        private const val USER_AGENT = "GoatTV"
        const val MIN_BACKOFF_MS = 60_000L
    }
}
