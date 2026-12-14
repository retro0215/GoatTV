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
 *  - results live in memory (this object and [withStatusOverlay]), plus -- only when [persist] allows it (a build
 *    gate that is off in every build until ESPN caching is authorized, the grant's cacheEnabled and a valid grant) --
 *    a minimal copy on this device ([SportsScoreCache]); nothing is uploaded to the GoatTV backend, shared with other
 *    devices or customers, or logged beyond counts;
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
    /** Told whenever a league's [SportsFeedLeagueStatus] changes (empty map: no device feed now). */
    private val onLeagueStatus: (Map<String, SportsFeedLeagueStatus>) -> Unit = {},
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
    /** The persistent cache may be read and written now (build gate AND [SportsFeedConfig.cacheEnabled] AND a grant). */
    private val persist: () -> Boolean = { false },
    private val scoreCache: SportsScoreCache = SportsScoreCache.None,
    /** Where the persistent cache file is read and written. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** How long the current authorization lasts: the scheduler wakes when it ends, to drop what it holds at once. */
    private val authorizedForMs: () -> Long = { Long.MAX_VALUE },
) : SportsStatusFeed {
    private val mutex = Mutex()
    init {
        // A viewer-requested summary that held the scoreboard back is done: pick the next league-day now.
        if (scheduled) access.onInteractiveDone = { wakeSignal.trySend(Unit) }
    }
    /** [restored]: read back from the persistent cache, not asked in this process yet. */
    private class LeagueCache(val atMs: Long, val matches: List<NativeSportsMatch>, val restored: Boolean = false)
    /** One cache entry / attempt time per league and ESPN day (yyyy-MM-dd, US/Eastern). */
    private data class Key(val league: String, val day: String)
    private val cache = HashMap<Key, LeagueCache>()
    private val lastAttemptMs = HashMap<Key, Long>()
    /** League-days with a request on the wire (scheduled mode): never asked twice at once. */
    private val inFlight = HashSet<Key>()
    /** providerEventId → (content key, first time that content was seen): stable updatedAt per real change. */
    private val seen = LinkedHashMap<String, Pair<String, Long>>()
    /**
     * League → ESPN days of its listed events (UFC cards), from its latest answer that had an event calendar
     * ([EspnScoreboard.eventDaysOf]): such a sparse league is asked for exactly the days that hold its events ([leagueDays]).
     */
    private val eventDays = HashMap<String, List<LocalDate>>()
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
    /** The persistent cache was read back since the in-memory answers were last dropped. */
    private var restoredFromDisk = false
    /** New answers not yet written to the persistent cache, and when it was last written (writes are throttled). */
    private var unsaved = false
    private var lastSaveMs = Long.MIN_VALUE
    /** The per-league status last told to [onLeagueStatus]. */
    private var lastStatus: Map<String, SportsFeedLeagueStatus> = emptyMap()

    override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> = mutex.withLock {
        val now = clock()
        val cfg = config()
        // A league disabled by the remote settings is never asked (and nothing earlier of it is served).
        val wanted = leagueIds.filter { EspnScoreboard.pathFor(it) != null && cfg.allows(it) }.sorted()
        if (wanted.isEmpty()) return@withLock emptyList()
        if (!networkAllowed()) {
            // Switched off (remote kill switch / gate): no request, and no earlier ESPN data is served either.
            dropAll()
            publishStatus(now)
            return@withLock emptyList()
        }
        // One request = one league x one ESPN day (ESPN rejects date ranges). Today first, then yesterday, tomorrow.
        val days = EspnScoreboard.daysFor(fromMs, toMs, now)
        if (days.isEmpty()) return@withLock emptyList() // window outside yesterday..tomorrow: nothing to ask
        prune(currentDays(wanted, days, fromMs, toMs, now))
        restorePersisted(now, days.mapTo(HashSet()) { it.toString() }, cfg)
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
        val units = units(wanted, days, isActive, cfg, now, focus, fromMs, toMs).sortedWith(order(focus, isActive, cfg, now))
        val byId = LinkedHashMap<String, Pair<Long, NativeSportsMatch>>()
        var anyUsable = false
        for (u in units) {
            val inViewNow = u.league in focus
            val fresh = if (onScreen && !scheduled) fetchDay(u.key, u.league, u.day, inViewNow, isActive(u.league), now) else null
            val cached = cache[u.key]
            val usable = fresh ?: cached?.takeIf { usable(it, inViewNow, now, cfg) }?.matches
            if (usable != null) {
                anyUsable = true
                val at = if (fresh != null) now else cached!!.atMs
                // The same game on two ESPN days (rare: listed across midnight) is kept once: the newer answer wins.
                for (m in usable) if (m.startTimeMs in fromMs..toMs && showable(m, now, cfg)) {
                    val prev = byId[m.providerEventId]
                    if (prev == null || prev.first < at) byId[m.providerEventId] = at to m // tie: today (asked first) wins
                }
            }
        }
        // Initial population: an active league-day never asked yet (and nothing stopping us from asking).
        onPopulating(!access.blocked(now) && units.any { isActive(it.league) && it.key !in lastAttemptMs })
        publishStatus(now)
        if (!anyUsable) throw IOException("espn feed unavailable")
        byId.values.map { it.second }
    }

    /** A stored answer still worth showing: a fresh one within its interval + [LAST_GOOD_MS]; a restored one by age. */
    private fun usable(c: LeagueCache, inView: Boolean, now: Long, cfg: SportsFeedConfig): Boolean =
        if (c.restored) now - c.atMs in 0..cfg.cacheMaxAgeMs
        else now - c.atMs in 0..(interval(c.matches, inView, now) + LAST_GOOD_MS)

    /** A restored live score older than [SportsFeedConfig.cacheLiveMaxAgeMs] is not shown (it waits for a fresh one). */
    private fun showable(m: NativeSportsMatch, now: Long, cfg: SportsFeedConfig): Boolean {
        val at = m.cachedAtMs ?: return true
        val live = m.state == NativeMatchState.IN || m.state == NativeMatchState.DELAYED
        return !live || now - at in 0..cfg.cacheLiveMaxAgeMs
    }

    private class DayUnit(val league: String, val day: LocalDate, val rank: Int, val today: Boolean) {
        val key = Key(league, day.toString())
    }

    /**
     * The days asked for a league that lists its events (UFC cards, [eventDays]): today (the calendar and a same-day
     * card), every listed event day before today still inside the window (a card's finals stay start + 31 h: the window
     * reaches back that far), and the next [UPCOMING_EVENT_DAYS] listed days ahead within the window (upcoming cards).
     * Null for any other league ([EspnScoreboard.daysFor] applies).
     */
    private fun leagueDays(league: String, fromMs: Long, toMs: Long, now: Long): List<LocalDate>? {
        val listed = eventDays[league] ?: return null
        val today = EspnScoreboard.espnDay(now)
        val inWindow = listed.filter { it != today && EspnScoreboard.overlaps(it, fromMs, toMs) }
        val before = inWindow.filter { it.isBefore(today) }.sortedDescending()
        val ahead = inWindow.filter { it.isAfter(today) }.sorted().take(UPCOMING_EVENT_DAYS)
        return listOf(today) + before + ahead
    }

    /** Every day kept in memory now: the common days plus the event days of listing leagues. */
    private fun currentDays(leagues: List<String>, days: List<LocalDate>, fromMs: Long, toMs: Long, now: Long): Set<String> {
        val out = days.mapTo(HashSet()) { it.toString() }
        for (league in leagues) leagueDays(league, fromMs, toMs, now)?.forEach { out += it.toString() }
        return out
    }

    /** Every league-day the screen needs, per [SportsFeedConfig] (today always; other days and inactive leagues if included). */
    private fun units(
        leagues: List<String>, days: List<LocalDate>, isActive: (String) -> Boolean, cfg: SportsFeedConfig, now: Long, focus: Set<String> = emptySet(),
        fromMs: Long = Long.MIN_VALUE, toMs: Long = Long.MAX_VALUE,
    ): List<DayUnit> {
        val today = EspnScoreboard.espnDay(now)
        return leagues.filter { cfg.includeInactive || isActive(it) }.flatMap { league ->
            // UFC 4.6.x fix (owner 14 Dec 2026): a card league is asked for the days that hold its cards, whatever today
            // lists, so a Saturday card's finals stay for their full keep and upcoming cards show. Extra days come after
            // the common ones (lowest priority: day before yesterday class 5, others 3 / 4 like yesterday / tomorrow).
            leagueDays(league, fromMs, toMs, now)?.let { listed ->
                return@flatMap listed.mapIndexedNotNull { i, day ->
                    if ((day.isBefore(today) && !cfg.includeYesterday) || (day.isAfter(today) && !cfg.includeTomorrow)) null
                    else DayUnit(league, day, days.indexOf(day).takeIf { it >= 0 } ?: (days.size + i), day == today)
                }
            }
            // Soccer competitions and UFC (ESPN parity, owner 14 Dec 2026; up to 40+ leagues): only today, unless the league
            // is active (backend games), on screen, or today's answer listed games. Keeps the shared budget for the rest.
            val wide = !extraLeague(league) || isActive(league) || league in focus ||
                cache[Key(league, today.toString())]?.matches?.isNotEmpty() == true
            days.mapIndexedNotNull { rank, day ->
                if (day != today && !wide) null
                else if ((day.isBefore(today) && !cfg.includeYesterday) || (day.isAfter(today) && !cfg.includeTomorrow)) null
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
            { if (it.key !in lastAttemptMs && (it.league in live || restoredHot(it.key, now))) 0 else 1 },
            { lastAttemptMs[it.key] ?: Long.MIN_VALUE },
            { if (it.league in focus) 0 else 1 },
            { leagueRank(it.league) },
            { it.rank },
            // Same class, same day: a league the backend has games for, then one this device last saw games in (the
            // persistent cache), then the usual US order, so an off-season league never delays an in-season one.
            { if (isActive(it.league)) 0 else 1 },
            { if (knownGames(it.league)) 0 else 1 },
            { US_ORDER.indexOf(it.league).let { i -> if (i < 0) US_ORDER.size else i } },
            { lastByLeague[it.league] ?: Long.MIN_VALUE },
            { it.league },
        )
    }

    /**
     * Priority classes (lower first). 4.6.5 (owner 14 Dec 2026): today's games of the major US leagues first, then their
     * recent completed games, then everything else, whether or not the backend lists games for a league (its ingest
     * may be down: "inactive" must not mean "last" for a first answer).
     * 0 a today never asked: every US team league, plus any league on screen, looking live on the backend, or holding
     *   a live / starting-soon game in the persistent cache (those lead the class);
     * 1 a re-poll of a day with a live / starting-soon game;
     * 2 a US league's yesterday never asked (recent finals), and a re-poll of an active league's today;
     * 3 a US league's tomorrow never asked;
     * 4 any other day never asked (soccer, UFC and other competitions: their today first by day rank);
     * 5 re-polls of other days;
     * 6 re-polls of inactive leagues (off season: hourly discovery) and the day before yesterday (completed games only).
     * With [SportsFeedConfig.todayFirst] off, days are not told apart (every never-asked US day is class 0).
     * Starvation guard: a league-day in classes 2 to 5 overdue by [STARVE_MS] or more joins class 1, so no league waits
     * more than a few minutes (the longest-waiting goes first within a class). Only the order changes: which league-
     * days are asked and how often ([dueMs], the shared budget) is the same as before.
     */
    private fun priority(u: DayUnit, active: Boolean, focus: Set<String>, cfg: SportsFeedConfig, now: Long): Int {
        // A day read back from disk is not a live re-poll yet: it is asked like a day never asked (today first).
        val cached = cache[u.key]?.takeIf { !it.restored }?.matches
        val today = u.today || !cfg.todayFirst
        val last = lastAttemptMs[u.key]
        val espnToday = EspnScoreboard.espnDay(now)
        val us = !extraLeague(u.league)
        val base = when {
            cached != null && cached.any { hot(it, now) } -> 1
            // The day before yesterday holds only completed games kept on screen: lowest priority, never starved up.
            u.day.isBefore(espnToday.minusDays(1)) -> return 6
            last == null && today && (us || u.league in focus || u.league in liveHint() || restoredHot(u.key, now)) -> 0
            last == null && us && u.day.isBefore(espnToday) -> 2
            last == null && us -> 3
            last == null -> 4
            !active -> return 6
            today && !(extraLeague(u.league) && u.league !in focus) -> 2
            else -> 5
        }
        if (base <= 1) return base
        val dueAt = if (last == null) demandSinceMs else last + dueMs(u.key, u.league in focus, active, now)
        return if (now - dueAt >= STARVE_MS) 1 else base
    }

    /** A day read back from the persistent cache that holds a live / starting-soon game (cold start: asked first). */
    private fun restoredHot(key: Key, now: Long): Boolean =
        cache[key]?.takeIf { it.restored }?.matches?.any { hot(it, now) } == true

    /** This device holds an answer with games for [league] (fresh or from the persistent cache). */
    private fun knownGames(league: String): Boolean = cache.any { (k, c) -> k.league == league && c.matches.isNotEmpty() }

    /** Leagues beyond the 7 US team leagues (soccer, UFC): asked more sparingly ([units]). */
    private fun extraLeague(league: String): Boolean = NativeLeagueMap.isSoccer(league) || league == "ufc"

    private fun hot(m: NativeSportsMatch, now: Long): Boolean =
        m.state == NativeMatchState.IN || m.state == NativeMatchState.DELAYED ||
            (m.state == NativeMatchState.PRE && m.startTimeMs - now <= SOON_MS && now - m.startTimeMs < HOT_MAX_AGE_MS)

    /** Drops cached days that are no longer yesterday / today / tomorrow (day rollover at Eastern midnight). */
    private fun prune(currentDays: Set<String>) {
        cache.keys.retainAll { it.day in currentDays }
        lastAttemptMs.keys.retainAll { it.day in currentDays }
    }

    /** Forgets every answer in memory (grant gone, or refused). The persistent copy has its own rules. */
    private fun dropAll() {
        cache.clear()
        eventDays.clear()
        SportsDeviceLeagueLogos.clear() // refused / grant gone: no more ESPN league images either
        lastAttemptMs.clear()
        restoredFromDisk = false
        unsaved = false
        if (lastStatus.isNotEmpty()) { lastStatus = emptyMap(); onLeagueStatus(lastStatus) }
    }

    /** Tells [onLeagueStatus] the current per-league status when it changed. Caller holds [mutex]. */
    private fun publishStatus(now: Long) {
        val status = leagueStatus(now)
        if (status != lastStatus) { lastStatus = status; onLeagueStatus(status) }
    }

    /**
     * [SportsFeedLeagueStatus] per demanded league, over exactly the league-days the scheduler asks ([units]). Empty
     * without a grant (the backend alone decides the wording then). Caller holds [mutex].
     */
    private fun leagueStatus(now: Long): Map<String, SportsFeedLeagueStatus> {
        val d = demand ?: return emptyMap()
        // No grant, or fixture mode (GoatTV Test: the live feed is paused and replaced): the backend decides alone.
        if (!networkAllowed() || paused()) return emptyMap()
        val cfg = config()
        val leagues = d.leagues.filter { cfg.allows(it) }
        if (access.refused) return leagues.associateWith { SportsFeedLeagueStatus.FAILED }
        val days = EspnScoreboard.daysFor(d.fromMs, d.toMs, now)
        if (days.isEmpty()) return emptyMap()
        val activeLeagues = active()
        val isActive = { league: String -> activeLeagues == null || league in activeLeagues }
        val focus = inView()
        val out = HashMap<String, SportsFeedLeagueStatus>()
        for ((league, units) in units(leagues, days, isActive, cfg, now, focus, d.fromMs, d.toMs).groupBy { it.league }) {
            var loading = false
            var failed = false
            var stale = false
            for (u in units) {
                val c = cache[u.key]
                when {
                    // No answer: waiting for (or on) its first request, or the last request failed.
                    c == null -> if (u.key in inFlight || u.key !in lastAttemptMs) loading = true else failed = true
                    now - c.atMs > interval(c.matches, league in focus, now) + LAST_GOOD_MS -> stale = true
                }
            }
            out[league] = when {
                loading -> SportsFeedLeagueStatus.LOADING
                failed -> SportsFeedLeagueStatus.FAILED
                stale -> SportsFeedLeagueStatus.STALE
                else -> SportsFeedLeagueStatus.ANSWERED
            }
        }
        return out
    }

    /**
     * Reads the persistent cache back once (per in-memory reset), only when [persist] allows it. Days outside the
     * current yesterday..tomorrow or older than [SportsFeedConfig.cacheMaxAgeMs] are skipped. A league-day whose games
     * are all finished counts as asked at its fetch time, so it is asked again at its quiet interval (final-score
     * correction check); anything else is asked as soon as the budget allows.
     */
    private suspend fun restorePersisted(now: Long, currentDays: Set<String>, cfg: SportsFeedConfig) {
        if (restoredFromDisk || !persist()) return
        restoredFromDisk = true
        val days = withContext(io) { scoreCache.load() }
        for (d in days) {
            val key = Key(d.league, d.day)
            if (d.day !in currentDays || !cfg.allows(d.league) || now - d.atMs !in 0..cfg.cacheMaxAgeMs) {
                // Expired or no longer needed: the next write leaves it out (the file never keeps dead days for long).
                unsaved = true
                continue
            }
            if (cache.containsKey(key)) continue
            val matches = d.matches.map { if (it.cachedAtMs == null) it.copy(cachedAtMs = d.atMs) else it }
            cache[key] = LeagueCache(d.atMs, matches, restored = true)
            if (matches.isNotEmpty() && matches.all { done(it) }) lastAttemptMs.putIfAbsent(key, d.atMs)
        }
        if (cache.values.any { it.restored }) _revision.value++
    }

    private fun done(m: NativeSportsMatch) =
        m.state == NativeMatchState.POST || m.state == NativeMatchState.CANCELED || m.state == NativeMatchState.POSTPONED

    /** What to write: fresh (not restored-only) days within retention. Caller holds [mutex]. */
    private fun snapshot(now: Long): List<SportsScoreCacheDay> {
        val maxAge = config().cacheMaxAgeMs
        return cache.entries.filter { (_, c) -> now - c.atMs in 0..maxAge }
            // Fight cards are not written: the cache keeps team games only (a card read back would have no bouts).
            .map { (k, c) -> SportsScoreCacheDay(k.league, k.day, c.atMs, c.matches.filter { it.fight == null }) }
    }

    /**
     * A day holding a live / starting-soon game is re-polled at the live pace even in a league with no backend games
     * ("inactive"): games the device feed found on its own must still go LIVE -> FINAL on time when their row is not
     * on screen (4.6.x, onn 14 Dec 2026: a live NCAAB game waited five minutes, and would have waited the hour).
     */
    private fun dueMs(key: Key, inView: Boolean, active: Boolean, now: Long): Long {
        val matches = cache[key]?.matches
        val hotDay = matches?.any { hot(it, now) } == true
        // A league-day with no answer yet (its first request failed) is retried at the no-data pace even off season,
        // so a row is not left "unavailable" for an hour; once answered, an inactive league is asked hourly again.
        val inactiveWait = if (active || inView || hotDay || matches == null) 0L else config().inactiveMs
        return maxOf(MIN_INTERVAL_MS, interval(matches, inView, now), inactiveWait)
    }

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
        if (access.refused) withContext(io) { scoreCache.clear() } // nothing device-derived stays on disk
        if (response.code !in 200..299) { SportsTiming.scoreboard(league, key.day, response.code, -1); return null }
        val board = EspnScoreboard.parseBoard(response.body, path, now)
        board.eventDays?.let { eventDays[league] = it }
        val parsed = board.matches.map { stableUpdatedAt(it) }
        cache[key] = LeagueCache(now, parsed)
        SportsTiming.scoreboard(league, key.day, response.code, parsed.size, board.eventDays, path.sportPath.startsWith("mma/"))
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
            try {
                coroutineScope {
                    while (true) {
                        when (val pick = mutex.withLock { pick(clock()) }) {
                            is Pick.Go -> launch { fetchScheduled(pick) }
                            is Pick.Wait -> {
                                // Never sleep past the end of the authorization (a lapse is handled at once).
                                val left = authorizedForMs()
                                val ms = if (left in 1 until pick.ms) left + 1 else pick.ms
                                withTimeoutOrNull(ms) { wakeSignal.receive() }
                            }
                        }
                    }
                }
            } finally {
                // Sports left the screen: the answers not yet written go to the persistent cache (if it is allowed).
                withContext(NonCancellable) { saveIfDue(force = true) }
            }
        }
    }

    /** Writes the persistent cache when allowed, at most every [SAVE_EVERY_MS] unless [force]d. */
    private suspend fun saveIfDue(force: Boolean) {
        val now = clock()
        val days = mutex.withLock {
            if (!unsaved || !persist() || (!force && now - lastSaveMs in 0 until SAVE_EVERY_MS)) return
            unsaved = false
            lastSaveMs = now
            snapshot(now)
        }
        withContext(io) { scoreCache.save(days) }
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
            val board = if (response != null && response.code in 200..299) {
                runCatching { EspnScoreboard.parseBoard(response.body, pick.path, done) }.getOrNull()
            } else null
            val parsed = board?.matches
            var clearDisk = false
            mutex.withLock {
                if (response != null) access.onStatus(response.code, response.retryAfterSeconds, done, MIN_BACKOFF_MS)
                when {
                    // ESPN refused this device: nothing device-derived is kept, in memory or on disk.
                    access.refused -> { dropAll(); clearDisk = true; _revision.value++ }
                    parsed != null && networkAllowed() -> {
                        board?.eventDays?.let { eventDays[pick.unit.league] = it }
                        cache[pick.unit.key] = LeagueCache(done, parsed.map { stableUpdatedAt(it) })
                        unsaved = true
                        _revision.value++
                    }
                }
                handled = true
            }
            SportsTiming.scoreboard(pick.unit.league, pick.unit.key.day, response?.code, parsed?.size ?: -1, board?.eventDays, pick.path.sportPath.startsWith("mma/"))
            if (clearDisk) withContext(NonCancellable + io) { scoreCache.clear() } else saveIfDue(force = false)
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
        if (!networkAllowed() && cache.isNotEmpty()) {
            // The grant ended without a backend answer (lapsed, backend unreachable): nothing ESPN-derived stays in
            // memory, and the screen is told at once so it drops what it shows (fail closed).
            dropAll()
            _revision.value++
        }
        publishStatus(now)
        if (paused() || !visible() || !networkAllowed()) return Pick.Wait(IDLE_WAIT_MS)
        val d = demand ?: return Pick.Wait(IDLE_WAIT_MS)
        if (access.refused) return Pick.Wait(MAX_WAIT_MS)
        if (access.blocked(now)) return Pick.Wait((access.backoffUntilMs - now).coerceIn(IDLE_WAIT_MS, MAX_WAIT_MS))
        if (inFlight.size >= MAX_IN_FLIGHT) return Pick.Wait(MAX_WAIT_MS) // an answer wakes us
        val days = EspnScoreboard.daysFor(d.fromMs, d.toMs, now)
        if (days.isEmpty()) return Pick.Wait(MAX_WAIT_MS)
        prune(currentDays(d.leagues, days, d.fromMs, d.toMs, now))
        val focus = inView()
        val activeLeagues = active()
        val isActive = { league: String -> activeLeagues == null || league in activeLeagues }
        val cfg = config()
        val all = units(d.leagues.filter { cfg.allows(it) }, days, isActive, cfg, now, focus, d.fromMs, d.toMs)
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
        // Game Stats priority: while a viewer-requested summary waits for a token the scoreboard takes none (it is woken
        // when the summary is done). Otherwise, once today's active leagues are in, one token always stays in the bucket
        // for a summary, so Game stats open at once; the sustained rate is unchanged (the reserve only lowers the burst
        // the scoreboard itself can spend). While today is still loading nothing is held back.
        val todayPending = all.any { isActive(it.league) && it.today && it.key !in lastAttemptMs }
        val keep = access.scoreboardKeep(now, loading = todayPending, reserve = EspnAccess.INTERACTIVE_RESERVE)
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
        /** Upcoming event days asked ahead for a league that lists its events (UFC: the next two cards). */
        const val UPCOMING_EVENT_DAYS = 2
        /** A league-day overdue this long is promoted next to live re-polls (no starvation). */
        const val STARVE_MS = 2 * 60_000L
        private const val SOON_MS = 30 * 60_000L
        private const val HOT_MAX_AGE_MS = 8 * 3_600_000L
        private const val MAX_SEEN = 5_000
        private const val IDLE_WAIT_MS = 1_000L
        private const val MIN_WAIT_MS = 250L
        private const val TOKEN_RETRY_MS = 10_000L
        private const val MAX_WAIT_MS = 30_000L
        /** The persistent cache is written at most once a minute while Sports is open (and once when it closes). */
        const val SAVE_EVERY_MS = 60_000L
        /** Tie-break among US team leagues of the same class and day (season-agnostic popularity order). */
        val US_ORDER: List<String> = listOf("nfl", "nba", "nhl", "ncaab", "ncaaf", "mlb", "wnba")
    }
}

/**
 * OkHttp transport for [EspnSportsStatusFeed]. Derived from the app's shared client (TLS roots, the
 * user's own proxy / DNS settings) but with an explicit, honest User-Agent ([userAgent]), so the shared
 * client's player-style default is never used, no cookies, and short timeouts.
 *
 * The single choke point of every device ESPN request (scoreboards and Game Center summaries share this one
 * transport): [allowed] (production: [SportsFeedFlags.network], i.e. build gate AND a currently valid backend grant
 * for this brand) is checked immediately before each call is created. When it is false no call is made at all; the
 * caller sees an [IOException] (a failed request), so callers that already checked keep working unchanged and a
 * grant that lapsed in between cannot leak a request (fail closed).
 */
class OkHttpEspnTransport(
    sharedClient: OkHttpClient,
    private val userAgent: String,
    private val allowed: () -> Boolean,
) : EspnTransport {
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
        if (!allowed()) throw IOException("device feed not granted") // no call is created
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
