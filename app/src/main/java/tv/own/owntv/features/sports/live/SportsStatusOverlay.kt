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
        return events.map { e -> pairs[e.id]?.let { apply(e, it, withSchedule) } ?: e }
    }

    /**
     * GoatTV event id → its uniquely paired native match. TV-listings (catalog) games pair too (R3, owner 14 Dec 2026),
     * within [START_TOLERANCE_MS] only. Two passes: first every candidate within [START_TOLERANCE_MS] (as before); then,
     * for events and matches that had NO candidate in the first pass, stale cards within [STALE_PAIR_MS] whose state the
     * feed is ahead of (R5). The second pass never steals a game that has a near candidate (MLB doubleheaders: game 2's
     * scheduled card is not paired with game 1's final).
     */
    internal fun pair(events: List<SportsEvent>, matches: List<NativeSportsMatch>): Map<String, NativeSportsMatch> {
        val candidates = events.filter { it.isTeamEvent && it.fight == null && it.leagueId in NativeLeagueMap.supportedLeagueIds }
            .groupBy { it.leagueId }
        if (candidates.isEmpty()) return emptyMap()
        val nearByEvent = HashMap<String, MutableList<NativeSportsMatch>>()
        val nearByMatch = HashMap<NativeSportsMatch, MutableList<String>>()
        val farByEvent = HashMap<String, MutableList<NativeSportsMatch>>()
        val farByMatch = HashMap<NativeSportsMatch, MutableList<String>>()
        for (m in matches) {
            val league = NativeLeagueMap.goatLeagueId(m.leagueSlug) ?: continue
            for (e in candidates[league].orEmpty()) {
                val gap = abs(e.startTimeMs - m.startTimeMs)
                if (gap > STALE_PAIR_MS) continue
                if (!sameTeam(e.home!!, m.home) || !sameTeam(e.away!!, m.away)) continue
                if (gap <= START_TOLERANCE_MS) {
                    nearByEvent.getOrPut(e.id) { mutableListOf() }.add(m)
                    nearByMatch.getOrPut(m) { mutableListOf() }.add(e.id)
                } else if (!e.isListingOnly && feedAhead(e.status, statusOf(m.state))) {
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

    /** The feed's state is ahead of the backend card's: SCHEDULED/UNKNOWN → LIVE/DELAYED/FINAL, or LIVE/DELAYED → FINAL. */
    internal fun feedAhead(backend: SportsEventStatus, feed: SportsEventStatus): Boolean = isPlayState(feed) && rank(feed) > rank(backend)

    private fun isPlayState(s: SportsEventStatus): Boolean =
        s == SportsEventStatus.LIVE || s == SportsEventStatus.DELAYED || s == SportsEventStatus.FINAL

    internal fun apply(e: SportsEvent, m: NativeSportsMatch, withSchedule: Boolean = false): SportsEvent? {
        if (e.status == SportsEventStatus.FINAL || e.status == SportsEventStatus.CANCELED || e.status == SportsEventStatus.POSTPONED) return null
        val target = statusOf(m.state)
        if (rank(target) < rank(e.status)) return null
        val listing = e.isListingOnly
        // ESPN wins for live / final status (owner rule): a forward move to a play state is never refused as "older".
        val forward = feedAhead(e.status, target)
        if (!forward && !listing && m.updatedAtMs <= e.updatedAtMs) return null
        if ((target == SportsEventStatus.POSTPONED || target == SportsEventStatus.CANCELED) && e.status != SportsEventStatus.SCHEDULED && e.status != SportsEventStatus.UNKNOWN) return null
        val scored = target == SportsEventStatus.LIVE || target == SportsEventStatus.FINAL || target == SportsEventStatus.DELAYED
        // ESPN's official start: always for a TV-listings game (R3) and for a forward state move (R5); otherwise only for
        // a game that has not started (hybrid, withSchedule).
        val moveStart = listing || forward ||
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
): SportsApi = StatusOverlaySportsApi(this, feed, enabled, clock, feedTimeoutMs, discover, linker, linking, onActiveLeagues, onRef, onLiveLeagues, teams, onDiscovery, onPairing)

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
    private val links = HashMap<String, Link>()
    private val linkAttempts = HashMap<String, Long>()

    /** [revision]: the feed's [SportsStatusFeed.revision] when read (a scheduled feed's new answer forces a re-read). */
    private class FeedCache(val leagues: Set<String>, val atMs: Long, val matches: List<NativeSportsMatch>, val revision: Long? = null)
    /** A backend answer for one discovered game, valid while the game's request [key] is unchanged. */
    private class Link(val answer: SportsLinkAnswer, val atMs: Long, val ttlMs: Long, val key: String)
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
            apiEvents.clear(); emitted.clear(); supplemental.clear(); loadedUntil.clear()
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
                it.id !in foundIds && it.id !in apiEvents && it.startTimeMs >= now - SportsSlateLogic.HOME_PAST_MS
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
        val changedDevice = if (!hybrid) emptyList()
        else discovered(now, null, askBackend = false).orEmpty().filter { supplemental[it.id] != it }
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
        apiEvents.values.removeAll { it.startTimeMs < now - SportsSlateLogic.HOME_PAST_MS }
        val out = overlaid(events, hybrid)
        out.forEach { emitted[it.id] = it }
        return out
    }

    private suspend fun overlaid(events: List<SportsEvent>, hybrid: Boolean): List<SportsEvent> {
        if (events.none { it.leagueId in NativeLeagueMap.supportedLeagueIds }) return events
        val matches = feedMatches(clock(), events.map { it.leagueId }) ?: return events
        // Pairing is CPU work over every event × game: never on the caller's (main) thread, and done once.
        val (pairs, out) = withContext(Dispatchers.Default) {
            val p = SportsStatusOverlay.pair(events, matches)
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
        // Games read back from the persistent cache carry no broadcasts: they never add or link games.
        val matches = feedMatches(now, emptyList())?.filter { it.cachedAtMs == null } ?: return null
        val from = now - SportsSlateLogic.HOME_PAST_MS
        val windows = loadedUntil.filterKeys { only == null || it in only }.mapValues { (_, until) -> from..until }
        val known = apiEvents.values.toList()
        val dropped = ArrayList<SportsDroppedGame>()
        val found = withContext(Dispatchers.Default) { SportsHybridDiscovery.discover(known, matches, windows, now) { m, id, why ->
            dropped += SportsDroppedGame(m, NativeLeagueMap.goatLeagueId(m.leagueSlug), id, why.name)
        } }
        lastDropped = dropped
        onDiscovery(dropped)
        val out = withTeams(SportsChannelMatch.withoutConflicts(linked(found, now, askBackend).distinctBy { it.id }, apiEvents.values), now, askBackend)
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

    /** [askBackend] false: only answers already held are used (a device-only update never calls the backend). */
    private suspend fun linked(found: List<SportsHybridDiscovery.Discovered>, now: Long, askBackend: Boolean = true): List<SportsEvent> {
        if (found.isEmpty()) return emptyList()
        if (linker === SportsDiscoveryLinker.None || !linking()) {
            resetHybrid() // switched off: every discovered game goes back to its plain device event
        } else {
            links.values.removeAll { now - it.atMs > it.ttlMs }
            linkAttempts.values.removeAll { now - it > LINK_TTL_MS }
            val pending = if (!askBackend) emptyList() else found.filter { d ->
                links[d.event.id]?.key != linkKey(d.match) && linkAttempts[d.event.id].let { it == null || now - it >= LINK_RETRY_MS }
            }.take(MAX_LINK_BATCH)
            if (pending.isNotEmpty()) {
                pending.forEach { linkAttempts[it.event.id] = now }
                val answer = try {
                    withTimeoutOrNull(feedTimeoutMs) { linker.link(pending.map { SportsLinkCandidate(it.event, it.match) }) }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                    null
                }
                for (d in pending) {
                    val a = answer?.get(d.event.id) ?: continue
                    val key = linkKey(d.match)
                    links[d.event.id] = when (a) {
                        is SportsLinkAnswer.Stored ->
                            if (SportsHybridDiscovery.acceptsLink(d.event, a.event)) Link(a, now, LINK_TTL_MS, key)
                            else Link(SportsLinkAnswer.Channels(emptyList()), now, CHANNELS_TTL_MS, key) // not plainly the same game
                        is SportsLinkAnswer.Channels -> Link(a, now, CHANNELS_TTL_MS, key)
                        SportsLinkAnswer.Unresolvable -> Link(a, now, LINK_TTL_MS, key)
                    }
                }
            }
        }
        return found.mapNotNull { d ->
            onRef(d.event.id, d.match)
            // An answer for an earlier start / teams / broadcasts is not applied (the game is asked again).
            when (val a = links[d.event.id]?.takeIf { it.key == linkKey(d.match) }?.answer) {
                is SportsLinkAnswer.Stored ->
                    if (a.event.id in apiEvents) null // the backend already returned it itself
                    else (SportsStatusOverlay.apply(a.event, d.match, withSchedule = true) ?: a.event).also { onRef(it.id, d.match) }
                // Same dev_ id; refs are verified locally (SportsChannelResolver) before anything is offered.
                is SportsLinkAnswer.Channels -> if (a.refs.isEmpty()) d.event else d.event.copy(channels = a.refs)
                SportsLinkAnswer.Unresolvable, null -> d.event
            }
        }
    }

    /** What a channel answer depends on: a changed start, team or broadcast list asks again. */
    private fun linkKey(m: NativeSportsMatch): String =
        listOf(m.leagueSlug, m.startTimeMs, m.home.displayName, m.away.displayName, m.detail == "TBD", m.broadcasts).toString()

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
            val from = now - SportsSlateLogic.HOME_PAST_MS - SportsStatusOverlay.START_TOLERANCE_MS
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

    private fun futureWindowMs(leagueId: String): Long =
        leagues.firstOrNull { it.id == leagueId }?.sport?.let { SportsSlateLogic.EXTENDED_WINDOWS[it] }
            ?: SportsSlateLogic.HOME_FUTURE_MS

    private fun resetHybrid() {
        links.clear(); linkAttempts.clear()
    }

    private companion object {
        const val LINK_TTL_MS = 30 * 60_000L
        /** Channel answers (matched / none): kept 10 min (contract v1, Android rule 5). */
        const val CHANNELS_TTL_MS = 10 * 60_000L
        const val LINK_RETRY_MS = 5 * 60_000L
        const val MAX_LINK_BATCH = 20
    }
}
