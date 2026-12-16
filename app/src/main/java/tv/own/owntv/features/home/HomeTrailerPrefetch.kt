package tv.own.owntv.features.home

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import tv.own.owntv.BuildConfig
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Trailer Stage 1: when a Home card's automatic preview may start, and how its trailer is looked up.
 *
 * Before, a row card waited 1.5 s doing nothing, then expanded, then looked its trailer up (a provider request on a
 * miss), and only then built the player — every step after the last. Now the lookup starts once focus has settled
 * and runs during the rest of the dwell, local caches answer before the provider is asked, and a resolved trailer
 * is remembered for a while. Nothing here may start a trailer the moment focus, the profile, its rules or the
 * screen's state no longer allow it: every result is checked again when it lands.
 */
internal object HomeTrailerTiming {
    /** Focus must rest this long before anything is looked up, so a D-pad sweep across a row asks for nothing. */
    const val FOCUS_SETTLE_MS = 250L

    /** A Top 10 / Recently Added card expands (and may then play) this long after focus lands, settle included. */
    const val ROW_DWELL_MS = 1_200L

    /** Keep Watching: the card expands after this… */
    const val KEEP_WATCHING_EXPAND_MS = 1_000L

    /** …and its preview is prepared this much later, once the card has widened: 1.5 s from focus in all. */
    const val KEEP_WATCHING_START_MS = 500L

    fun dwellMs(row: HomeRow): Long = if (row == HomeRow.HERO) KEEP_WATCHING_EXPAND_MS else ROW_DWELL_MS

    /**
     * The wait between a card expanding and its ExoPlayer preview being prepared. A trailer row has already
     * dwelt the full [ROW_DWELL_MS] and resolved its trailer before it expanded, so waiting again only delays it.
     */
    fun previewStartDelayMs(hero: HeroItem): Long = if (hero is HeroItem.TrailerHero) 0L else KEEP_WATCHING_START_MS
}

/** The dwell of one trailer-row card, separated from Compose so its timing and cancellation can be tested. */
internal object HomeTrailerDwell {

    /**
     * Waits [settleMs], starts [resolve] (unless focus already moved), waits out the rest of [dwellMs], expands the
     * card ([onExpand]) and returns the trailer once it has resolved — or null when focus moved on or [mayShow] says
     * the trailer may not appear any more. Cancelling the caller (a focus change) cancels the lookup with it, and so
     * its provider request ([tv.own.owntv.core.network.HttpClient] cancels the call). A lookup that fails is a null
     * trailer, never a crash of the screen.
     */
    suspend fun <T : Any> run(
        settleMs: Long,
        dwellMs: Long,
        stillFocused: () -> Boolean,
        mayShow: () -> Boolean,
        onExpand: () -> Unit,
        resolve: suspend () -> T?,
        trace: (String) -> Unit = {},
    ): T? = coroutineScope {
        delay(settleMs)
        if (!stillFocused()) return@coroutineScope null
        trace("focus_settled")
        val lookup = async {
            trace("lookup_started")
            try {
                resolve()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                trace("lookup_failed")
                null
            }.also { trace(if (it == null) "lookup_done result=none" else "lookup_done") }
        }
        delay((dwellMs - settleMs).coerceAtLeast(0L))
        if (!stillFocused()) {
            lookup.cancel()
            return@coroutineScope null
        }
        onExpand()
        val result = lookup.await()
        if (result != null && stillFocused() && mayShow()) result else null
    }
}

/**
 * Trailers resolved this session, so returning to a card does not read the database or ask the provider again.
 * Bounded ([capacity], least recently used dropped first) and short-lived: a provider's direct trailer link may be
 * signed and expire, so it is kept for minutes only. Keyed by profile, playlist, type and the title's provider id,
 * so the same id in another playlist or another profile is a different entry.
 */
internal class HomeTrailerCache(
    private val capacity: Int = CAPACITY,
    private val now: () -> Long = ::monotonicMs,
) {
    data class Key(val profileId: Long, val type: MediaType, val sourceId: Long, val title: String)

    /** What a title's preview plays: a YouTube id, a direct link, or nothing (artwork only). */
    data class Source(val youtubeId: String?, val streamUrl: String?, val durationSecs: Int?)

    private class Entry(val source: Source, val expiresAt: Long)

    private val entries = object : LinkedHashMap<Key, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>?): Boolean = size > capacity
    }

    @Synchronized fun get(key: Key): Source? {
        val entry = entries[key] ?: return null
        if (now() >= entry.expiresAt) {
            entries.remove(key)
            return null
        }
        return entry.source
    }

    @Synchronized fun put(key: Key, source: Source) {
        entries[key] = Entry(source, now() + ttlMs(source))
    }

    @Synchronized fun clear() = entries.clear()

    @Synchronized fun size(): Int = entries.size

    companion object {
        const val CAPACITY = 64
        const val YOUTUBE_TTL_MS = 30L * 60_000
        const val DIRECT_TTL_MS = 5L * 60_000
        const val NONE_TTL_MS = 10L * 60_000

        fun ttlMs(source: Source): Long = when {
            source.youtubeId != null -> YOUTUBE_TTL_MS
            source.streamUrl != null -> DIRECT_TTL_MS
            else -> NONE_TTL_MS
        }
    }
}

/**
 * Looks a title's trailer up: this session's [cache], then the provider info already stored, then the TMDB data
 * already stored, and only when none of them has a trailer, the provider — once per title per session
 * ([HomeProviderLookups]), and not again for [FAILURE_BACKOFF_MS] after a request that failed (a cancelled one
 * may be retried at once). A provider trailer wins over a TMDB one when both are stored.
 *
 * Nothing unauthorized, cancelled or begun under another profile is returned or remembered: the rules are read
 * before and after the lookup, and the profile epoch must not have moved.
 */
internal class HomeTrailerResolver(
    private val cache: HomeTrailerCache = HomeTrailerCache(),
    private val lookups: HomeProviderLookups = HomeProviderLookups(),
    private val now: () -> Long = ::monotonicMs,
) {
    data class Title(val key: HomeTrailerCache.Key, val lookupKey: String)

    data class Provider(val trailer: String?, val durationSecs: Int?)

    /** [answered]: the provider replied (a failed or refused request is not an answer). */
    data class Fetch(val provider: Provider?, val answered: Boolean)

    /** What the lookup reads. Everything but [fetchProvider] is local. */
    interface Reads {
        /** The active profile may still see this title (its hidden, Kids and playlist rules, read now). */
        suspend fun allowed(): Boolean
        suspend fun cachedProvider(): Provider?
        /** A trailer from stored TMDB data, never from the network. */
        suspend fun cachedTmdbTrailer(): String?
        suspend fun fetchProvider(): Fetch
        /** [tv.own.owntv.core.profiles.ProfileTransitions.epoch]: moves on every profile change. */
        fun epoch(): Int
    }

    private val failedAt = HashMap<String, Long>()

    /** A profile switch or a rule change: forget every resolved trailer and failure. */
    fun clear() {
        cache.clear()
        synchronized(failedAt) { failedAt.clear() }
    }

    suspend fun resolve(title: Title, reads: Reads, trace: (String) -> Unit = {}): HomeTrailerCache.Source? {
        val epoch = reads.epoch()
        if (!reads.allowed()) return null
        cache.get(title.key)?.let {
            trace("trailer_source=session_cache")
            return it
        }
        var provider = reads.cachedProvider()
        var url = provider?.trailer.nonBlank()
        var from = "provider_cache"
        if (url == null) {
            url = reads.cachedTmdbTrailer().nonBlank()
            from = "tmdb_cache"
        }
        // Whether "no trailer" is a settled answer worth remembering: not while another dwell is asking, nor after
        // a request that failed.
        var settled = true
        if (url == null) {
            from = "provider_request"
            if (!recentlyFailed(title.lookupKey) && lookups.begin(title.lookupKey)) {
                var answered = false
                try {
                    val fetch = reads.fetchProvider()
                    answered = fetch.answered
                    fetch.provider?.let { provider = it }
                    url = provider?.trailer.nonBlank()
                } finally {
                    lookups.finish(title.lookupKey, answered)
                }
                if (!answered) {
                    markFailed(title.lookupKey)
                    settled = false
                }
            } else {
                settled = lookups.isAnswered(title.lookupKey)
                from = "provider_skipped"
            }
        }
        val youtubeId = url?.let(::youtubeIdOf)
        val source = HomeTrailerCache.Source(
            youtubeId = youtubeId,
            streamUrl = if (youtubeId == null) url else null,
            durationSecs = provider?.durationSecs,
        )
        // Checked again: the lookup may have taken seconds, during which the profile or its rules could change.
        if (reads.epoch() != epoch || !reads.allowed()) return null
        if (settled || url != null) cache.put(title.key, source)
        trace("trailer_source=$from")
        return source
    }

    private fun recentlyFailed(key: String): Boolean = synchronized(failedAt) {
        val at = failedAt[key] ?: return false
        if (now() - at < FAILURE_BACKOFF_MS) return true
        failedAt.remove(key)
        false
    }

    private fun markFailed(key: String) = synchronized(failedAt) { failedAt[key] = now() }

    companion object {
        /** After a failed provider request, the same title is not asked again for this long while browsing. */
        const val FAILURE_BACKOFF_MS = 30_000L

        private val LENIENT_YOUTUBE =
            Regex("""(?:youtube\.com/(?:watch\?(?:.*&)?v=|embed/|shorts/)|youtu\.be/)([A-Za-z0-9_-]{11})""")

        /** The YouTube video id in a trailer field (a bare id, a watch/embed/shorts URL or a youtu.be link), or null. */
        fun youtubeIdOf(url: String): String? {
            if (url.length == 11 && !url.contains("/") && !url.contains(".")) return url
            // java.net.URI is stricter than the android.net.Uri this used to use: a link it rejects is still read
            // when it plainly is a YouTube one, rather than being handed to ExoPlayer as a direct stream.
            val uri = runCatching { java.net.URI(url.trim()) }.getOrNull()
                ?: return LENIENT_YOUTUBE.find(url)?.groupValues?.get(1)
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.path.orEmpty()
            val segments = path.split('/').filter { it.isNotEmpty() }
            val id = when {
                host.contains("youtube.com") -> queryParam(uri.rawQuery, "v")
                    ?: when {
                        path.startsWith("/embed/") -> path.substringAfter("/embed/")
                        path.startsWith("/shorts/") -> path.substringAfter("/shorts/")
                        else -> segments.lastOrNull()
                    }
                host.contains("youtu.be") -> segments.firstOrNull()
                else -> url.takeIf { it.length == 11 && !it.contains("/") }
            }
            return id?.substringBefore('/')?.takeIf { it.isNotBlank() }
        }

        private fun queryParam(rawQuery: String?, name: String): String? =
            rawQuery?.split('&')?.firstNotNullOfOrNull { part ->
                val k = part.substringBefore('=')
                if (k == name) java.net.URLDecoder.decode(part.substringAfter('=', ""), "UTF-8").takeIf { it.isNotEmpty() } else null
            }
    }
}

/**
 * Debug-only timing of the Home trailer start (logcat tag [TAG]): each event is stamped with the milliseconds since
 * focus reached the card. Only event names, row names and the trailer kind are logged: never titles or URLs.
 */
internal object HomeTrailerTrace {
    const val TAG = "HomeTrailerTiming"

    @Volatile private var token = 0L
    @Volatile private var focusAt = 0L

    fun focus(row: String) {
        if (!BuildConfig.DEBUG) return
        token++
        focusAt = monotonicMs()
        log("focus_received row=$row")
    }

    fun event(name: String) {
        if (!BuildConfig.DEBUG) return
        log(name)
    }

    private fun log(what: String) {
        runCatching { SafeLog.d(TAG, "t=$token +${monotonicMs() - focusAt}ms $what") }
    }
}

private fun String?.nonBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L
