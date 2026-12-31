package tv.own.owntv.features.sports.live

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** The read side of the Sports API the store needs (a seam for tests). */
interface SportsApi {
    suspend fun home(): SportsApiResult<SportsHomePayload>
    suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload>
    suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload>

    /** Device-side data changed (scheduled live feed): what to apply now, without a backend request. Null = nothing. */
    suspend fun deviceUpdate(): SportsDeviceUpdate? = null
}

/** Result of [SportsApi.deviceUpdate]. */
sealed interface SportsDeviceUpdate {
    /** Events whose shown state changed (merged by id, like a since-delta). */
    data class Events(val events: List<SportsEvent>) : SportsDeviceUpdate

    /** Device data must leave the screen: refresh now (the next delta reloads /home). */
    data object Reload : SportsDeviceUpdate

    /**
     * Device data must leave the screen and is removed locally at once, without the backend (which may be
     * unreachable): [restore] = the backend's own versions of overlaid events, [remove] = device-only games.
     * The store still refreshes now; the next successful delta reloads /home.
     */
    data class Revert(val restore: List<SportsEvent>, val remove: Set<String>) : SportsDeviceUpdate
}

fun SportsApiClient.asSportsApi(): SportsApi = object : SportsApi {
    override suspend fun home() = this@asSportsApi.home()
    override suspend fun eventsSince(cursor: String) = this@asSportsApi.eventsSince(cursor)
    override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) =
        this@asSportsApi.eventsForSport(sport, fromMs, toMs)
}

sealed interface SportsLiveState {
    /** First load in progress, nothing cached yet. */
    data object Loading : SportsLiveState

    /** Nothing cached and the API is unreachable / not returning JSON. */
    data object TemporarilyUnavailable : SportsLiveState

    /** Last-known-good data. [stale] = the most recent refresh failed (data kept, small notice shown). */
    data class Content(val slate: SportsSlate, val stale: Boolean) : SportsLiveState
}

/**
 * App-scoped (Koin single) in-memory Sports cache + refresh orchestration. Survives navigation, so
 * returning to Sports renders the last slate immediately; never persisted (cheap to rebuild).
 *
 *  - /sports/home on first load and every [HOME_RELOAD_MS] (popular[] and the window move with time);
 *  - /sports/events?since=<cursor> otherwise (overlapping cursor, merged by event id);
 *  - a 400 on since (cursor older than the backend allows) falls back to /sports/home;
 *  - a failure never replaces existing content.
 */
class SportsLiveStore(
    private val api: SportsApi,
    /**
     * GoatTV Test device feed still filling (some league never asked yet): refresh every [SportsRefreshPolicy.LIVE_MS]
     * instead of the idle 5 minutes, so its scores reach the screen within ~30 s. Always false in customer builds.
     */
    private val fastRefresh: () -> Boolean = { false },
    /** Counts-only log of device updates applied (timing measurements). */
    private val onDeviceApplied: (events: Int) -> Unit = {},
    /**
     * Longest wait before the next refresh so that the device-feed grant is renewed before it lapses (null = no
     * grant to keep). Without it an idle 5-minute refresh outlives the backend's 2-minute grant: device requests
     * stop in between and a remote "off" waits up to 5 minutes. Never shorter than [SportsRefreshPolicy.LIVE_MS].
     */
    private val renewWithinMs: () -> Long? = { null },
    /**
     * Where a refresh / device update does its work once the lock is held (production: [kotlinx.coroutines.Dispatchers.Default]).
     * Overlay, pairing, discovery, the team directory and the slate merge are CPU work over every event: on the main
     * thread they froze the Sports screen for seconds per device answer (4.6.6 perf). Empty = the caller's own context.
     */
    private val work: CoroutineContext = EmptyCoroutineContext,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow<SportsLiveState>(SportsLiveState.Loading)
    val state: StateFlow<SportsLiveState> = _state.asStateFlow()

    private val mutex = Mutex()
    // Written under [mutex] on [work]; read without it from the caller (the screen's loop on the main thread).
    @Volatile private var consecutiveFailures = 0
    @Volatile private var nextDueAtMs = 0L
    /** The provider asked us to wait (429 Retry-After): no early refresh before this. */
    @Volatile private var rateLimitedUntilMs = 0L

    /**
     * BUG-024: the last refresh failed (nothing shown, or stale data). The failure back-off grows to 10 minutes,
     * which is right for a backend that is down but wrong once the TV's network is back, so entering Sports, the
     * network returning and the Retry button refresh now instead. Never while the provider's Retry-After runs, never
     * while a refresh is already in flight (no duplicate request), and never when the last refresh worked.
     * Returns true when it refreshed.
     */
    suspend fun refreshNowIfFailing(): Boolean {
        if (consecutiveFailures == 0) return false
        if (clock() < rateLimitedUntilMs) return false
        if (mutex.isLocked) return false
        refresh()
        return true
    }

    /**
     * Sports came on screen while the device feed is still filling: refresh now rather than at the idle schedule.
     * Never while a Retry-After runs, a refresh is in flight, or the last refresh failed (the failure back-off rules).
     */
    fun refreshSoonIfFilling(): Boolean {
        if (!fastRefresh() || consecutiveFailures > 0 || clock() < rateLimitedUntilMs || mutex.isLocked) return false
        nextDueAtMs = minOf(nextDueAtMs, clock())
        return true
    }

    /** Milliseconds until the next refresh is due (0 = now). Lets a returning screen skip a redundant fetch. */
    fun millisUntilDue(): Long = (nextDueAtMs - clock()).coerceAtLeast(0)

    /** Performs one refresh (home or delta) and schedules the next one. Returns the delay until then. */
    // The lock is taken on the caller's thread first (as before: a check of [Mutex.isLocked] right after this call starts
    // sees it held, so Retry / network-back never start a second refresh), then the work moves to [work].
    suspend fun refresh(): Long = mutex.withLock { withContext(work) { refreshLocked() } }

    private suspend fun refreshLocked(): Long {
        val now = clock()
        val slate = (_state.value as? SportsLiveState.Content)?.slate
        val needsHome = slate == null || now - slate.homeLoadedAtMs >= HOME_RELOAD_MS
        var retryAfterMs = 0L

        val updated: SportsSlate? = if (needsHome) {
            when (val r = api.home()) {
                is SportsApiResult.Success -> withExtendedSports(SportsSlateLogic.fromHome(r.value, now, slate), slate, now)
                is SportsApiResult.RateLimited -> { retryAfterMs = r.retryAfterSeconds * 1000; null }
                else -> null
            }
        } else {
            when (val r = api.eventsSince(slate.cursor)) {
                is SportsApiResult.Success -> SportsSlateLogic.mergeDelta(slate, r.value, now)
                // Cursor too old / rejected: start over from /home rather than guessing.
                is SportsApiResult.Rejected -> (api.home() as? SportsApiResult.Success)?.let {
                    withExtendedSports(SportsSlateLogic.fromHome(it.value, now, slate), slate, now)
                }
                is SportsApiResult.RateLimited -> { retryAfterMs = r.retryAfterSeconds * 1000; null }
                is SportsApiResult.Unavailable -> null
            }
        }

        rateLimitedUntilMs = if (retryAfterMs > 0) now + retryAfterMs else 0L
        if (updated != null) {
            consecutiveFailures = 0
            _state.value = SportsLiveState.Content(updated, stale = false)
        } else {
            consecutiveFailures++
            _state.value = if (slate != null) SportsLiveState.Content(slate, stale = true) else SportsLiveState.TemporarilyUnavailable
        }

        val policyMs = SportsRefreshPolicy.nextDelayMs(updated ?: slate, consecutiveFailures, retryAfterMs, now)
        var delayMs = if (updated != null && retryAfterMs == 0L && fastRefresh()) minOf(policyMs, SportsRefreshPolicy.LIVE_MS) else policyMs
        if (updated != null && retryAfterMs == 0L) {
            renewWithinMs()?.let { delayMs = minOf(delayMs, it.coerceAtLeast(SportsRefreshPolicy.LIVE_MS)) }
        }
        nextDueAtMs = now + delayMs
        return delayMs
    }

    /**
     * Applies device-side feed data the moment it arrives ([SportsStatusFeed.revision]), between backend refreshes.
     * No backend request. Returns true when the loop must refresh now (device data has to leave the screen).
     */
    suspend fun applyDeviceUpdate(): Boolean = mutex.withLock { withContext(work) { applyDeviceUpdateLocked() } }

    private suspend fun applyDeviceUpdateLocked(): Boolean {
        val current = _state.value as? SportsLiveState.Content ?: return false
        return when (val u = api.deviceUpdate()) {
            null -> false
            SportsDeviceUpdate.Reload -> {
                nextDueAtMs = minOf(nextDueAtMs, clock())
                true
            }
            is SportsDeviceUpdate.Revert -> {
                _state.value = current.copy(slate = SportsSlateLogic.revertDevice(current.slate, u.restore, u.remove, clock()))
                nextDueAtMs = minOf(nextDueAtMs, clock())
                true
            }
            is SportsDeviceUpdate.Events -> {
                _state.value = current.copy(slate = SportsSlateLogic.mergeDevice(current.slate, u.events, clock()))
                onDeviceApplied(u.events.size)
                false
            }
        }
    }

    /**
     * Adds the longer fixture window of every extended-window sport that has an enabled league (one
     * request per sport, only alongside a /home reload — the since-feed keeps those events current in
     * between). A failed fetch keeps that sport's previously loaded events (last-known-good).
     */
    private suspend fun withExtendedSports(fresh: SportsSlate, previous: SportsSlate?, now: Long): SportsSlate {
        var result = fresh
        for (sport in SportsSlateLogic.extendedSports(fresh.leagues)) {
            // Back far enough for the sport's completed games (within the API's 14-day range).
            val from = now - SportsSlateLogic.extendedPastMs(sport)
            val to = now + (SportsSlateLogic.EXTENDED_WINDOWS[sport] ?: SportsSlateLogic.EXTENDED_FUTURE_MS)
            result = when (val r = api.eventsForSport(sport, from, to)) {
                is SportsApiResult.Success -> SportsSlateLogic.mergeExtended(result, r.value.events, now)
                else -> SportsSlateLogic.carryOverSport(result, previous, sport, now)
            }
        }
        return result
    }

    companion object {
        const val HOME_RELOAD_MS = 10 * 60_000L
    }
}

/**
 * 4.6.6 perf: device answers that arrive close together are applied as one pass. The first is applied at once; any
 * arriving while a pass runs or within [minSpacingMs] after it are merged into one pass at the end of that spacing
 * (the latest value wins: each pass reads everything the feed holds, so nothing is lost).
 */
internal suspend fun <T> kotlinx.coroutines.flow.Flow<T>.collectPaced(minSpacingMs: Long, action: suspend (T) -> Unit) {
    conflate().collect {
        action(it)
        delay(minSpacingMs)
    }
}

/** Shortest gap between two device-update passes on the Sports screen ([collectPaced]). */
const val DEVICE_APPLY_MIN_SPACING_MS = 2_000L

/** Foreground refresh cadence (pure, unit-tested). */
internal object SportsRefreshPolicy {
    const val LIVE_MS = 30_000L
    const val STARTING_SOON_MS = 60_000L
    const val IDLE_MS = 5 * 60_000L
    const val MAX_BACKOFF_MS = 10 * 60_000L
    private const val SOON_WINDOW_MS = 30 * 60_000L
    private const val LATE_START_GRACE_MS = 20 * 60_000L

    fun baseDelayMs(slate: SportsSlate?, nowMs: Long): Long {
        val events = slate?.eventsById?.values ?: return STARTING_SOON_MS
        if (events.any { it.status == SportsEventStatus.LIVE || it.status == SportsEventStatus.DELAYED }) return LIVE_MS
        val startingSoon = events.any {
            it.status == SportsEventStatus.SCHEDULED &&
                it.startTimeMs in (nowMs - LATE_START_GRACE_MS)..(nowMs + SOON_WINDOW_MS)
        }
        return if (startingSoon) STARTING_SOON_MS else IDLE_MS
    }

    fun nextDelayMs(slate: SportsSlate?, consecutiveFailures: Int, retryAfterMs: Long, nowMs: Long): Long {
        val base = baseDelayMs(slate, nowMs)
        val backoff = if (consecutiveFailures <= 0) base
        else (base * (1L shl consecutiveFailures.coerceAtMost(4))).coerceAtMost(MAX_BACKOFF_MS).coerceAtLeast(LIVE_MS)
        return maxOf(backoff, retryAfterMs)
    }
}
