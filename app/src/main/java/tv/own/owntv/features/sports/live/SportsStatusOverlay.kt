package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.TreeSet
import kotlin.math.abs

/**
 * Pure pairing + overlay rules (unit-tested). A native match changes a GoatTV event only when:
 *  - its league maps to the event's league, and the event is a team event (no fight cards);
 *  - BOTH teams are the SAME identity on the same side ([teamIdentity]; never an abbreviation alone);
 *  - start times are within [START_TOLERANCE_MS], or (R5, stale backend card) within [STALE_PAIR_MS] when the feed's
 *    state is AHEAD of the backend's (backend SCHEDULED / UNKNOWN and the feed LIVE / DELAYED / FINAL, or backend LIVE /
 *    DELAYED and the feed FINAL), neither side has a candidate within [START_TOLERANCE_MS], and the event is not a
 *    TV-listings game;
 *  - the pairing is unique in both directions (ambiguity = no change);
 *  - the change moves forward (scheduled → live/delayed → final; never back), and the event is not
 *    already FINAL / CANCELED / POSTPONED per the API;
 *  - a same-state change (score, clock) needs a newer match ([NativeSportsMatch.updatedAtMs] > [SportsEvent.updatedAtMs]);
 *    a forward state move to LIVE / DELAYED / FINAL always applies (owner rule 14 Dec 2026: ESPN wins for live and final
 *    status), and so does anything on a TV-listings game (R3).
 * Owner rule (14 Dec 2026): the device feed (ESPN) is authoritative for official start times, live / final status, scores
 * and clocks. So the start time moves to the feed's start when the game is a TV-listings game (R3: a listing time is not
 * a start), when the feed's state moves the game forward (R5: a stale scheduled or live card), or (hybrid,
 * `withSchedule`) for a game that has not started. Id, channels, broadcasts, priority, fight data and everything else
 * are kept, so Watch / Select Channel / Multiscreen / Game Center (all keyed by the GoatTV event id and its channels)
 * behave exactly as without the overlay.
 */
object SportsStatusOverlay {
    const val START_TOLERANCE_MS = 3 * 3_600_000L

    /**
     * R5: how far a stale backend card may be from the feed's start and still pair, when the feed's state is ahead of the
     * card's (a missed reschedule, or a synthetic / stale stored time). Same SAME-identity and uniqueness rules.
     */
    const val STALE_PAIR_MS = 12 * 3_600_000L

    /** A backend game that is live by its status, or started within [LIKELY_LIVE_MS] without a final state. */
    const val LIKELY_LIVE_MS = 4 * 3_600_000L

    /** First-load hint only (which league the device asks first); never shown, never used as a game state. */
    fun looksLive(e: SportsEvent, now: Long): Boolean = when (e.status) {
        SportsEventStatus.LIVE, SportsEventStatus.DELAYED -> true
        SportsEventStatus.SCHEDULED, SportsEventStatus.UNKNOWN -> e.startTimeMs <= now && now - e.startTimeMs < LIKELY_LIVE_MS
        else -> false
    }
    private const val MAX_DETAIL = 32

    fun overlay(
        events: List<SportsEvent>,
        matches: List<NativeSportsMatch>,
        withSchedule: Boolean = false,
        pairs: Map<String, NativeSportsMatch> = pair(events, matches),
    ): List<SportsEvent> {
        if (events.isEmpty() || matches.isEmpty()) return events
        if (pairs.isEmpty()) return events
        return events.map { e -> pairs[e.id]?.let { applyPaired(e, it, withSchedule) } ?: e }
    }

    /**
     * Two games of the same two teams (either orientation) within this of each other are a possible doubleheader,
     * rematch, series or back-to-back: a reversed-sides pairing and a before-kickoff stale correction are refused then.
     */
    const val REMATCH_WINDOW_MS = 36 * 3_600_000L

    /**
     * Applies paired match [m] to [e] in ESPN's orientation: a card paired with its home / away swapped ([reversed]) shows
     * ESPN's home and away (each team keeps its own data and gets its own score), even when nothing else changes.
     */
    internal fun applyPaired(e: SportsEvent, m: NativeSportsMatch, withSchedule: Boolean = false): SportsEvent? {
        val o = oriented(e, m)
        return withFeedInfo(apply(o, m, withSchedule) ?: o, m).takeIf { it !== e && it != e }
    }

    /**
     * ESPN facts the card lacks, each only when the feed states it: both teams' records (cards and Game Center), and the
     * venue / broadcasts when the backend sent none. [e] itself when nothing changes. [e] is in [m]'s orientation.
     */
    internal fun withFeedInfo(e: SportsEvent, m: NativeSportsMatch): SportsEvent {
        if (m.fight != null) return e
        val home = e.home?.let { t -> m.home.record?.takeIf { it != t.record }?.let { t.copy(record = it) } ?: t }
        val away = e.away?.let { t -> m.away.record?.takeIf { it != t.record }?.let { t.copy(record = it) } ?: t }
        val venue = e.venueName?.takeIf { it.isNotBlank() } ?: m.venue
        val broadcasts = e.broadcasts.ifEmpty { m.broadcasts.map { SportsHybridDiscovery.feedBroadcast(it) } }
        if (home === e.home && away === e.away && venue == e.venueName && broadcasts == e.broadcasts) return e
        return e.copy(home = home, away = away, venueName = venue, broadcasts = broadcasts)
    }


    /** [e] with its sides swapped when they are [reversed] relative to [m]; else [e] itself. */
    internal fun oriented(e: SportsEvent, m: NativeSportsMatch): SportsEvent =
        if (reversed(e, m)) e.copy(home = e.away, away = e.home) else e

    /** [e]'s home is [m]'s away and its away is [m]'s home (both SAME identity), and not also the straight way round. */
    internal fun reversed(e: SportsEvent, m: NativeSportsMatch): Boolean {
        val h = e.home ?: return false
        val a = e.away ?: return false
        return sameTeam(h, m.away) && sameTeam(a, m.home) && !(sameTeam(h, m.home) && sameTeam(a, m.away))
    }

    /**
     * GoatTV event id → its uniquely paired native match. TV-listings (catalog) games pair too (R3, owner 14 Dec 2026),
     * within [START_TOLERANCE_MS] only. Two passes: first every candidate within [START_TOLERANCE_MS] (as before); then,
     * for events and matches that had NO candidate in the first pass, stale cards within [STALE_PAIR_MS] ([stalePairable]).
     * The second pass never steals a game that has a near candidate (MLB doubleheaders: game 2's scheduled card is not
     * paired with game 1's final).
     *
     * Reversed sides (owner 14 Dec 2026): a card whose home / away are swapped relative to the feed pairs in the first pass
     * only, and only with sufficient evidence, because backend events carry no provider (ESPN) event id (the public API
     * sends GoatTV ids only; `sports-service/src/core/api.ts` `ApiEvent`): both teams SAME identity (never an abbreviation
     * alone), the same ESPN (US/Eastern) day, within [START_TOLERANCE_MS], and no other game of the two teams in either
     * orientation within [REMATCH_WINDOW_MS] in the feed or the backend slate ([rematchFree]).
     *
     * [slate]: every backend event currently held (a since-delta carries only changed events; the rematch check needs all).
     */
    internal fun pair(
        events: List<SportsEvent>,
        matches: List<NativeSportsMatch>,
        slate: Collection<SportsEvent> = events,
    ): Map<String, NativeSportsMatch> {
        val candidates = events.filter { it.isTeamEvent && it.fight == null && it.leagueId in NativeLeagueMap.supportedLeagueIds }
            .groupBy { it.leagueId }
        if (candidates.isEmpty()) return emptyMap()
        val nearByEvent = HashMap<String, MutableList<NativeSportsMatch>>()
        val nearByMatch = HashMap<NativeSportsMatch, MutableList<String>>()
        val farByEvent = HashMap<String, MutableList<NativeSportsMatch>>()
        val farByMatch = HashMap<NativeSportsMatch, MutableList<String>>()
        val context by lazy { RematchContext(slate, matches) }
        for (m in matches) {
            if (m.fight != null) continue // a device fight card is never paired with a team game
            val league = NativeLeagueMap.goatLeagueId(m.leagueSlug) ?: continue
            for (e in candidates[league].orEmpty()) {
                val gap = abs(e.startTimeMs - m.startTimeMs)
                if (gap > STALE_PAIR_MS) continue
                val straight = sameTeam(e.home!!, m.home) && sameTeam(e.away!!, m.away)
                if (!straight) {
                    if (gap <= START_TOLERANCE_MS && reversed(e, m) &&
                        EspnScoreboard.espnDay(e.startTimeMs) == EspnScoreboard.espnDay(m.startTimeMs) && context.rematchFree(e, m, league)
                    ) {
                        nearByEvent.getOrPut(e.id) { mutableListOf() }.add(m)
                        nearByMatch.getOrPut(m) { mutableListOf() }.add(e.id)
                    }
                    continue
                }
                if (gap <= START_TOLERANCE_MS) {
                    nearByEvent.getOrPut(e.id) { mutableListOf() }.add(m)
                    nearByMatch.getOrPut(m) { mutableListOf() }.add(e.id)
                } else if (!e.isListingOnly && stalePairable(e, m) { context.rematchFree(e, m, league) }) {
                    farByEvent.getOrPut(e.id) { mutableListOf() }.add(m)
                    farByMatch.getOrPut(m) { mutableListOf() }.add(e.id)
                }
            }
        }
        val out = HashMap<String, NativeSportsMatch>()
        nearByEvent.forEach { (id, ms) -> if (ms.size == 1 && nearByMatch[ms[0]]?.singleOrNull() == id) out[id] = ms[0] }
        farByEvent.forEach { (id, ms) ->
            if (id in nearByEvent || ms.size != 1) return@forEach
            val m = ms[0]
            if (m in nearByMatch) return@forEach
            if (farByMatch[m]?.singleOrNull() == id) out[id] = m
        }
        return out
    }

    /**
     * A stale backend card 3-12 h from the feed's start may pair (second pass) when:
     *  - R5: the feed's state is ahead of it ([feedAhead]); or
     *  - before kickoff (owner 14 Dec 2026): both SCHEDULED, ESPN's time is a real time (not "TBD"), and [rematchFree]:
     *    the card takes ESPN's official start (one card, no stale card beside the ESPN game); or
     *  - ESPN called the game off (POSTPONED / CANCELED) while the card is still SCHEDULED, and [rematchFree]; or
     *  - the card is POSTPONED / CANCELED but ESPN, answering more recently than the backend's last update, plays the
     *    game (LIVE / DELAYED / FINAL), and [rematchFree].
     */
    private inline fun stalePairable(e: SportsEvent, m: NativeSportsMatch, rematchFree: () -> Boolean): Boolean {
        val feed = statusOf(m.state)
        if (feedAhead(e.status, feed)) return true
        val strict = when {
            e.status == SportsEventStatus.SCHEDULED && feed == SportsEventStatus.SCHEDULED -> m.detail != TBD
            e.status == SportsEventStatus.SCHEDULED && calledOff(feed) -> true
            calledOff(e.status) && isPlayState(feed) -> m.updatedAtMs > e.updatedAtMs
            else -> false
        }
        return strict && rematchFree()
    }

    private const val TBD = "TBD"

    private fun calledOff(s: SportsEventStatus): Boolean = s == SportsEventStatus.POSTPONED || s == SportsEventStatus.CANCELED

    /** The feed games and backend slate a [rematchFree] check looks through, grouped by GoatTV league. */
    private class RematchContext(slate: Collection<SportsEvent>, matches: List<NativeSportsMatch>) {
        val events = slate.filter { it.isTeamEvent && it.fight == null }.groupBy { it.leagueId }
        val feed = matches.groupBy { NativeLeagueMap.goatLeagueId(it.leagueSlug) }

        /**
         * No OTHER game of the same two teams, in either orientation and even possibly the same (AMBIGUOUS identity),
         * within [REMATCH_WINDOW_MS]: not in the feed (around [m]) and not in the backend slate (around [e]). Doubleheaders,
         * rematches, series and back-to-backs never merge.
         */
        fun rematchFree(e: SportsEvent, m: NativeSportsMatch, league: String): Boolean {
            val h = e.home ?: return false
            val a = e.away ?: return false
            if (feed[league].orEmpty().any { o ->
                    o !== m && o.providerEventId != m.providerEventId && abs(o.startTimeMs - m.startTimeMs) <= REMATCH_WINDOW_MS &&
                        ((possibly(h, o.home) && possibly(a, o.away)) || (possibly(h, o.away) && possibly(a, o.home)))
                }) return false
            return events[league].orEmpty().none { o ->
                o.id != e.id && abs(o.startTimeMs - e.startTimeMs) <= REMATCH_WINDOW_MS &&
                    ((possibly(h, o.home!!) && possibly(a, o.away!!)) || (possibly(h, o.away!!) && possibly(a, o.home!!)))
            }
        }

        private fun possibly(t: SportsTeam, c: NativeCompetitor): Boolean =
            teamIdentity(t.name, t.shortName, t.abbreviation, c.displayName, c.shortDisplayName, c.abbreviation) != TeamIdentity.DIFFERENT

        private fun possibly(t: SportsTeam, o: SportsTeam): Boolean =
            teamIdentity(t.name, t.shortName, t.abbreviation, o.name, o.shortName, o.abbreviation) != TeamIdentity.DIFFERENT
    }

    /** The feed's state is ahead of the backend card's: SCHEDULED/UNKNOWN → LIVE/DELAYED/FINAL, or LIVE/DELAYED → FINAL. */
    internal fun feedAhead(backend: SportsEventStatus, feed: SportsEventStatus): Boolean = isPlayState(feed) && rank(feed) > rank(backend)

    private fun isPlayState(s: SportsEventStatus): Boolean =
        s == SportsEventStatus.LIVE || s == SportsEventStatus.DELAYED || s == SportsEventStatus.FINAL

    internal fun apply(e: SportsEvent, m: NativeSportsMatch, withSchedule: Boolean = false): SportsEvent? {
        val target = statusOf(m.state)
        // A stale backend POSTPONED / CANCELED never overrides a verified ESPN game that is being played or is over when
        // ESPN answered after the backend's last update (owner 14 Dec 2026: source freshness decides).
        val revived = calledOff(e.status) && isPlayState(target) && m.updatedAtMs > e.updatedAtMs
        if (e.status == SportsEventStatus.FINAL || (calledOff(e.status) && !revived)) return null
        if (!revived && rank(target) < rank(e.status)) return null
        val listing = e.isListingOnly
        // ESPN wins for live / final status (owner rule): a forward move to a play state is never refused as "older".
        val forward = revived || feedAhead(e.status, target)
        // A pairing more than [START_TOLERANCE_MS] apart is a stale card the pairing accepted ([stalePairable]): ESPN's
        // official start replaces the stored one whatever the backend's update time.
        val stale = abs(e.startTimeMs - m.startTimeMs) > START_TOLERANCE_MS
        // ESPN postponed / canceled a game the backend still has SCHEDULED: ESPN wins (owner 14 Dec 2026).
        val espnCalledOff = calledOff(target) && (e.status == SportsEventStatus.SCHEDULED || e.status == SportsEventStatus.UNKNOWN)
        if (!forward && !listing && !stale && !espnCalledOff && m.updatedAtMs <= e.updatedAtMs) return null
        if (calledOff(target) && !espnCalledOff) return null
        val scored = target == SportsEventStatus.LIVE || target == SportsEventStatus.FINAL || target == SportsEventStatus.DELAYED
        // ESPN's official start: always for a TV-listings game (R3), for a forward state move (R5) and for a stale card
        // (before kickoff); otherwise only for a game that has not started (hybrid, withSchedule).
        val moveStart = listing || forward || stale ||
            (withSchedule && (target == SportsEventStatus.SCHEDULED || target == SportsEventStatus.POSTPONED))
        val updated = e.copy(
            status = target,
            startTimeMs = if (moveStart) m.startTimeMs else e.startTimeMs,
            statusDetail = if (target == SportsEventStatus.SCHEDULED) (if (listing) null else e.statusDetail) else cleanDetail(m.detail),
            home = if (scored) e.home?.copy(score = cleanScore(m.home.score)) else e.home,
            away = if (scored) e.away?.copy(score = cleanScore(m.away.score)) else e.away,
            updatedAtMs = maxOf(m.updatedAtMs, e.updatedAtMs),
            // A live score read back from the persistent cache says how old it is until a fresh answer replaces it.
            scoreAsOfMs = if (m.cachedAtMs != null && (target == SportsEventStatus.LIVE || target == SportsEventStatus.DELAYED)) m.cachedAtMs else null,
            // The feed confirmed the status: the backend's "could not confirm" flag no longer applies.
            statusStale = false,
            // R3: a confirmed TV-listings game shows ESPN's start, status and score; its channels stay.
            feedConfirmed = e.feedConfirmed || listing,
            sourceNote = if (listing) null else e.sourceNote,
            timeSource = if (listing || moveStart) null else e.timeSource,
            timeUncertain = if (listing || moveStart) false else e.timeUncertain,
            listedStartsMs = if (listing || moveStart) emptyList() else e.listedStartsMs,
        )
        return if (updated.copy(updatedAtMs = e.updatedAtMs) == e) null else updated
    }

    internal fun statusOf(state: NativeMatchState): SportsEventStatus = when (state) {
        NativeMatchState.PRE -> SportsEventStatus.SCHEDULED
        NativeMatchState.IN -> SportsEventStatus.LIVE
        NativeMatchState.DELAYED -> SportsEventStatus.DELAYED
        NativeMatchState.POST -> SportsEventStatus.FINAL
        NativeMatchState.POSTPONED -> SportsEventStatus.POSTPONED
        NativeMatchState.CANCELED -> SportsEventStatus.CANCELED
    }

    internal fun rank(s: SportsEventStatus): Int = when (s) {
        SportsEventStatus.SCHEDULED, SportsEventStatus.UNKNOWN -> 0
        SportsEventStatus.LIVE, SportsEventStatus.DELAYED -> 1
        SportsEventStatus.FINAL, SportsEventStatus.POSTPONED, SportsEventStatus.CANCELED -> 2
    }

    internal fun cleanScore(raw: String?): String? = raw?.trim()?.takeIf { SCORE.matches(it) }
    private val SCORE = Regex("^\\d{1,3}$")

    internal fun cleanDetail(raw: String?): String? = raw?.trim()?.take(MAX_DETAIL)?.takeIf { it.isNotEmpty() }

    /**
     * Lower-case letters and digits only. A plain character filter: the regex this replaced was compiled on every
     * call, and pairing compares every API event with every feed game (device ANRs, 6 Dec 2026).
     */
    internal fun norm(s: String?): String {
        if (s.isNullOrEmpty()) return ""
        val out = StringBuilder(s.length)
        for (ch in s.lowercase()) if (ch in 'a'..'z' || ch in '0'..'9') out.append(ch)
        return out.toString()
    }

    internal fun sameTeam(t: SportsTeam, c: NativeCompetitor): Boolean =
        teamIdentity(t.name, t.shortName, t.abbreviation, c.displayName, c.shortDisplayName, c.abbreviation) == TeamIdentity.SAME

    /**
     * The one team-identity rule for the device-side Sports layer (score overlay, hybrid discovery, backend link
     * answers). [TeamIdentity.SAME]: normalized full names equal, or abbreviation AND short name both equal.
     * Never an abbreviation alone: college abbreviations collide (Southern Jaguars and Grambling State can both be
     * "SOU" somewhere). Only one of abbreviation / short name agreeing is [TeamIdentity.AMBIGUOUS]: never paired
     * or linked, but treated as possibly the same game where adding a game could create a duplicate.
     */
    internal fun teamIdentity(
        aName: String?, aShort: String?, aAbbr: String?,
        bName: String?, bShort: String?, bAbbr: String?,
    ): TeamIdentity {
        if (agree(aName, bName)) return TeamIdentity.SAME
        val abbr = agree(aAbbr, bAbbr)
        val short = agree(aShort, bShort)
        return when {
            abbr && short -> TeamIdentity.SAME
            abbr || short -> TeamIdentity.AMBIGUOUS
            else -> TeamIdentity.DIFFERENT
        }
    }

    private fun agree(a: String?, b: String?): Boolean {
        val x = norm(a)
        return x.isNotEmpty() && x == norm(b)
    }
}

/** Result of [SportsStatusOverlay.teamIdentity]. */
internal enum class TeamIdentity { SAME, AMBIGUOUS, DIFFERENT }

/**
 * Wraps the Sports API with a status overlay, and optionally hybrid discovery. Disabled ([enabled]
 * false) → returns [this] behaviour unchanged. Any feed failure or timeout → the API result is
 * returned untouched (never an error). The overlay rides the existing store refresh: home/extended
 * responses are overlaid directly, and a since-delta also carries API events whose overlaid state
 * changed since they were last emitted.
 *
 * Hybrid ([discover], needs [enabled] too): responses also carry device-only events for feed games
 * the backend lacks ([SportsHybridDiscovery]), inside the windows whose backend events are loaded
 * (/home: 48 h for every enabled league; an extended sport's window once its fetch succeeded). A
 * discovered game the backend later returns (or that [linker] resolves, or that leaves the feed) is
 * removed by answering the delta `Rejected`, which the store already treats as "reload /home".
 *
 * Turning [enabled] / [discover] off at runtime makes the next delta answer `Rejected` the same way,
 * so overlaid states and discovered games are dropped on the next refresh (immediate rollback).
 *
 * Feed refresh management: one request covers every enabled supported league and the whole loaded
 * window; it is reused for [FEED_MIN_INTERVAL_MS] (one store refresh = /home + extended fetches = one
 * feed request), and its last good answer stays usable for [FEED_MAX_STALE_MS] while the feed fails.
 */
fun SportsApi.withStatusOverlay(
    feed: SportsStatusFeed,
    enabled: () -> Boolean = { SportsNativeOverlayFeature.ENABLED },
    clock: () -> Long = System::currentTimeMillis,
    feedTimeoutMs: Long = 5_000,
    discover: () -> Boolean = { SportsHybridFeature.ENABLED },
    /** Told the supported leagues with backend games in the loaded window, before each feed read (polling priority). */
    onActiveLeagues: (Set<String>) -> Unit = {},
    linker: SportsDiscoveryLinker = SportsDiscoveryLinker.None,
    /** Runtime switch for [linker] (channel match); off → discovered games lose linked data on the next refresh. */
    linking: () -> Boolean = { true },
    /** Told which ESPN game each emitted event is (on-demand Game Center summaries). */
    onRef: (eventId: String, match: NativeSportsMatch) -> Unit = { _, _ -> },
    /** Told the supported leagues whose backend games look live now (first-load priority of the device feed). */
    onLiveLeagues: (Set<String>) -> Unit = {},
    /** Backend team directory: identity + artwork for device-discovered games (P1-d); null = none attached. */
    teams: SportsTeamDirectory? = null,
    /** Told, per discovery run, every feed game left out because an event already shows it (GoatTV Test trace only). */
    onDiscovery: (dropped: List<SportsDroppedGame>) -> Unit = {},
    /** Told, per overlay pass, which of [eventIds] were paired with which feed game (GoatTV Test trace only). */
    onPairing: (eventIds: List<String>, pairs: Map<String, NativeSportsMatch>) -> Unit = { _, _ -> },
    /** 4.6.6 MATCH-LATENCY: the channel-match queue over [linker] (its own loop while Sports is visible). */
    matcher: SportsMatchQueue = SportsMatchQueue(linker, clock),
): SportsApi = StatusOverlaySportsApi(this, feed, enabled, clock, feedTimeoutMs, discover, linker, linking, onActiveLeagues, onRef, onLiveLeagues, teams, onDiscovery, onPairing, matcher)

/** A feed game discovery left out ([SportsHybridDiscovery.discover]): which event shows it, and why ([SportsHybridDiscovery.Blocker] name). */
data class SportsDroppedGame(val match: NativeSportsMatch, val leagueId: String?, val byEventId: String, val why: String)

const val FEED_MIN_INTERVAL_MS = 15_000L
const val FEED_MAX_STALE_MS = 10 * 60_000L

internal class StatusOverlaySportsApi(
    private val base: SportsApi,
    private val feed: SportsStatusFeed,
    private val enabled: () -> Boolean,
    private val clock: () -> Long,
    private val feedTimeoutMs: Long,
    private val discover: () -> Boolean = { false },
    private val linker: SportsDiscoveryLinker = SportsDiscoveryLinker.None,
    private val linking: () -> Boolean = { true },
    private val onActiveLeagues: (Set<String>) -> Unit = {},
    /** Told which ESPN game each emitted event is (paired backend events, discovered and linked games). */
    private val onRef: (eventId: String, match: NativeSportsMatch) -> Unit = { _, _ -> },
    private val onLiveLeagues: (Set<String>) -> Unit = {},
    private val teams: SportsTeamDirectory? = null,
    private val onDiscovery: (List<SportsDroppedGame>) -> Unit = {},
    private val onPairing: (List<String>, Map<String, NativeSportsMatch>) -> Unit = { _, _ -> },
    private val matcher: SportsMatchQueue = SportsMatchQueue(linker, clock),
) : SportsApi {
    private val mutex = Mutex()
    /** Last API version of each event (window-pruned), and what we last emitted for it. */
    private val apiEvents = LinkedHashMap<String, SportsEvent>()
    private val emitted = HashMap<String, SportsEvent>()
    private var overlayActive = false

    /** Hybrid: leagues of the last /home, per-league loaded window end, emitted device-side games. */
    private var leagues: List<SportsLeague> = emptyList()
    private val loadedUntil = HashMap<String, Long>()
    private val supplemental = LinkedHashMap<String, SportsEvent>()

    /** [revision]: the feed's [SportsStatusFeed.revision] when read (a scheduled feed's new answer forces a re-read). */
    private class FeedCache(val leagues: Set<String>, val atMs: Long, val matches: List<NativeSportsMatch>, val revision: Long? = null)
    private var cache: FeedCache? = null
    /** The feed games the last discovery run left out (and which event shows each). */
    private var lastDropped: List<SportsDroppedGame> = emptyList()
    private var lastFeedAttemptMs = Long.MIN_VALUE
    private var lastFeedLeagues: Set<String> = emptySet()
    /** A rollback / removal is owed: every delta answers Rejected until a /home reload succeeds. */
    private var reloadNeeded = false
    /**
     * Whether the last successful /home was loaded with the layer ON. A /home loaded while OFF sets nothing up
     * (no leagues, no API events), so when the layer turns ON later (remote grant arriving) the next delta asks
     * for a /home reload, which initialises it: no app restart, and still one refresh loop (the store's).
     */
    private var homeLoadedOn = false

    override suspend fun home(): SportsApiResult<SportsHomePayload> {
        val r = base.home()
        if (r !is SportsApiResult.Success) return r
        return mutex.withLock {
            // Completed backend games older than the /home window stay known (the screen keeps them for their keep
            // window): they still pair with, and so hide, the device feed's copy of the same final.
            val now0 = clock()
            val keptFinals = apiEvents.values.filter { e ->
                e.startTimeMs < now0 - SportsSlateLogic.HOME_PAST_MS &&
                    SportsSlateLogic.keepsFinal(emitted[e.id] ?: e, sportOf(e.leagueId, r.value.leagues), now0)
            }.associateBy { it.id }
            val keptEmitted = keptFinals.keys.mapNotNull { id -> emitted[id]?.let { id to it } }.toMap()
            apiEvents.clear(); emitted.clear(); supplemental.clear(); loadedUntil.clear()
            val fresh = r.value.events.mapTo(HashSet()) { it.id }
            keptFinals.values.filter { it.id !in fresh }.forEach { apiEvents[it.id] = it; keptEmitted[it.id]?.let { e -> emitted[it.id] = e } }
            reloadNeeded = false
            homeLoadedOn = enabled()
            if (!homeLoadedOn) { overlayActive = false; resetHybrid(); return@withLock r }
            val now = clock()
            val hybrid = discover()
            if (!hybrid) resetHybrid()
            leagues = r.value.leagues
            val events = process(r.value.events, hybrid)
            if (!hybrid) return@withLock SportsApiResult.Success(r.value.copy(events = events))
            for (l in leagues) loadedUntil[l.id] = now + SportsSlateLogic.HOME_FUTURE_MS
            val found = discovered(now, null).orEmpty()
            found.forEach { supplemental[it.id] = it }
            SportsApiResult.Success(r.value.copy(events = events + found))
        }
    }

    override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> {
        val r = base.eventsForSport(sport, fromMs, toMs)
        if (r !is SportsApiResult.Success) return r
        return mutex.withLock {
            if (!enabled()) return@withLock r
            val hybrid = discover()
            val events = process(r.value.events, hybrid)
            if (!hybrid) return@withLock SportsApiResult.Success(r.value.copy(events = events))
            // The sport's backend events are loaded up to [toMs] now: discovery may cover that window.
            val sportLeagues = leagues.filter { it.sport == sport }.map { it.id }.toSet()
            for (id in sportLeagues) loadedUntil[id] = maxOf(loadedUntil[id] ?: 0L, toMs)
            val found = discovered(clock(), sportLeagues).orEmpty().filter { supplemental[it.id] != it }
            found.forEach { supplemental[it.id] = it }
            SportsApiResult.Success(r.value.copy(events = events + found))
        }
    }

    override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> {
        // A rollback already owed: /home first (kept until it succeeds).
        if (mutex.withLock { if (reloadNeeded && !discover()) resetHybrid(); reloadNeeded }) return SportsApiResult.Rejected(409, null)
        // Ask the backend FIRST: its answer carries the current remote kill-switch grant, so the on/off decision
        // below (and any device request after it) always uses the latest server decision.
        val r = base.eventsSince(cursor)
        if (r !is SportsApiResult.Success) return r
        val on = enabled()
        val hybrid = on && discover()
        val mustReload = mutex.withLock {
            // Switched off while something device-side is on screen → roll back via /home in this same refresh
            // (the store reloads /home on Rejected); no device data is served again.
            if (!on && (overlayActive || supplemental.isNotEmpty())) reloadNeeded = true
            if (on && !hybrid && supplemental.isNotEmpty()) reloadNeeded = true
            // Switched ON since /home was loaded OFF: reload /home in this same refresh to set the layer up.
            if (on && !homeLoadedOn) reloadNeeded = true
            if (reloadNeeded && !hybrid) resetHybrid()
            reloadNeeded
        }
        if (mustReload) return SportsApiResult.Rejected(409, null)
        if (!on) return r
        return mutex.withLock {
            val now = clock()
            val incoming = process(r.value.events, hybrid)
            val seen = incoming.mapTo(HashSet()) { it.id }
            // Unchanged API events whose overlaid state moved since we last emitted them.
            val changed = overlaid(apiEvents.values.filter { it.id !in seen }, hybrid).filter { emitted[it.id] != it }
            changed.forEach { emitted[it.id] = it }
            if (!hybrid) return@withLock SportsApiResult.Success(r.value.copy(events = incoming + changed))

            val found = discovered(now, null)
                ?: return@withLock SportsApiResult.Success(r.value.copy(events = incoming + changed)) // feed down: keep as is
            val foundIds = found.mapTo(HashSet()) { it.id }
            val gone = supplemental.values.filter {
                it.id !in foundIds && it.id !in apiEvents && SportsSlateLogic.inWindow(it, sportOf(it.leagueId), now)
            }
            if (gone.isNotEmpty()) {
                // A discovered game is now a backend game, was resolved, or left the feed. The since-feed
                // cannot remove events: answer Rejected so the store rebuilds from /home (no duplicates).
                reloadNeeded = true
                return@withLock SportsApiResult.Rejected(409, null)
            }
            val changedDevice = found.filter { supplemental[it.id] != it }
            changedDevice.forEach { supplemental[it.id] = it }
            SportsApiResult.Success(r.value.copy(events = incoming + changed + changedDevice))
        }
    }

    /**
     * A scheduled feed stored new answers: the events whose shown state changes, computed from the backend events
     * already held, without any backend request (no channel-match call either). Games discovered for the first time,
     * and discovered games that went away, wait for the next backend refresh. [SportsDeviceUpdate.Reload] when device
     * data must leave the screen (layer switched off, or the feed dropped everything after a refusal).
     */
    override suspend fun deviceUpdate(): SportsDeviceUpdate? = mutex.withLock {
        if (!homeLoadedOn) return@withLock null
        if (!enabled()) {
            if (!overlayActive && supplemental.isEmpty()) return@withLock null
            reloadNeeded = true
            // Fail closed without the backend (it may be unreachable): put its own versions back and drop
            // device-only games now; the next successful refresh still reloads /home.
            val restore = emitted.keys.mapNotNull { id -> apiEvents[id]?.takeIf { emitted[id] != it } }
            val remove = supplemental.keys.toSet()
            restore.forEach { emitted[it.id] = it }
            supplemental.clear()
            overlayActive = false
            resetHybrid()
            return@withLock SportsDeviceUpdate.Revert(restore, remove)
        }
        if (reloadNeeded) return@withLock SportsDeviceUpdate.Reload
        val now = clock()
        val hybrid = discover()
        if (feedMatches(now, apiEvents.values.map { it.leagueId }) == null) {
            // Nothing usable any more (refused / dropped): what is on screen came from the feed, so go back to backend data.
            if (!overlayActive) return@withLock null
            reloadNeeded = true
            return@withLock SportsDeviceUpdate.Reload
        }
        val changed = overlaid(apiEvents.values.toList(), hybrid).filter { emitted[it.id] != it }
        changed.forEach { emitted[it.id] = it }
        // New device-only games are shown at once too (without channels: linking asks the backend, which only the
        // store's refresh does; the next refresh links them and replaces them in place).
        val foundDevice = if (!hybrid) emptyList() else discovered(now, null, askBackend = false).orEmpty()
        // A channel-match answer arriving between refreshes (4.6.6) can say the backend stores a shown device game: that
        // card is replaced through a /home reload (the store asks for it at once), exactly as in a since-refresh.
        if (foundDevice.any { !SportsHybridDiscovery.isDeviceEventId(it.id) && it.id !in supplemental }) {
            reloadNeeded = true
            return@withLock SportsDeviceUpdate.Reload
        }
        val changedDevice = foundDevice.filter { supplemental[it.id] != it }
        // R4 / R5: a device game that a backend card now shows (paired once it went live or final) leaves at once, so the
        // screen never holds two cards for it until the next backend refresh; that refresh reloads /home as usual.
        val absorbed = if (!hybrid) emptySet() else lastDropped
            .filter { it.why == SportsHybridDiscovery.Blocker.PAIRED.name || it.why == SportsHybridDiscovery.Blocker.LIVE_CARD.name }
            .mapTo(HashSet()) { SportsHybridDiscovery.deviceEventId(it.match) }
            .filterTo(HashSet()) { it in supplemental }
        if (absorbed.isNotEmpty()) {
            absorbed.forEach { supplemental.remove(it) }
            reloadNeeded = true
            return@withLock SportsDeviceUpdate.Revert(changed, absorbed)
        }
        changedDevice.forEach { supplemental[it.id] = it }
        val events = changed + changedDevice
        if (events.isEmpty()) null else SportsDeviceUpdate.Events(events)
    }

    /** Records API versions, overlays, records what is emitted. Caller holds [mutex]. */
    private suspend fun process(events: List<SportsEvent>, hybrid: Boolean): List<SportsEvent> {
        val now = clock()
        events.forEach { apiEvents[it.id] = it }
        apiEvents.values.removeAll { !SportsSlateLogic.inWindow(emitted[it.id] ?: it, sportOf(it.leagueId), now) }
        val out = overlaid(events, hybrid)
        out.forEach { emitted[it.id] = it }
        return out
    }

    private suspend fun overlaid(events: List<SportsEvent>, hybrid: Boolean): List<SportsEvent> {
        if (events.none { it.leagueId in NativeLeagueMap.supportedLeagueIds }) return events
        val matches = feedMatches(clock(), events.map { it.leagueId }) ?: return events
        // Pairing is CPU work over every event × game: never on the caller's (main) thread, and done once.
        val (pairs, out) = withContext(Dispatchers.Default) {
            val p = SportsStatusOverlay.pair(events, matches, slate = apiEvents.values.toList())
            p to SportsStatusOverlay.overlay(events, matches, withSchedule = hybrid, pairs = p)
        }
        pairs.forEach { (id, m) -> onRef(id, m) }
        onPairing(events.map { it.id }, pairs)
        if (out.indices.any { out[it] !== events[it] }) overlayActive = true
        return out
    }

    /**
     * Device-side games for the loaded windows of [only] (null = every league), each either a device
     * event or, when [linker] resolved it, the backend's own event (overlaid). Null = feed unavailable.
     */
    private suspend fun discovered(now: Long, only: Set<String>?, askBackend: Boolean = true): List<SportsEvent>? {
        // Games read back from the persistent cache (v2: with broadcasts) add and link games like fresh ones, so the
        // screen fills at once after an app restart; a cached live score too old to show is already left out by the feed.
        // Before the /home window only completed games (kept 24 h after they end) are discovered.
        val matches = feedMatches(now, emptyList())?.filter { m ->
            m.startTimeMs >= now - SportsSlateLogic.HOME_PAST_MS ||
                (m.state == NativeMatchState.POST && m.startTimeMs >= now - SportsSlateLogic.finalKeepMs(NativeLeagueMap.goatLeagueId(m.leagueSlug)?.let { sportOf(it) }))
        } ?: return null
        val from = now - SportsSlateLogic.DEVICE_FINAL_LOOKBACK_MS
        val windows = loadedUntil.filterKeys { only == null || it in only }.mapValues { (_, until) -> from..until }
        val known = apiEvents.values.toList()
        val dropped = ArrayList<SportsDroppedGame>()
        val found = withContext(Dispatchers.Default) { SportsHybridDiscovery.discover(known, matches, windows, now) { m, id, why ->
            dropped += SportsDroppedGame(m, NativeLeagueMap.goatLeagueId(m.leagueSlug), id, why.name)
        } }
        lastDropped = dropped
        onDiscovery(dropped)
        // Right after an app restart every game comes from the persistent cache: show them at once (their cached logos and
        // records), without waiting on backend lookups; channels and directory identity follow with the fresh answers.
        val lookups = askBackend && found.any { it.match.cachedAtMs == null }
        val out = withTeams(SportsChannelMatch.withoutConflicts(linked(found, now, lookups).distinctBy { it.id }, apiEvents.values), now, lookups)
        if (out.isNotEmpty()) overlayActive = true
        return out
    }

    /** Backend team identity + artwork for device games; any failure or timeout keeps them as they are. */
    private suspend fun withTeams(events: List<SportsEvent>, now: Long, askBackend: Boolean): List<SportsEvent> {
        val directory = teams ?: return events
        return try {
            withTimeoutOrNull(feedTimeoutMs) { directory.resolve(events, now, askBackend) } ?: events
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            events
        }
    }

    /**
     * Each discovered game with its channel answer (4.6.6 MATCH-LATENCY): the games are offered to [matcher], which asks
     * the backend on its own loop while Sports is visible; this only reads the answers held. Without that loop (a refresh
     * outside the Sports screen, tests) [askBackend] lets this refresh send up to [INLINE_REQUESTS] requests itself.
     * [askBackend] false: answers already held only (a device-only update never waits for the backend).
     */
    private suspend fun linked(found: List<SportsHybridDiscovery.Discovered>, now: Long, askBackend: Boolean = true): List<SportsEvent> {
        if (found.isEmpty()) return emptyList()
        val on = linker !== SportsDiscoveryLinker.None && linking()
        if (!on) {
            resetHybrid() // switched off: every discovered game goes back to its plain device event
        } else {
            val focus = SportsFeedFocus.leagues
            // A game read back from the persistent score cache is offered too once the loop runs (asking never delays the
            // screen then); a refresh sending inline waits for its fresh answer, as in 4.6.5.
            val wants = found.filter { d ->
                (matcher.running || d.match.cachedAtMs == null) && SportsChannelMatch.askNow(SportsLinkCandidate(d.event, d.match), now, focus)
            }.map { SportsMatchQueue.Want(SportsLinkCandidate(it.event, it.match), linkKey(it.match)) }
            matcher.offer(wants, focus)
            if (askBackend && !matcher.running) {
                try {
                    matcher.pumpInline(INLINE_REQUESTS, feedTimeoutMs)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                }
            }
        }
        return found.mapNotNull { d ->
            onRef(d.event.id, d.match)
            val key = linkKey(d.match)
            // An answer for an earlier start / teams / broadcasts is never applied (the game is asked again).
            val answer = if (on) matcher.answer(d.event.id, key) else null
            when (answer) {
                is SportsLinkAnswer.Stored ->
                    if (!SportsHybridDiscovery.acceptsLink(d.event, answer.event)) d.event.copy(channelStatus = SportsChannelStatus.NONE) // not plainly the same game
                    else if (answer.event.id in apiEvents) null // the backend already returned it itself
                    else (SportsStatusOverlay.applyPaired(answer.event, d.match, withSchedule = true) ?: answer.event).also { onRef(it.id, d.match) }
                // Same dev_ id; refs are verified locally (SportsChannelResolver) before anything is offered.
                is SportsLinkAnswer.Channels ->
                    if (answer.refs.isEmpty()) d.event.copy(channelStatus = SportsChannelStatus.NONE) else d.event.copy(channels = answer.refs)
                SportsLinkAnswer.Unresolvable -> d.event.copy(channelStatus = SportsChannelStatus.NONE)
                null -> if (on) d.event.copy(channelStatus = matcher.status(d.event.id, key)) else d.event
            }
        }
    }

    /** What a channel answer depends on: a changed start, team or broadcast list asks again. */
    private fun linkKey(m: NativeSportsMatch): String =
        listOf(m.leagueSlug, m.startTimeMs, m.home.displayName, m.away.displayName, m.detail == "TBD", m.broadcasts).toString() +
            // A UFC card (no teams): its name and main event decide its channel answer too.
            (m.fight?.let { f -> listOf(m.title, f.mainEvent?.fighters?.map { it.name }).toString() } ?: "")

    /**
     * The feed's games without stuck ones ([SportsGameExpiry], P0-c): a device game still "in progress" past its sport's
     * maximum length + 2 h with no change for 30 min neither makes a backend game live nor becomes a discovered game.
     */
    private suspend fun feedMatches(now: Long, extraLeagues: Collection<String>): List<NativeSportsMatch>? =
        feedMatchesRaw(now, extraLeagues)?.filterNot { SportsGameExpiry.isExpired(it, NativeLeagueMap.goatLeagueId(it.leagueSlug), now) }

    /** One feed request per refresh for every enabled supported league (cached; last good on failure). */
    private suspend fun feedMatchesRaw(now: Long, extraLeagues: Collection<String>): List<NativeSportsMatch>? {
        val ids: Set<String> = (leagues.map { it.id } + extraLeagues)
            .filterTo(TreeSet()) { it in NativeLeagueMap.supportedLeagueIds }
        if (ids.isEmpty()) return null
        onActiveLeagues(apiEvents.values.mapNotNullTo(HashSet()) { e -> e.leagueId.takeIf { it in NativeLeagueMap.supportedLeagueIds } })
        onLiveLeagues(apiEvents.values.filter { SportsStatusOverlay.looksLive(it, now) }.mapNotNullTo(HashSet()) { e -> e.leagueId.takeIf { it in NativeLeagueMap.supportedLeagueIds } })
        val revision = feed.revision?.value
        val c = cache?.takeIf { it.leagues.containsAll(ids) }
        if (c != null && c.revision == revision && now - c.atMs in 0 until FEED_MIN_INTERVAL_MS) return c.matches
        // Recently failed for these leagues: do not hammer the feed; fall back to the last good answer. A scheduled
        // feed with new data is read again at once (that read never waits on the network).
        val recentlyTried = lastFeedLeagues.containsAll(ids) && now - lastFeedAttemptMs in 0 until FEED_MIN_INTERVAL_MS &&
            (revision == null || c?.revision == revision)
        if (!recentlyTried) {
            lastFeedAttemptMs = now
            lastFeedLeagues = ids
            val horizon = ids.maxOf { futureWindowMs(it) }
            // Completed games stay 24 h after they end: the feed looks back that far (ESPN day -2 only when needed).
            val from = now - maxOf(SportsSlateLogic.HOME_PAST_MS + SportsStatusOverlay.START_TOLERANCE_MS, SportsSlateLogic.DEVICE_FINAL_LOOKBACK_MS)
            val to = now + horizon + SportsStatusOverlay.START_TOLERANCE_MS
            val fresh = try {
                withTimeoutOrNull(feedTimeoutMs) { feed.matches(ids, from, to) }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                null
            }
            if (fresh != null) {
                cache = FeedCache(ids, now, fresh, revision)
                return fresh
            }
            // A scheduled feed keeps its own last good answers (and drops them on refusal): nothing older here.
            if (revision != null) { cache = null; return null }
        }
        return c?.takeIf { now - it.atMs in 0..FEED_MAX_STALE_MS }?.matches
    }

    private fun sportOf(leagueId: String, from: List<SportsLeague> = leagues): String? = SportsGameExpiry.sportOf(leagueId, from)

    private fun futureWindowMs(leagueId: String): Long =
        leagues.firstOrNull { it.id == leagueId }?.sport?.let { SportsSlateLogic.EXTENDED_WINDOWS[it] }
            ?: SportsSlateLogic.HOME_FUTURE_MS

    private fun resetHybrid() {
        matcher.reset()
    }

    private companion object {
        /** Requests a refresh may send itself when the matching loop is not running (4.6.5: up to 20 games, 4/min). */
        const val INLINE_REQUESTS = 2
    }
}
