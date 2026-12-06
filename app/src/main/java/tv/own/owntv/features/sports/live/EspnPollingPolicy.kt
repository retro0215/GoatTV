package tv.own.owntv.features.sports.live

/**
 * What the Sports screen shows right now, for the device feed's adaptive polling ([EspnPollingPolicy]).
 * Set only by [SportsEventsViewModel.runWhileVisible]: [visible] while the Sports screen is composed and the app is
 * started; [leagues] = leagues of the game in the preview pane / Game Center / open detail panel.
 */
object SportsFeedFocus {
    @Volatile var visible: Boolean = false
    @Volatile var leagues: Set<String> = emptySet()

    /** Tests only. */
    internal fun reset() {
        visible = false
        leagues = emptySet()
    }
}

/**
 * Adaptive per-league request interval for the device-side ESPN feed (plans/device-espn-adaptive-polling.md).
 * Decided from that league's latest answer, and whether the league is on screen:
 *
 * | league state                     | in view | not in view |
 * |----------------------------------|---------|-------------|
 * | a game live (or past its start)  | 30 s    | 120 s       |
 * | a game starting within 30 min    | 60 s    | 5 min       |
 * | a game later (within 24 h)       | 15 min  | 30 min      |
 * | only finished / nothing upcoming | 60 min (new-game discovery) |
 * | no answer yet / last one failed  | 20 s    | 60 s        |
 */
object EspnPollingPolicy {
    const val LIVE_IN_VIEW_MS = 30_000L
    const val LIVE_MS = 120_000L
    const val SOON_IN_VIEW_MS = 60_000L
    const val SOON_MS = 5 * 60_000L
    const val LATER_IN_VIEW_MS = 15 * 60_000L
    const val LATER_MS = 30 * 60_000L
    const val QUIET_MS = 60 * 60_000L
    const val NO_DATA_IN_VIEW_MS = 20_000L
    const val NO_DATA_MS = 60_000L
    private const val SOON_WINDOW_MS = 30 * 60_000L
    private const val LATER_WINDOW_MS = 24 * 3_600_000L
    /** A game this long past its start with no final state yet is not treated as live any more. */
    private const val LIVE_MAX_AGE_MS = 8 * 3_600_000L

    fun intervalMs(matches: List<NativeSportsMatch>?, inView: Boolean, now: Long): Long {
        if (matches == null) return if (inView) NO_DATA_IN_VIEW_MS else NO_DATA_MS
        val live = matches.any {
            it.state == NativeMatchState.IN || it.state == NativeMatchState.DELAYED ||
                (it.state == NativeMatchState.PRE && it.startTimeMs <= now && now - it.startTimeMs < LIVE_MAX_AGE_MS)
        }
        if (live) return if (inView) LIVE_IN_VIEW_MS else LIVE_MS
        val upcoming = matches.filter { it.state == NativeMatchState.PRE && it.startTimeMs > now }
        if (upcoming.any { it.startTimeMs - now <= SOON_WINDOW_MS }) return if (inView) SOON_IN_VIEW_MS else SOON_MS
        if (upcoming.any { it.startTimeMs - now <= LATER_WINDOW_MS }) return if (inView) LATER_IN_VIEW_MS else LATER_MS
        return QUIET_MS
    }
}

/**
 * Device request budget for the ESPN feed: a token bucket, [perMinute] tokens a minute, at most [burst] saved.
 * A request beyond it waits for the next refresh that finds a token (in-view leagues are asked first).
 */
class EspnRequestBudget(
    private val perMinute: Int = 6,
    private val burst: Int = 3,
    private val unlimited: Boolean = false,
) {
    /** Credit in token-milliseconds x perMinute (one token = 60_000 units): exact integer arithmetic. */
    private var credit = burst * TOKEN
    private var lastMs = Long.MIN_VALUE

    @Synchronized
    fun tryTake(now: Long): Boolean {
        if (unlimited) return true
        if (lastMs != Long.MIN_VALUE && now > lastMs) credit = minOf(burst * TOKEN, credit + (now - lastMs) * perMinute)
        if (lastMs == Long.MIN_VALUE || now > lastMs) lastMs = now
        if (credit < TOKEN) return false
        credit -= TOKEN
        return true
    }

    companion object {
        private const val TOKEN = 60_000L
        /** No limit (the feed's behaviour before adaptive polling; tests). */
        val Unlimited = EspnRequestBudget(unlimited = true)
    }
}
