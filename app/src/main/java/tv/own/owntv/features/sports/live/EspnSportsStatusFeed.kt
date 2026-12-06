package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** One HTTP answer (status, Retry-After seconds, body). */
data class EspnHttpResponse(val code: Int, val retryAfterSeconds: Long?, val body: String)

/** The only way the feed reaches the network (injectable; tests never use the network). */
fun interface EspnTransport {
    suspend fun get(url: String): EspnHttpResponse
}

/**
 * Device-side ESPN status feed: scores, game status / clock and schedules for this device's OWN display.
 *
 * Privacy and scope (by construction):
 *  - requests carry only the league and the dates ([EspnScoreboard.url]); the transport sets an honest
 *    app User-Agent and no other identifying header;
 *  - results live in memory only (this object and [withStatusOverlay]); nothing is persisted, uploaded
 *    to the GoatTV backend, shared with other devices or customers, or logged beyond counts;
 *  - [networkAllowed] is checked before every request; when false no request is made at all.
 *
 * Requests: one per league and ESPN (US/Eastern) day -- yesterday, today, tomorrow ([EspnScoreboard.daysFor]);
 * each day has its own adaptive interval, so only a day with a live game is polled at the live rate.
 *
 * Failure handling: per league-day, the last good answer is reused for its polling interval plus
 * [LAST_GOOD_MS]; a league-day is not re-requested within [MIN_INTERVAL_MS]; HTTP 429 backs off (Retry-After, at least [MIN_BACKOFF_MS]);
 * HTTP 401/403 stops ALL requests for the rest of the process (fail closed: backend-only data, no retry
 * from anywhere else). When every requested league fails with nothing cached, it throws, and the overlay
 * keeps showing backend data.
 */
class EspnSportsStatusFeed(
    private val transport: EspnTransport,
    private val networkAllowed: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Adaptive polling (production wiring passes [EspnPollingPolicy.intervalMs], [SportsFeedFocus] and a 6/min
     * [EspnRequestBudget]); the defaults keep the fixed [MIN_INTERVAL_MS] behaviour.
     */
    private val interval: (matches: List<NativeSportsMatch>?, inView: Boolean, now: Long) -> Long = { _, _, _ -> MIN_INTERVAL_MS },
    private val inView: () -> Set<String> = { emptySet() },
    private val visible: () -> Boolean = { true },
    private val budget: EspnRequestBudget = EspnRequestBudget.Unlimited,
) : SportsStatusFeed {
    private val mutex = Mutex()
    private class LeagueCache(val atMs: Long, val matches: List<NativeSportsMatch>)
    /** One cache entry / attempt time per league and ESPN day (yyyy-MM-dd, US/Eastern). */
    private data class Key(val league: String, val day: String)
    private val cache = HashMap<Key, LeagueCache>()
    private val lastAttemptMs = HashMap<Key, Long>()
    /** providerEventId → (content key, first time that content was seen): stable updatedAt per real change. */
    private val seen = LinkedHashMap<String, Pair<String, Long>>()
    private var backoffUntilMs = 0L

    /** True once ESPN refused this device (401/403): no further requests in this process. */
    @Volatile
    var refused: Boolean = false
        private set

    override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> = mutex.withLock {
        val now = clock()
        val wanted = leagueIds.filter { EspnScoreboard.pathFor(it) != null }.sorted()
        if (wanted.isEmpty()) return@withLock emptyList()
        if (!networkAllowed()) {
            // Switched off (remote kill switch / gate): no request, and no earlier ESPN data is served either.
            cache.clear()
            lastAttemptMs.clear()
            return@withLock emptyList()
        }
        // One request = one league x one ESPN day (ESPN rejects date ranges). Today first, then yesterday, tomorrow.
        val days = EspnScoreboard.daysFor(fromMs, toMs, now)
        if (days.isEmpty()) return@withLock emptyList() // window outside yesterday..tomorrow: nothing to ask
        prune(days.mapTo(HashSet()) { it.toString() })
        val focus = inView()
        val onScreen = visible() // Sports not on screen: serve what we have, ask nothing
        // The league being watched asks first, so it gets the budget when it is short; within a league, today first.
        val units = wanted.sortedBy { it !in focus }.flatMap { league -> days.map { league to it } }
        val byId = LinkedHashMap<String, Pair<Long, NativeSportsMatch>>()
        var anyUsable = false
        for ((league, day) in units) {
            val key = Key(league, day.toString())
            val inViewNow = league in focus
            val fresh = if (onScreen) fetchDay(key, league, day, inViewNow, now) else null
            val cached = cache[key]
            val usable = fresh ?: cached?.takeIf { now - it.atMs in 0..(interval(it.matches, inViewNow, now) + LAST_GOOD_MS) }?.matches
            if (usable != null) {
                anyUsable = true
                val at = if (fresh != null) now else cached!!.atMs
                // The same game on two ESPN days (rare: listed across midnight) is kept once: the newer answer wins.
                for (m in usable) if (m.startTimeMs in fromMs..toMs) {
                    val prev = byId[m.providerEventId]
                    if (prev == null || prev.first < at) byId[m.providerEventId] = at to m // tie: today (asked first) wins
                }
            }
        }
        if (!anyUsable) throw IOException("espn feed unavailable")
        byId.values.map { it.second }
    }

    /** Drops cached days that are no longer yesterday / today / tomorrow (day rollover at Eastern midnight). */
    private fun prune(currentDays: Set<String>) {
        cache.keys.retainAll { it.day in currentDays }
        lastAttemptMs.keys.retainAll { it.day in currentDays }
    }

    /** Fresh matches for one [league] and ESPN [day], or null (not requested now, refused, backing off, or failed). */
    private suspend fun fetchDay(key: Key, league: String, day: LocalDate, inView: Boolean, now: Long): List<NativeSportsMatch>? {
        if (refused || now < backoffUntilMs || !networkAllowed()) return null
        val last = lastAttemptMs[key]
        val due = maxOf(MIN_INTERVAL_MS, interval(cache[key]?.matches, inView, now))
        if (last != null && now - last in 0 until due) return null
        val path = EspnScoreboard.pathFor(league) ?: return null
        if (!budget.tryTake(now)) return null // every single day request counts against the device budget
        lastAttemptMs[key] = now
        val response = try {
            transport.get(EspnScoreboard.url(path, day))
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            return null
        }
        when {
            response.code == 401 || response.code == 403 -> {
                refused = true
                return null
            }
            response.code == 429 -> {
                backoffUntilMs = now + maxOf(MIN_BACKOFF_MS, (response.retryAfterSeconds ?: 0L) * 1000)
                return null
            }
            response.code !in 200..299 -> return null
        }
        val parsed = EspnScoreboard.parse(response.body, path, now).map { stableUpdatedAt(it) }
        cache[key] = LeagueCache(now, parsed)
        return parsed
    }

    private fun stableUpdatedAt(m: NativeSportsMatch): NativeSportsMatch {
        val key = listOf(m.state, m.detail, m.startTimeMs, m.home.score, m.away.score, m.home.displayName, m.away.displayName).joinToString("\u0001")
        val prev = seen[m.providerEventId]
        if (prev != null && prev.first == key) return m.copy(updatedAtMs = prev.second)
        seen[m.providerEventId] = key to m.updatedAtMs
        if (seen.size > MAX_SEEN) seen.keys.take(seen.size - MAX_SEEN).forEach(seen::remove)
        return m
    }

    companion object {
        const val MIN_INTERVAL_MS = 20_000L
        const val LAST_GOOD_MS = 10 * 60_000L
        const val MIN_BACKOFF_MS = 5 * 60_000L
        private const val MAX_SEEN = 5_000
    }
}

/**
 * OkHttp transport for [EspnSportsStatusFeed]. Derived from the app's shared client (TLS roots, the
 * user's own proxy / DNS settings) but with an explicit, honest User-Agent ([userAgent]), so the shared
 * client's player-style default is never used, no cookies, and short timeouts.
 */
class OkHttpEspnTransport(sharedClient: OkHttpClient, private val userAgent: String) : EspnTransport {
    private val http: OkHttpClient = sharedClient.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    internal fun request(url: String): Request = Request.Builder()
        .url(url)
        .header("User-Agent", userAgent)
        .header("Accept", "application/json")
        .get()
        .build()

    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()

    override suspend fun get(url: String): EspnHttpResponse = withContext(Dispatchers.IO) {
        val call = http.newCall(request(url))
        inFlight += call
        try {
            call.execute().use { r ->
                val body = if (r.isSuccessful) r.body.string() else ""
                EspnHttpResponse(r.code, r.header("Retry-After")?.trim()?.toLongOrNull(), body)
            }
        } finally {
            inFlight -= call
        }
    }

    /** Cancels every request in flight (the caller sees an IOException, treated as a failed league). */
    fun cancelAll() {
        inFlight.toList().forEach { it.cancel() }
    }

    internal val inFlightCount: Int get() = inFlight.size

    companion object {
        /** "<Brand>/<version> (Android; sports scores)": identifies the app, nothing about the user. */
        fun userAgent(brand: String, version: String): String = "$brand/$version (Android; sports scores)"
    }
}
