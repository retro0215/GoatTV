package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
 * Two modes. [scheduled] (production): [matches] only reads what is stored and records what the screen needs;
 * [runScheduler] (running while Sports is on screen, off the main thread) asks the most important due league-day
 * each time the shared budget has a token ([order]), at most [MAX_IN_FLIGHT] at once and never the same league-day
 * twice, stores every successful answer on its own and announces it through [revision], so it reaches the screen
 * at once instead of at the next backend refresh. Otherwise (fixture mode, tests) [matches] asks whatever is due
 * itself, as before.
 *
 * Failure handling: per league-day, the last good answer is reused for its polling interval plus
 * [LAST_GOOD_MS]; a league-day is not re-requested within [MIN_INTERVAL_MS]; HTTP 429 backs off (Retry-After, at least [MIN_BACKOFF_MS]);
 * HTTP 401/403 stops ALL requests for the rest of the process and drops every stored answer (fail closed:
 * backend-only data, no retry from anywhere else). When every requested league fails with nothing cached, it
 * throws, and the overlay keeps showing backend data.
 */
class EspnSportsStatusFeed(
    private val transport: EspnTransport,
    private val networkAllowed: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Adaptive polling (production wiring passes [EspnPollingPolicy.intervalMs] with the grant's [SportsFeedConfig],
     * [SportsFeedFocus] and a 6/min [EspnRequestBudget]); the defaults keep the fixed [MIN_INTERVAL_MS] behaviour.
     */
    private val interval: (matches: List<NativeSportsMatch>?, inView: Boolean, now: Long) -> Long = { _, _, _ -> MIN_INTERVAL_MS },
    private val inView: () -> Set<String> = { emptySet() },
    private val visible: () -> Boolean = { true },
    private val budget: EspnRequestBudget = EspnRequestBudget.Unlimited,
    /**
     * Leagues with backend games in the loaded window (null = unknown: every league counts as active). An inactive
     * league (off season) is asked last and at most every [SportsFeedConfig.inactiveMs] (new-game discovery only).
     */
    private val active: () -> Set<String>? = { null },
    /** Told after every refresh whether an active league-day has never been asked yet (initial population). */
    private val onPopulating: (Boolean) -> Unit = {},
    /** Shared with Game Center summaries: budget, refusal and back-off (default: this feed's own, over [budget]). */
    private val access: EspnAccess = EspnAccess(budget),
    /** Scheduling settings (the grant's, validated; [SportsFeedConfig.DEFAULT] otherwise). */
    private val config: () -> SportsFeedConfig = { SportsFeedConfig.DEFAULT },
    /** Production: requests come only from [runScheduler]; [matches] never waits on the network. */
    private val scheduled: Boolean = false,
    /** No scheduled request while true (GoatTV Test fixture mode replaces this feed). */
    private val paused: () -> Boolean = { false },
    /** Leagues whose backend games look live now: their today is asked first while the feed fills. */
    private val liveHint: () -> Set<String> = { emptySet() },
    /** Where the scheduler runs and parses (never the main thread; tests pass a virtual-time dispatcher). */
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SportsStatusFeed {
    private val mutex = Mutex()
    private class LeagueCache(val atMs: Long, val matches: List<NativeSportsMatch>)
    /** One cache entry / attempt time per league and ESPN day (yyyy-MM-dd, US/Eastern). */
    private data class Key(val league: String, val day: String)
    private val cache = HashMap<Key, LeagueCache>()
    private val lastAttemptMs = HashMap<Key, Long>()
    /** League-days with a request on the wire (scheduled mode): never asked twice at once. */
    private val inFlight = HashSet<Key>()
    /** providerEventId → (content key, first time that content was seen): stable updatedAt per real change. */
    private val seen = LinkedHashMap<String, Pair<String, Long>>()
    /** True once ESPN refused this device (401/403): no further requests in this process (shared with summaries). */
    val refused: Boolean get() = access.refused

    /** What the screen last asked for: the scheduler works on exactly these leagues and window. */
    private class Demand(val leagues: List<String>, val fromMs: Long, val toMs: Long)
    @Volatile private var demand: Demand? = null
    private val _revision = MutableStateFlow(0L)
    override val revision: StateFlow<Long>? = if (scheduled) _revision.asStateFlow() else null
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    /** When the screen first asked for the current leagues: a league-day never asked is overdue from then. */
    private var demandSinceMs = 0L

    override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> = mutex.withLock {
        val now = clock()
        val cfg = config()
        // A league disabled by the remote settings is never asked (and nothing earlier of it is served).
        val wanted = leagueIds.filter { EspnScoreboard.pathFor(it) != null && cfg.allows(it) }.sorted()
        if (wanted.isEmpty()) return@withLock emptyList()
        if (!networkAllowed()) {
            // Switched off (remote kill switch / gate): no request, and no earlier ESPN data is served either.
            dropAll()
            return@withLock emptyList()
        }
        // One request = one league x one ESPN day (ESPN rejects date ranges). Today first, then yesterday, tomorrow.
        val days = EspnScoreboard.daysFor(fromMs, toMs, now)
        if (days.isEmpty()) return@withLock emptyList() // window outside yesterday..tomorrow: nothing to ask
        prune(days.mapTo(HashSet()) { it.toString() })
        val previous = demand
        demand = Demand(wanted, fromMs, toMs)
        if (previous == null || previous.leagues != wanted) {
            demandSinceMs = now
            wakeSignal.trySend(Unit)
        }
        val focus = inView()
        val activeLeagues = active()
        val isActive = { league: String -> activeLeagues == null || league in activeLeagues }
        val onScreen = visible() // Sports not on screen: serve what we have, ask nothing
        // Request order when the budget is short (it is shared by every league-day): see [order].
        val units = units(wanted, days, isActive, cfg, now).sortedWith(order(focus, isActive, cfg, now))
        val byId = LinkedHashMap<String, Pair<Long, NativeSportsMatch>>()
        var anyUsable = false
        for (u in units) {
            val inViewNow = u.league in focus
            val fresh = if (onScreen && !scheduled) fetchDay(u.key, u.league, u.day, inViewNow, isActive(u.league), now) else null
            val cached = cache[u.key]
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
        // Initial population: an active league-day never asked yet (and nothing stopping us from asking).
        onPopulating(!access.blocked(now) && units.any { isActive(it.league) && it.key !in lastAttemptMs })
        if (!anyUsable) throw IOException("espn feed unavailable")
        byId.values.map { it.second }
    }

    private class DayUnit(val league: String, val day: LocalDate, val rank: Int, val today: Boolean) {
        val key = Key(league, day.toString())
    }

    /** Every league-day the screen needs, per [SportsFeedConfig] (today always; other days and inactive leagues if included). */
    private fun units(leagues: List<String>, days: List<LocalDate>, isActive: (String) -> Boolean, cfg: SportsFeedConfig, now: Long): List<DayUnit> {
        val today = EspnScoreboard.espnDay(now)
        return leagues.filter { cfg.includeInactive || isActive(it) }.flatMap { league ->
            days.mapIndexedNotNull { rank, day ->
                if ((day.isBefore(today) && !cfg.includeYesterday) || (day.isAfter(today) && !cfg.includeTomorrow)) null
                else DayUnit(league, day, rank, day == today)
            }
        }
    }

    /**
     * Request order. First by [priority] class; within a class: leagues whose backend games look live first (first
     * load), then the longest-waiting league-day (so a fast-polled league cannot crowd out the others), then the
     * league on screen (it only breaks ties), the remote league priority, today / yesterday / tomorrow, and round
     * robin between leagues.
     */
    private fun order(focus: Set<String>, isActive: (String) -> Boolean, cfg: SportsFeedConfig, now: Long): Comparator<DayUnit> {
        val live = liveHint()
        val leagueRank = { league: String -> cfg.leaguePriority.indexOf(league).let { if (it < 0) Int.MAX_VALUE else it } }
        val lastByLeague = HashMap<String, Long>()
        for ((k, t) in lastAttemptMs) lastByLeague[k.league] = maxOf(lastByLeague[k.league] ?: Long.MIN_VALUE, t)
        return compareBy<DayUnit>(
            { priority(it, isActive(it.league), focus, cfg, now) },
            { if (it.key !in lastAttemptMs && it.league in live) 0 else 1 },
            { lastAttemptMs[it.key] ?: Long.MIN_VALUE },
            { if (it.league in focus) 0 else 1 },
            { leagueRank(it.league) },
            { it.rank },
            { lastByLeague[it.league] ?: Long.MIN_VALUE },
            { it.league },
        )
    }

    /**
     * Priority classes (lower first; the league on screen never changes a class):
     * 0 an active league's today never asked yet (initial loading: every league gets today first, the ones that
     *   look live leading); 1 a re-poll of a day with a live / starting-soon game; 2 a re-poll of an active league's
     *   today; 3 an active league's other day never asked; 4 re-polls of other days; 5 inactive leagues (off season:
     *   new-game discovery only). With [SportsFeedConfig.todayFirst] off, days are not told apart (0/3 and 2/4 merge).
     * Starvation guard: a league-day overdue by [STARVE_MS] or more joins class 1, so under heavy live load it is
     * still asked within a few minutes (the longest-waiting goes first within a class).
     */
    private fun priority(u: DayUnit, active: Boolean, focus: Set<String>, cfg: SportsFeedConfig, now: Long): Int {
        val cached = cache[u.key]?.matches
        val today = u.today || !cfg.todayFirst
        val last = lastAttemptMs[u.key]
        val base = when {
            cached != null && cached.any { hot(it, now) } -> 1
            !active -> 5
            today && last == null -> 0
            today -> 2
            last == null -> 3
            else -> 4
        }
        if (base <= 1 || base == 5) return base
        val dueAt = if (last == null) demandSinceMs else last + dueMs(u.key, u.league in focus, active, now)
        return if (now - dueAt >= STARVE_MS) 1 else base
    }

    private fun hot(m: NativeSportsMatch, now: Long): Boolean =
        m.state == NativeMatchState.IN || m.state == NativeMatchState.DELAYED ||
            (m.state == NativeMatchState.PRE && m.startTimeMs - now <= SOON_MS && now - m.startTimeMs < HOT_MAX_AGE_MS)

    /** Drops cached days that are no longer yesterday / today / tomorrow (day rollover at Eastern midnight). */
    private fun prune(currentDays: Set<String>) {
        cache.keys.retainAll { it.day in currentDays }
        lastAttemptMs.keys.retainAll { it.day in currentDays }
    }

    /** Forgets every answer (grant gone, or refused). */
    private fun dropAll() {
        cache.clear()
        lastAttemptMs.clear()
    }

    private fun dueMs(key: Key, inView: Boolean, active: Boolean, now: Long): Long =
        maxOf(MIN_INTERVAL_MS, interval(cache[key]?.matches, inView, now), if (active || inView) 0L else config().inactiveMs)

    /** Fresh matches for one [league] and ESPN [day], or null (not requested now, refused, backing off, or failed). */
    private suspend fun fetchDay(key: Key, league: String, day: LocalDate, inView: Boolean, active: Boolean, now: Long): List<NativeSportsMatch>? {
        if (access.blocked(now) || !networkAllowed()) return null
        val last = lastAttemptMs[key]
        if (last != null && now - last in 0 until dueMs(key, inView, active, now)) return null
        val path = EspnScoreboard.pathFor(league) ?: return null
        // Every single day request counts against the shared device budget (one token left for an open Game Center).
        if (!access.budget.tryTake(now, keep = access.scoreboardKeep(now))) return null
        lastAttemptMs[key] = now
        val response = try {
            transport.get(EspnScoreboard.url(path, day))
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            SportsTiming.scoreboard(league, key.day, null, -1)
            return null
        }
        access.onStatus(response.code, response.retryAfterSeconds, now, MIN_BACKOFF_MS)
        if (response.code !in 200..299) { SportsTiming.scoreboard(league, key.day, response.code, -1); return null }
        val parsed = EspnScoreboard.parse(response.body, path, now).map { stableUpdatedAt(it) }
        cache[key] = LeagueCache(now, parsed)
        SportsTiming.scoreboard(league, key.day, response.code, parsed.size)
        return parsed
    }

    // ---- scheduler (production) ----

    /**
     * Runs until cancelled (Sports leaves the screen): picks, asks and stores, off the main thread. Returns at once
     * for an unscheduled feed. Answers still on the wire when it is cancelled are discarded, and their league-days
     * are asked again next time.
     */
    override suspend fun runScheduler() {
        if (!scheduled) return
        withContext(dispatcher) {
            coroutineScope {
                while (true) {
                    when (val pick = mutex.withLock { pick(clock()) }) {
                        is Pick.Go -> launch { fetchScheduled(pick) }
                        is Pick.Wait -> withTimeoutOrNull(pick.ms) { wakeSignal.receive() }
                    }
                }
            }
        }
    }

    /** Wakes the scheduler early (the league on screen changed, an answer arrived, the demand changed). */
    fun wake() {
        wakeSignal.trySend(Unit)
    }

    private sealed interface Pick {
        data class Wait(val ms: Long) : Pick
        class Go(val unit: DayUnit, val path: EspnScoreboard.LeaguePath, val at: Long) : Pick
    }

    /** One request: asks, parses (off the lock), stores and announces; wakes the scheduler for the next one. */
    private suspend fun fetchScheduled(pick: Pick.Go) {
        var handled = false
        try {
            val response = try {
                transport.get(EspnScoreboard.url(pick.path, pick.unit.day))
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                null
            }
            val done = clock()
            val parsed = if (response != null && response.code in 200..299) {
                runCatching { EspnScoreboard.parse(response.body, pick.path, done) }.getOrNull()
            } else null
            mutex.withLock {
                if (response != null) access.onStatus(response.code, response.retryAfterSeconds, done, MIN_BACKOFF_MS)
                when {
                    access.refused -> { dropAll(); _revision.value++ } // nothing device-derived is kept
                    parsed != null && networkAllowed() -> {
                        cache[pick.unit.key] = LeagueCache(done, parsed.map { stableUpdatedAt(it) })
                        _revision.value++
                    }
                }
                handled = true
            }
            SportsTiming.scoreboard(pick.unit.league, pick.unit.key.day, response?.code, parsed?.size ?: -1)
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    inFlight -= pick.unit.key
                    // Cancelled before the answer was handled (Sports left): ask it again next time.
                    if (!handled && lastAttemptMs[pick.unit.key] == pick.at) lastAttemptMs.remove(pick.unit.key)
                }
            }
            wakeSignal.trySend(Unit)
        }
    }

    private fun pick(now: Long): Pick {
        if (paused() || !visible() || !networkAllowed()) return Pick.Wait(IDLE_WAIT_MS)
        val d = demand ?: return Pick.Wait(IDLE_WAIT_MS)
        if (access.refused) return Pick.Wait(MAX_WAIT_MS)
        if (access.blocked(now)) return Pick.Wait((access.backoffUntilMs - now).coerceIn(IDLE_WAIT_MS, MAX_WAIT_MS))
        if (inFlight.size >= MAX_IN_FLIGHT) return Pick.Wait(MAX_WAIT_MS) // an answer wakes us
        val days = EspnScoreboard.daysFor(d.fromMs, d.toMs, now)
        if (days.isEmpty()) return Pick.Wait(MAX_WAIT_MS)
        prune(days.mapTo(HashSet()) { it.toString() })
        val focus = inView()
        val activeLeagues = active()
        val isActive = { league: String -> activeLeagues == null || league in activeLeagues }
        val cfg = config()
        val all = units(d.leagues.filter { cfg.allows(it) }, days, isActive, cfg, now)
        var nextDue = Long.MAX_VALUE
        val due = all.filter { u ->
            if (u.key in inFlight) return@filter false
            val last = lastAttemptMs[u.key] ?: return@filter true
            val at = last + dueMs(u.key, u.league in focus, isActive(u.league), now)
            if (now >= at || now < last) true else { nextDue = minOf(nextDue, at - now); false }
        }
        onPopulating(all.any { isActive(it.league) && it.key !in lastAttemptMs })
        val best = due.minWithOrNull(order(focus, isActive, cfg, now))
            ?: return Pick.Wait(nextDue.coerceIn(IDLE_WAIT_MS, MAX_WAIT_MS))
        val path = EspnScoreboard.pathFor(best.league) ?: return Pick.Wait(IDLE_WAIT_MS)
        // While today's active leagues are still loading, the preview pane's Game Center gets no reserved token;
        // after that, an open Game Center keeps one (its statistics stay on demand and timely).
        val todayPending = all.any { isActive(it.league) && it.today && it.key !in lastAttemptMs }
        val keep = if (todayPending) 0 else access.scoreboardKeep(now)
        if (!access.budget.tryTake(now, keep)) {
            val ms = access.budget.millisUntilToken(now, keep)
            return Pick.Wait(if (ms == Long.MAX_VALUE) TOKEN_RETRY_MS else ms.coerceIn(MIN_WAIT_MS, TOKEN_RETRY_MS))
        }
        lastAttemptMs[best.key] = now
        inFlight += best.key
        return Pick.Go(best, path, now)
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
        /** A league with no backend games in the window: discovery only, once an hour. */
        const val INACTIVE_INTERVAL_MS = 60 * 60_000L
        /** At most this many scoreboard requests on the wire at once (the budget still decides how many in total). */
        const val MAX_IN_FLIGHT = 2
        /** A league-day overdue this long is promoted next to live re-polls (no starvation). */
        const val STARVE_MS = 2 * 60_000L
        private const val SOON_MS = 30 * 60_000L
        private const val HOT_MAX_AGE_MS = 8 * 3_600_000L
        private const val MAX_SEEN = 5_000
        private const val IDLE_WAIT_MS = 1_000L
        private const val MIN_WAIT_MS = 250L
        private const val TOKEN_RETRY_MS = 10_000L
        private const val MAX_WAIT_MS = 30_000L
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
