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
 * Soccer look-ahead (SOC-LOOKAHEAD-001, 4.6.6): a soccer competition's ESPN answer carries its match-day calendar
 * ([EspnScoreboard.matchDaysOf]); the next [SportsFeedConfig.lookAheadMatchDays] match days within
 * [SportsFeedConfig.lookAheadDays] after today are asked too ([lookAheadDays]), in the lowest priority class, never
 * taking the last spare token of the shared budget, at [SportsFeedConfig.lookAheadMs] (in view:
 * [SportsFeedConfig.lookAheadInViewMs]). Their answers stay usable for [SportsFeedConfig.cacheMaxAgeMs] (fixtures change
 * rarely; stale-while-revalidate) and are persisted like any other day. A failed look-ahead request never drops what is
 * cached and never stops today's / live requests: 429 backs off the look-ahead only (Retry-After, at least
 * [MIN_BACKOFF_MS]); 401/403 stops the look-ahead for the rest of the process (a refusal of today's requests still
 * stops everything, as before); 400/404 for an unverified code ([NativeLeagueMap.UNVERIFIED]) stops that league.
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
    /** League → ESPN match days of a soccer competition's day calendar, from its latest answer that had one. */
    private val matchDays = HashMap<String, List<LocalDate>>()
    /** Unverified leagues ESPN does not know (HTTP 400 / 404) → until when they are not asked. */
    private val unsupportedUntil = HashMap<String, Long>()
    /** Look-ahead requests only: 429 back-off end, and a 401/403 answer to one (no look-ahead for this process). */
    private var lookAheadBackoffUntilMs = 0L
    private var lookAheadRefused = false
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
    /** The last request was a live league on screen, taken before the usual order ([pick]). */
    private var lastWasLiveInView = false
    /** The persistent cache was read back since the in-memory answers were last dropped. */
    private var restoredFromDisk = false
    /** New answers not yet written to the persistent cache, and when it was last written (writes are throttled). */
    private var unsaved = false
    private var lastSaveMs = Long.MIN_VALUE
    /**
     * 4.6.7 background initialization: the first fill is not finished yet (an active league-day, or a soccer competition's
     * next match day, never asked). Updated by the scheduler; true until it has looked.
     */
    @Volatile var fillPending: Boolean = true
        private set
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
        prune(currentDays(wanted, days, fromMs, toMs, now, cfg))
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
            val fresh = if (onScreen && !scheduled) fetchDay(u.key, u.league, u.day, inViewNow, isActive(u.league), now, u.lookAhead) else null
            val cached = cache[u.key]
            val usable = fresh ?: cached?.takeIf { usable(it, inViewNow, now, cfg, u.lookAhead) }?.matches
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
        onPopulating(!access.blocked(now) && units.any { !it.lookAhead && isActive(it.league) && it.key !in lastAttemptMs })
        publishStatus(now)
        if (!anyUsable) throw IOException("espn feed unavailable")
        byId.values.map { it.second }
    }

    /**
     * A stored answer still worth showing: a fresh one within its interval + [LAST_GOOD_MS]; a restored one, and any
     * look-ahead day (upcoming fixtures, re-asked only hourly), by age.
     */
    private fun usable(c: LeagueCache, inView: Boolean, now: Long, cfg: SportsFeedConfig, lookAhead: Boolean = false): Boolean =
        if (c.restored || lookAhead) now - c.atMs in 0..cfg.cacheMaxAgeMs
        else now - c.atMs in 0..(interval(c.matches, inView, now) + LAST_GOOD_MS)

    /** A restored live score older than [SportsFeedConfig.cacheLiveMaxAgeMs] is not shown (it waits for a fresh one). */
    private fun showable(m: NativeSportsMatch, now: Long, cfg: SportsFeedConfig): Boolean {
        val at = m.cachedAtMs ?: return true
        val live = m.state == NativeMatchState.IN || m.state == NativeMatchState.DELAYED
        return !live || now - at in 0..cfg.cacheLiveMaxAgeMs
    }

    /** [lookAhead]: an upcoming soccer match day beyond the common days ([lookAheadDays]). */
    /** [firstAhead]: the competition's next look-ahead match day (4.6.7: an upcoming fixture, asked before history). */
    private class DayUnit(
        val league: String, val day: LocalDate, val rank: Int, val today: Boolean, val lookAhead: Boolean = false, val firstAhead: Boolean = false,
    ) {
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

    /**
     * SOC-LOOKAHEAD-001: the next [SportsFeedConfig.lookAheadMatchDays] match days of soccer competition [league] after
     * today and at most [SportsFeedConfig.lookAheadDays] ahead, inside the window. Before the competition's calendar is
     * known (cold start) the days with games read back from the persistent cache stand in for it, so stored fixtures show
     * at once (stale-while-revalidate). Empty for other leagues, when switched off, or for a league ESPN does not know.
     */
    private fun lookAheadDays(league: String, fromMs: Long, toMs: Long, now: Long, cfg: SportsFeedConfig): List<LocalDate> {
        if (!cfg.lookAheadOn || !NativeLeagueMap.isSoccer(league)) return emptyList()
        val today = EspnScoreboard.espnDay(now)
        val last = today.plusDays(cfg.lookAheadDays.toLong())
        val listed = matchDays[league] ?: cache.entries.filter { (k, c) -> k.league == league && c.matches.isNotEmpty() }
            .mapNotNull { (k, _) -> runCatching { LocalDate.parse(k.day) }.getOrNull() }
        return listed.filter { it.isAfter(today) && !it.isAfter(last) && EspnScoreboard.overlaps(it, fromMs, toMs) }
            .sorted().distinct().take(cfg.lookAheadMatchDays)
    }

    /** A persisted soccer day that may be read back as a look-ahead day (after today, within the horizon). */
    private fun lookAheadRestorable(league: String, day: String, now: Long, cfg: SportsFeedConfig): Boolean {
        if (!cfg.lookAheadOn || !NativeLeagueMap.isSoccer(league)) return false
        val d = runCatching { LocalDate.parse(day) }.getOrNull() ?: return false
        val today = EspnScoreboard.espnDay(now)
        return d.isAfter(today) && !d.isAfter(today.plusDays(cfg.lookAheadDays.toLong()))
    }

    /** An unverified league ESPN answered 400 / 404 for: not asked until its time is up. */
    private fun unsupported(league: String, now: Long): Boolean = unsupportedUntil[league]?.let { now < it } == true

    /** Look-ahead requests are held back (their own 429 back-off, or a 401/403 answer to one). */
    private fun lookAheadBlocked(now: Long): Boolean = lookAheadRefused || now < lookAheadBackoffUntilMs

    /** Every day kept in memory now: the common days plus the event days of listing leagues and look-ahead days. */
    private fun currentDays(leagues: List<String>, days: List<LocalDate>, fromMs: Long, toMs: Long, now: Long, cfg: SportsFeedConfig): Set<String> {
        val out = days.mapTo(HashSet()) { it.toString() }
        for (league in leagues) {
            leagueDays(league, fromMs, toMs, now)?.forEach { out += it.toString() }
            lookAheadDays(league, fromMs, toMs, now, cfg).forEach { out += it.toString() }
        }
        return out
    }

    /** Every league-day the screen needs, per [SportsFeedConfig] (today always; other days and inactive leagues if included). */
    private fun units(
        leagues: List<String>, days: List<LocalDate>, isActive: (String) -> Boolean, cfg: SportsFeedConfig, now: Long, focus: Set<String> = emptySet(),
        fromMs: Long = Long.MIN_VALUE, toMs: Long = Long.MAX_VALUE,
    ): List<DayUnit> {
        val today = EspnScoreboard.espnDay(now)
        return leagues.filter { (cfg.includeInactive || isActive(it)) && !unsupported(it, now) }.flatMap { league ->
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
            val common = days.mapIndexedNotNull { rank, day ->
                if (day != today && !wide) null
                else if ((day.isBefore(today) && !cfg.includeYesterday) || (day.isAfter(today) && !cfg.includeTomorrow)) null
                else DayUnit(league, day, rank, day == today)
            }
            // SOC-LOOKAHEAD-001: upcoming match days of a soccer competition, whatever the backend lists (lowest priority).
            val ahead = lookAheadDays(league, fromMs, toMs, now, cfg).filter { d -> common.none { it.day == d } }
                .mapIndexed { i, d -> DayUnit(league, d, days.size + LOOKAHEAD_RANK + i, false, lookAhead = true, firstAhead = i == 0) }
            common + ahead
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
        val espnToday = EspnScoreboard.espnDay(now)
        return compareBy<DayUnit>(
            { priority(it, isActive(it.league), focus, cfg, now) },
            { if (it.key !in lastAttemptMs && (it.league in live || restoredHot(it.key, now))) 0 else 1 },
            { lastAttemptMs[it.key] ?: Long.MIN_VALUE },
            { if (it.league in focus) 0 else 1 },
            { leagueRank(it.league) },
            // 4.6.7: upcoming fixtures before historical results (today / tomorrow / next match day before yesterday).
            { if (it.day.isBefore(espnToday)) 1 else 0 },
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
     * Priority classes (lower first). 4.6.5 (owner 14 Dec 2026): today's games of the major US leagues first, whether
     * or not the backend lists games for a league (its ingest may be down: "inactive" must not mean "last" for a first
     * answer). 4.6.7 (owner 18 Dec 2026): upcoming fixtures before historical results.
     * 0 a today never asked: every US team league, plus any league on screen, looking live on the backend, or holding
     *   a live / starting-soon game in the persistent cache (those lead the class);
     * 1 a re-poll of a day with a live / starting-soon game;
     * 2 a re-poll of an active league's today; the next look-ahead match day of the soccer competition on screen;
     * 3 upcoming days never asked: a US league's tomorrow, any other league's today, and each soccer competition's next
     *   look-ahead match day (SOC-LOOKAHEAD-001);
     * 4 any other day never asked: every yesterday (recent finals), and other leagues' tomorrow;
     * 5 re-polls of other days;
     * 6 re-polls of inactive leagues (off season: hourly discovery) and the day before yesterday (completed games only).
     * 7 the later soccer look-ahead days, and every look-ahead re-ask: only when nothing else is due, never starved up.
     * With [SportsFeedConfig.todayFirst] off, days are not told apart (every never-asked US day is class 0).
     * Starvation guard: a league-day in classes 2 to 5 overdue by [STARVE_MS] or more joins class 1, so no league waits
     * more than a few minutes (the longest-waiting goes first within a class; upcoming days before past ones). Only the
     * order changes: which league-days are asked and how often ([dueMs], the shared budget) is the same as before.
     */
    private fun priority(u: DayUnit, active: Boolean, focus: Set<String>, cfg: SportsFeedConfig, now: Long): Int {
        val last = lastAttemptMs[u.key]
        if (u.lookAhead && (!u.firstAhead || last != null)) return LOOKAHEAD_CLASS
        val base = if (u.lookAhead) {
            if (u.league in focus) 2 else 3
        } else {
            // A day read back from disk is not a live re-poll yet: it is asked like a day never asked (today first).
            val cached = cache[u.key]?.takeIf { !it.restored }?.matches
            val today = u.today || !cfg.todayFirst
            val espnToday = EspnScoreboard.espnDay(now)
            val us = !extraLeague(u.league)
            when {
                cached != null && cached.any { hot(it, now) } -> 1
                // The day before yesterday holds only completed games kept on screen: lowest priority, never starved up.
                u.day.isBefore(espnToday.minusDays(1)) -> return 6
                last == null && today && (us || u.league in focus || u.league in liveHint() || restoredHot(u.key, now)) -> 0
                last == null && us && u.day.isAfter(espnToday) -> 3
                last == null && u.today -> 3
                last == null -> 4
                !active -> return 6
                today && !(extraLeague(u.league) && u.league !in focus) -> 2
                else -> 5
            }
        }
        if (base <= 1) return base
        val dueAt = if (last == null) demandSinceMs else last + dueMs(u.key, u.league in focus, active, now, u.lookAhead)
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
        matchDays.clear()
        SportsDeviceLeagueLogos.clear() // refused / grant gone: no more ESPN league images either
        lastAttemptMs.clear()
        restoredFromDisk = false
        unsaved = false
        fillPending = true // everything is asked again once allowed (4.6.7: the background fill is not done)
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
        // Look-ahead days are extra (upcoming fixtures): the row wording follows the days the screen needs.
        for ((league, units) in units(leagues, days, isActive, cfg, now, focus, d.fromMs, d.toMs).filter { !it.lookAhead }.groupBy { it.league }) {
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
     * are all finished, or that is still fresh (4.6.7), counts as asked at its fetch time, so it is asked again at its
     * own interval; anything else is asked as soon as the budget allows.
     */
    private suspend fun restorePersisted(now: Long, currentDays: Set<String>, cfg: SportsFeedConfig) {
        if (restoredFromDisk || !persist()) return
        restoredFromDisk = true
        val days = withContext(io) { scoreCache.load() }
        for (d in days) {
            val key = Key(d.league, d.day)
            val needed = d.day in currentDays || lookAheadRestorable(d.league, d.day, now, cfg)
            if (!needed || !cfg.allows(d.league) || now - d.atMs !in 0..cfg.cacheMaxAgeMs) {
                // Expired or no longer needed: the next write leaves it out (the file never keeps dead days for long).
                unsaved = true
                continue
            }
            if (cache.containsKey(key)) continue
            val matches = d.matches.map { if (it.cachedAtMs == null) it.copy(cachedAtMs = d.atMs) else it }
            cache[key] = LeagueCache(d.atMs, matches, restored = true)
            // 4.6.7: a day read back while still fresh (younger than its own polling interval: e.g. a day of later games
            // 30 min, a look-ahead match day 1 h) counts as asked at its fetch time, so it is asked again only when due,
            // not at once. A day with a live / starting-soon game is due within minutes anyway (its live pace).
            val fresh = now - d.atMs < dueMs(key, inView = false, active = true, now = now, lookAhead = d.day !in currentDays)
            if (fresh || (matches.isNotEmpty() && matches.all { done(it) })) lastAttemptMs.putIfAbsent(key, d.atMs)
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
    private fun dueMs(key: Key, inView: Boolean, active: Boolean, now: Long, lookAhead: Boolean = false): Long {
        val matches = cache[key]?.matches
        if (lookAhead) {
            // Upcoming fixtures: hourly (in view: every 15 min); a day never answered is retried every 10 min.
            val cfg = config()
            return if (matches == null) LOOKAHEAD_RETRY_MS else if (inView) cfg.lookAheadInViewMs else cfg.lookAheadMs
        }
        val hotDay = matches?.any { hot(it, now) } == true
        // A league-day with no answer yet (its first request failed) is retried at the no-data pace even off season,
        // so a row is not left "unavailable" for an hour; once answered, an inactive league is asked hourly again.
        val inactiveWait = if (active || inView || hotDay || matches == null) 0L else config().inactiveMs
        return maxOf(MIN_INTERVAL_MS, interval(matches, inView, now), inactiveWait)
    }

    /** Fresh matches for one [league] and ESPN [day], or null (not requested now, refused, backing off, or failed). */
    private suspend fun fetchDay(
        key: Key, league: String, day: LocalDate, inView: Boolean, active: Boolean, now: Long, lookAhead: Boolean = false,
    ): List<NativeSportsMatch>? {
        if (access.blocked(now) || !networkAllowed()) return null
        if (lookAhead && lookAheadBlocked(now)) return null
        val last = lastAttemptMs[key]
        if (last != null && now - last in 0 until dueMs(key, inView, active, now, lookAhead)) return null
        val path = EspnScoreboard.pathFor(league) ?: return null
        // Every single day request counts against the shared device budget (one token left for an open Game Center).
        val keep = access.scoreboardKeep(now).let { if (lookAhead) lookAheadKeep(it) else it }
        if (!access.budget.tryTake(now, keep = keep)) return null
        lastAttemptMs[key] = now
        val response = try {
            transport.get(EspnScoreboard.url(path, day))
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            SportsTiming.scoreboard(league, key.day, null, -1, lookAhead = lookAhead)
            return null
        }
        onStatus(league, response, now, lookAhead)
        if (access.refused) withContext(io) { scoreCache.clear() } // nothing device-derived stays on disk
        if (response.code !in 200..299) { SportsTiming.scoreboard(league, key.day, response.code, -1, lookAhead = lookAhead); return null }
        val board = EspnScoreboard.parseBoard(response.body, path, now)
        board.eventDays?.let { eventDays[league] = it }
        board.matchDays?.let { matchDays[league] = it }
        val parsed = board.matches.map { stableUpdatedAt(it) }
        cache[key] = LeagueCache(now, parsed)
        SportsTiming.scoreboard(
            league, key.day, response.code, parsed.size, board.eventDays, path.sportPath.startsWith("mma/"),
            matchDays = board.matchDays, soccer = NativeLeagueMap.isSoccer(league), lookAhead = lookAhead,
        )
        return parsed
    }

    /**
     * Records an answer's status. Today / yesterday / tomorrow: the shared rules ([EspnAccess.onStatus]). A look-ahead day
     * only ever holds the look-ahead back (429: Retry-After, at least [MIN_BACKOFF_MS]; 401/403: for this process), so a
     * future day never stops today's or live requests nor drops what is cached. 400 / 404 for an unverified ESPN code
     * ([NativeLeagueMap.UNVERIFIED]) stops that league for [UNSUPPORTED_MS]. Caller holds [mutex] (scheduled mode).
     */
    private fun onStatus(league: String, response: EspnHttpResponse, now: Long, lookAhead: Boolean) {
        if (lookAhead) {
            when (response.code) {
                401, 403 -> lookAheadRefused = true
                429 -> lookAheadBackoffUntilMs = now + maxOf(MIN_BACKOFF_MS, (response.retryAfterSeconds ?: 0L) * 1000)
            }
        } else {
            access.onStatus(response.code, response.retryAfterSeconds, now, MIN_BACKOFF_MS)
        }
        if ((response.code == 400 || response.code == 404) && league in NativeLeagueMap.UNVERIFIED) {
            unsupportedUntil[league] = now + UNSUPPORTED_MS
            SportsTiming.unsupported(league, response.code)
        }
    }

    /** A look-ahead request leaves one more token than any other (never the last spare one), within the burst. */
    private fun lookAheadKeep(keep: Int): Int =
        if (keep >= EspnAccess.YIELD) keep else (keep + 1).coerceAtMost((access.budget.burstNow() - 1).coerceAtLeast(0))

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

    /** Writes the answers not yet on disk now (4.6.7: background loading pauses for playback; nothing is lost if the grant lapses meanwhile). */
    suspend fun flush() = saveIfDue(force = true)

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
                if (response != null) onStatus(pick.unit.league, response, done, pick.unit.lookAhead)
                when {
                    // ESPN refused this device: nothing device-derived is kept, in memory or on disk.
                    access.refused -> { dropAll(); clearDisk = true; _revision.value++ }
                    parsed != null && networkAllowed() -> {
                        val league = pick.unit.league
                        val previous = cache[pick.unit.key]
                        val previousEventDays = eventDays[league]
                        val previousMatchDays = matchDays[league]
                        board?.eventDays?.let { eventDays[league] = it }
                        board?.matchDays?.let { matchDays[league] = it }
                        val stable = parsed.map { stableUpdatedAt(it) }
                        cache[pick.unit.key] = LeagueCache(done, stable)
                        unsaved = true
                        // 4.6.6 perf: an answer that changes nothing the screen could show (same games, same calendars,
                        // and the answer it replaces was still being served) is stored but not announced: each
                        // announcement is a full overlay pass over every backend event.
                        val unchanged = previous != null && !previous.restored && previous.matches == stable &&
                            eventDays[league] == previousEventDays && matchDays[league] == previousMatchDays &&
                            stillServed(previous, done, pick.unit.lookAhead)
                        if (!unchanged) _revision.value++
                    }
                }
                handled = true
            }
            SportsTiming.scoreboard(
                pick.unit.league, pick.unit.key.day, response?.code, parsed?.size ?: -1, board?.eventDays, pick.path.sportPath.startsWith("mma/"),
                matchDays = board?.matchDays, soccer = NativeLeagueMap.isSoccer(pick.unit.league), lookAhead = pick.unit.lookAhead,
            )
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

    /** [c] is still served at [now] whether its league is in view or not ([usable]): replacing it changes nothing shown. */
    private fun stillServed(c: LeagueCache, now: Long, lookAhead: Boolean): Boolean {
        val cfg = config()
        return usable(c, inView = false, now = now, cfg = cfg, lookAhead = lookAhead) && usable(c, inView = true, now = now, cfg = cfg, lookAhead = lookAhead)
    }

    private fun pick(now: Long): Pick {
        if (!networkAllowed() && cache.isNotEmpty()) {
            // The grant ended without a backend answer (lapsed, backend unreachable): nothing ESPN-derived stays in
            // memory, and the screen is told at once so it drops what it shows (fail closed).
            dropAll()
            _revision.value++
        }
        // Nothing on screen reads the status while Sports is neither visible nor loading in the background (4.6.7: the
        // background fill waits here while a video plays, so this wait stays a cheap check).
        if (!visible()) return Pick.Wait(IDLE_WAIT_MS)
        publishStatus(now)
        if (paused() || !networkAllowed()) return Pick.Wait(IDLE_WAIT_MS)
        val d = demand ?: return Pick.Wait(IDLE_WAIT_MS)
        if (access.refused) { fillPending = false; return Pick.Wait(MAX_WAIT_MS) }
        if (access.blocked(now)) return Pick.Wait((access.backoffUntilMs - now).coerceIn(IDLE_WAIT_MS, MAX_WAIT_MS))
        if (inFlight.size >= MAX_IN_FLIGHT) return Pick.Wait(MAX_WAIT_MS) // an answer wakes us
        val days = EspnScoreboard.daysFor(d.fromMs, d.toMs, now)
        if (days.isEmpty()) return Pick.Wait(MAX_WAIT_MS)
        val cfg = config()
        prune(currentDays(d.leagues, days, d.fromMs, d.toMs, now, cfg))
        val focus = inView()
        val activeLeagues = active()
        val isActive = { league: String -> activeLeagues == null || league in activeLeagues }
        val all = units(d.leagues.filter { cfg.allows(it) }, days, isActive, cfg, now, focus, d.fromMs, d.toMs)
        var nextDue = Long.MAX_VALUE
        val aheadHeld = lookAheadBlocked(now)
        val due = all.filter { u ->
            if (u.key in inFlight) return@filter false
            if (u.lookAhead && aheadHeld) {
                if (!lookAheadRefused) nextDue = minOf(nextDue, lookAheadBackoffUntilMs - now)
                return@filter false
            }
            val last = lastAttemptMs[u.key] ?: return@filter true
            val at = last + dueMs(u.key, u.league in focus, isActive(u.league), now, u.lookAhead)
            if (now >= at || now < last) true else { nextDue = minOf(nextDue, at - now); false }
        }
        onPopulating(all.any { !it.lookAhead && isActive(it.league) && it.key !in lastAttemptMs })
        fillPending = all.any { u -> u.key !in lastAttemptMs && (if (u.lookAhead) u.firstAhead && !aheadHeld else isActive(u.league)) }
        val first = due.minWithOrNull(order(focus, isActive, cfg, now))
            ?: return Pick.Wait(nextDue.coerceIn(IDLE_WAIT_MS, MAX_WAIT_MS))
        // After a full-screen game the other days have all waited long and would go before the live score the viewer is
        // looking at. A due live league on screen takes every other request (never two in a row, so nothing else
        // starves; todays never asked still go first). The rate and what is asked stay the same.
        val live = if (lastWasLiveInView || priority(first, isActive(first.league), focus, cfg, now) == 0) null
        else due.filter { u -> u.league in focus && cache[u.key]?.takeIf { !it.restored }?.matches?.any { hot(it, now) } == true }
            // a row with many live competitions (all of soccer) would hold back the leagues off screen: usual order there
            .takeIf { it.size <= MAX_LIVE_FIRST }?.minByOrNull { lastAttemptMs[it.key] ?: Long.MIN_VALUE }
        val best = live ?: first
        val path = EspnScoreboard.pathFor(best.league) ?: return Pick.Wait(IDLE_WAIT_MS)
        // Game Stats priority: while a viewer-requested summary waits for a token the scoreboard takes none (it is woken
        // when the summary is done). Otherwise, once today's active leagues are in, one token always stays in the bucket
        // for a summary, so Game stats open at once; the sustained rate is unchanged (the reserve only lowers the burst
        // the scoreboard itself can spend). While today is still loading nothing is held back.
        val todayPending = all.any { isActive(it.league) && it.today && it.key !in lastAttemptMs }
        val keep = access.scoreboardKeep(now, loading = todayPending, reserve = EspnAccess.INTERACTIVE_RESERVE)
            .let { if (best.lookAhead) lookAheadKeep(it) else it }
        if (!access.budget.tryTake(now, keep)) {
            val ms = access.budget.millisUntilToken(now, keep)
            return Pick.Wait(if (ms == Long.MAX_VALUE) TOKEN_RETRY_MS else ms.coerceIn(MIN_WAIT_MS, TOKEN_RETRY_MS))
        }
        lastAttemptMs[best.key] = now
        lastWasLiveInView = live != null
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
        /** Live leagues on screen go first only when no more than this many are due at once. */
        private const val MAX_LIVE_FIRST = 2
        /** Upcoming event days asked ahead for a league that lists its events (UFC: the next two cards). */
        const val UPCOMING_EVENT_DAYS = 2
        /** Priority class of soccer look-ahead days: after every other class, never starved up ([priority]). */
        private const val LOOKAHEAD_CLASS = 7
        /** Look-ahead days rank after every common day of the same league. */
        private const val LOOKAHEAD_RANK = 10
        /** A look-ahead day whose request failed (no answer yet) is retried at this pace. */
        const val LOOKAHEAD_RETRY_MS = 10 * 60_000L
        /** An unverified ESPN code answered 400 / 404 is not asked again for this long. */
        const val UNSUPPORTED_MS = 6 * 3_600_000L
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
