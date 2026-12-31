package tv.own.owntv.features.sports.live

/**
 * What the Sports screen shows right now, for the device feed's adaptive polling ([EspnPollingPolicy]).
 * Set by [SportsEventsViewModel.runWhileVisible]: [visible] while the Sports screen is composed and the app is
 * started; [leagues] = leagues of the game in the preview pane / Game Center / open detail panel and of the focused
 * row (4.6.7: the selected sport first). [background] is set by [SportsLoader].
 */
object SportsFeedFocus {
    @Volatile var visible: Boolean = false
    /**
     * 4.6.7 background initialization: the first fill runs while Sports is not on screen (the app started, the main screen
     * ready, no video playing). [SportsLoader] alone sets it.
     */
    @Volatile var background: Boolean = false
    @Volatile var leagues: Set<String> = emptySet()

    /** Device requests (ESPN scores, channel matching) may be sent now: Sports on screen, or the background fill. */
    fun loading(): Boolean = visible || background
    /** Leagues with backend games in the loaded window (set by the overlay); null until the first /home. */
    @Volatile var activeLeagues: Set<String>? = null
    /** The feed still has active league-days it has never asked (set by the feed): the store refreshes faster. */
    @Volatile var populating: Boolean = true
    /** Leagues whose backend games look live now (set by the overlay): asked first while the feed fills. */
    @Volatile var liveLeagues: Set<String> = emptySet()
    /**
     * Per league, what the device feed knows about the days the screen needs (set by the feed). Empty while there is
     * no device feed (no grant, customer build without it): the empty-row wording then follows the backend alone.
     */
    val leagueStatus = kotlinx.coroutines.flow.MutableStateFlow<Map<String, SportsFeedLeagueStatus>>(emptyMap())

    /** Tests only. */
    internal fun reset() {
        visible = false
        background = false
        leagues = emptySet()
        activeLeagues = null
        populating = true
        liveLeagues = emptySet()
        leagueStatus.value = emptyMap()
    }
}

/**
 * The device feed's knowledge of one league over the days the screen needs (yesterday / today / tomorrow, or a
 * card league's event days), for the empty-row wording ([SportsSlateLogic.emptyReason]):
 *  - [LOADING]: a needed day has no answer yet and is waiting for (or on) its first request;
 *  - [ANSWERED]: every needed day has a successful answer that is still current;
 *  - [STALE]: every needed day has an answer, but one is older than a current answer may be (read back from the
 *    persistent cache, or the latest refresh failed); a refresh is under way;
 *  - [FAILED]: a needed day has no answer and its request failed (or ESPN refused this device); retried automatically.
 */
enum class SportsFeedLeagueStatus { LOADING, ANSWERED, STALE, FAILED }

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

    fun intervalMs(matches: List<NativeSportsMatch>?, inView: Boolean, now: Long): Long =
        intervalMs(matches, inView, now, SportsFeedConfig.DEFAULT)

    /** The same table with [c]'s (validated, remotely adjustable, never shorter than the defaults) intervals. */
    fun intervalMs(matches: List<NativeSportsMatch>?, inView: Boolean, now: Long, c: SportsFeedConfig): Long {
        if (matches == null) return if (inView) c.noDataInViewMs else c.noDataMs
        if (isLive(matches, now)) return if (inView) c.liveInViewMs else c.liveMs
        val upcoming = matches.filter { it.state == NativeMatchState.PRE && it.startTimeMs > now }
        if (upcoming.any { it.startTimeMs - now <= SOON_WINDOW_MS }) return if (inView) c.soonInViewMs else c.soonMs
        if (upcoming.any { it.startTimeMs - now <= LATER_WINDOW_MS }) return if (inView) c.laterInViewMs else c.laterMs
        return c.quietMs
    }

    /** A game in progress (or past its start without a final state, for up to 8 h). */
    fun isLive(matches: List<NativeSportsMatch>, now: Long): Boolean = matches.any {
        it.state == NativeMatchState.IN || it.state == NativeMatchState.DELAYED ||
            (it.state == NativeMatchState.PRE && it.startTimeMs <= now && now - it.startTimeMs < LIVE_MAX_AGE_MS)
    }
}

/**
 * Everything every device ESPN request shares (scoreboard feed and Game Center summaries): the one [budget]
 * (6 a minute), the refusal stop (401/403: nothing more for the rest of the process) and the 429 back-off.
 *
 * Game Stats priority (owner 14 Dec 2026): a summary the viewer asked for (the focused game's Game Center, Game
 * Details / Game stats) goes before routine scoreboard refreshes, without raising the total rate:
 *  - the scheduled scoreboard always leaves [INTERACTIVE_RESERVE] token in the bucket once today's leagues are in
 *    ([scoreboardKeep] with a reserve), so a summary usually finds a token at once;
 *  - while a summary waits for a token ([beginInteractive] .. [endInteractive]) the scoreboard takes none at all
 *    ([YIELD]), so the next token that frees is the summary's; the scoreboard is woken when it is done.
 */
class EspnAccess(val budget: EspnRequestBudget = EspnRequestBudget.Unlimited) {
    @Volatile var refused: Boolean = false
        private set
    @Volatile var backoffUntilMs: Long = 0L
        private set
    /** Last time an open Game Center asked for a summary: the scoreboard then leaves it one token. */
    @Volatile private var detailWantedAtMs: Long = Long.MIN_VALUE
    /** Summaries waiting for a token right now: the scoreboard yields every token to them meanwhile. */
    private val interactiveWaiting = java.util.concurrent.atomic.AtomicInteger(0)
    /** Called when the last waiting summary is done (the scheduled scoreboard wakes at once instead of at its next retry). */
    @Volatile var onInteractiveDone: (() -> Unit)? = null

    fun blocked(now: Long): Boolean = refused || now < backoffUntilMs

    /** Records an answer's status: 401/403 refuse for good, 429 backs off (Retry-After, at least [minBackoffMs]). */
    fun onStatus(code: Int, retryAfterSeconds: Long?, now: Long, minBackoffMs: Long) {
        when (code) {
            401, 403 -> refused = true
            429 -> backoffUntilMs = now + maxOf(minBackoffMs, (retryAfterSeconds ?: 0L) * 1000)
        }
    }

    fun detailWanted(now: Long) { detailWantedAtMs = now }

    /** A viewer-requested summary is waiting for a token: the scoreboard takes none until [endInteractive]. */
    fun beginInteractive() { interactiveWaiting.incrementAndGet() }

    fun endInteractive() {
        if (interactiveWaiting.decrementAndGet() <= 0) {
            interactiveWaiting.set(0)
            runCatching { onInteractiveDone?.invoke() }
        }
    }

    val interactivePending: Boolean get() = interactiveWaiting.get() > 0

    /**
     * Tokens the scoreboard must leave in the bucket: everything ([YIELD]) while a viewer-requested summary waits;
     * otherwise none while [loading] today's leagues, else the larger of [reserve] and one for a Game Center that asked
     * within the last minute -- never so many that the scoreboard could not run at the current burst.
     */
    fun scoreboardKeep(now: Long, loading: Boolean = false, reserve: Int = 0): Int {
        if (interactivePending) return YIELD
        if (loading) return 0
        val recent = detailWantedAtMs != Long.MIN_VALUE && now - detailWantedAtMs in 0 until 60_000L
        val want = maxOf(reserve, if (recent) 1 else 0)
        return want.coerceAtMost((budget.burstNow() - 1).coerceAtLeast(0))
    }

    companion object {
        /** A scoreboard "keep" no bucket can satisfy: it takes nothing while a summary waits. */
        const val YIELD = 1_000
        /** Tokens the scheduled scoreboard always leaves for a viewer-requested summary (after today's first answers). */
        const val INTERACTIVE_RESERVE = 1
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
    /**
     * Remote reduction ([SportsFeedConfig.perMinute] / [SportsFeedConfig.burst]); applied only below the
     * constructor's ceiling, so it can never raise the rate.
     */
    private val limits: () -> Pair<Int, Int> = { perMinute to burst },
) {
    /** Credit in token-milliseconds x perMinute (one token = 60_000 units): exact integer arithmetic. */
    private var credit = burst * TOKEN
    private var lastMs = Long.MIN_VALUE

    private fun rate(): Pair<Int, Int> {
        val (p, b) = runCatching(limits).getOrDefault(perMinute to burst)
        return p.coerceIn(1, perMinute) to b.coerceIn(1, burst)
    }

    private fun refill(now: Long, rate: Pair<Int, Int>) {
        if (lastMs != Long.MIN_VALUE && now > lastMs) credit = minOf(rate.second * TOKEN, credit + (now - lastMs) * rate.first)
        credit = minOf(credit, rate.second * TOKEN) // a lowered burst applies at once
        if (lastMs == Long.MIN_VALUE || now > lastMs) lastMs = now
    }

    /** Takes one token; [keep] tokens must remain afterwards (a token held back for an open Game Center). */
    @Synchronized
    fun tryTake(now: Long, keep: Int = 0): Boolean {
        if (unlimited) return true
        refill(now, rate())
        if (credit < (1 + keep.coerceAtLeast(0)) * TOKEN) return false
        credit -= TOKEN
        return true
    }

    /** The burst in force now (remote reductions applied); [Int.MAX_VALUE] when unlimited. */
    @Synchronized
    fun burstNow(): Int = if (unlimited) Int.MAX_VALUE else rate().second

    /** Milliseconds until [tryTake] with [keep] can succeed (0 = now; [Long.MAX_VALUE] = never at this burst). Takes nothing. */
    @Synchronized
    fun millisUntilToken(now: Long, keep: Int = 0): Long {
        if (unlimited) return 0L
        val rate = rate()
        refill(now, rate)
        val need = (1 + keep.coerceAtLeast(0)) * TOKEN
        if (need > rate.second * TOKEN) return Long.MAX_VALUE
        if (credit >= need) return 0L
        return (need - credit + rate.first - 1) / rate.first
    }

    companion object {
        private const val TOKEN = 60_000L
        /** No limit (the feed's behaviour before adaptive polling; tests). */
        val Unlimited = EspnRequestBudget(unlimited = true)
    }
}
