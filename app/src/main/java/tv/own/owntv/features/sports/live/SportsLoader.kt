package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 4.6.7 Sports background initialization (owner 18 Dec 2026): the one driver of Sports loading.
 *
 * Before 4.6.7 the Sports screen ran the loading itself (backend refresh, the device ESPN scheduler, channel matching),
 * so nothing loaded until a customer opened Sports. Now this app-scoped loader owns that work, and two holders ask
 * for it:
 *  - [runForeground]: the Sports screen while it is visible: exactly the 4.6.6 behaviour (live scores keep updating,
 *    also next to Sports' own small preview);
 *  - [runBackground]: the main screen, from shortly after it is ready while the app is started: the FIRST FILL only
 *    (the backend slate, today / yesterday / tomorrow of every active league, each soccer competition's next match
 *    day, and the channel match of those games), then it stops. It waits while any video plays ([playbackActive]:
 *    player, previews, Multiscreen, Rooms, trailers) and goes on where it stopped once playback has been quiet for
 *    [RESUME_QUIET_MS]: nothing is cancelled or restarted (a request already on the wire finishes and is kept).
 *
 * There is only ever one engine job, whichever holders run. Requests, their order and their limits are the feed's and
 * the store's own (the shared 6 per minute ESPN budget, the grant, the remote settings): background loading only lets
 * the same requests start before Sports is opened. With no device-feed grant only the backend slate is loaded.
 *
 * Holders call from the main thread; the engine works on [scope] (production: an app-wide main-thread scope; the
 * feed, matcher and store move their own work off it).
 */
class SportsLoader(
    private val store: SportsLiveStore,
    private val scope: CoroutineScope,
    private val isOnline: Flow<Boolean> = emptyFlow(),
    private val playbackActive: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    /** The device feed may run (grant) / is in GoatTV Test fixture mode: production wiring reads [SportsFeedFlags]. */
    private val network: () -> Boolean = SportsFeedFlags::network,
    private val fixtures: () -> Boolean = SportsFeedFlags::fixtures,
    private val feedFillPending: () -> Boolean = SportsFeedWiring::feedFillPending,
    private val matchFirstPassPending: () -> Boolean = SportsFeedWiring::matchFirstPassPending,
    private val runScheduler: suspend () -> Unit = SportsFeedWiring::runScheduler,
    private val runMatcher: suspend () -> Unit = SportsFeedWiring::runMatcher,
    private val revisions: () -> Flow<Long> = { merge(SportsFeedWiring.revisions(), SportsFeedWiring.matchRevisions()) },
    private val flushFeed: suspend () -> Unit = SportsFeedWiring::flushFeed,
    private val focus: SportsFeedFocus = SportsFeedFocus,
    private val log: (String) -> Unit = SportsTiming::loader,
) {
    private var foreground = 0
    private var background = false
    private var engine: Job? = null

    /** The first fill finished (or ran out of time) in this process: background loading never starts again. */
    @Volatile var fillDone: Boolean = false
        private set

    /** Backend refreshes made by the engine (each renews the device-feed grant when the backend gives one). */
    @Volatile private var refreshes = 0

    /** Wakes the refresh loop after a refresh made outside it (Retry, network back), so it never repeats one. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Sports is on screen: runs until cancelled. A background fill already running hands over without a restart. */
    suspend fun runForeground() {
        foreground++
        log("foreground on")
        update()
        try {
            // BUG-024: back on screen after a failure (TV wake, Wi-Fi just back): try now, not after the back-off.
            if (store.refreshNowIfFailing()) wake.trySend(Unit)
            // GoatTV Test device feed not filled yet: ask now, so the league in view appears first and quickly.
            if (store.refreshSoonIfFilling()) wake.trySend(Unit)
            awaitCancellation()
        } finally {
            foreground--
            log("foreground off")
            update()
        }
    }

    /**
     * The main screen is ready and the app started: the first fill runs in the background until it is done, the app
     * stops (cancelled) or [MAX_BACKGROUND_MS] of loading time is used. [sportsShown]: this profile shows Sports.
     */
    suspend fun runBackground(sportsShown: Boolean, startDelayMs: Long = START_DELAY_MS) {
        if (!sportsShown || fillDone) return
        // Never compete with the first screen: its data, focus and first frames come first.
        delay(startDelayMs)
        background = true
        log("background start")
        update()
        var quietSinceMs = clock() - RESUME_QUIET_MS
        var lastTickMs = clock()
        var activeMs = 0L
        // Starts held: the first pass below releases it at once unless a video is already playing.
        var held = true
        // The fill is judged only on a backend answer newer than the last pause: a long pause lets the device-feed
        // grant lapse, and "no grant" must not be read as "this brand has no device feed" (onn, 18 Dec 2026).
        var judgeAfter = refreshes
        var reason = "cap"
        try {
            while (true) {
                val now = clock()
                val playing = playbackActive()
                if (playing) quietSinceMs = now
                val hold = playing || now - quietSinceMs < RESUME_QUIET_MS
                if (hold != held) {
                    held = hold
                    focus.background = !hold
                    log(if (hold) "background pause" else "background run")
                    // Nothing is lost if the device-feed grant lapses during a long playback: unsaved answers go to disk.
                    if (hold) withContext(NonCancellable) { runCatching { flushFeed() } } else { judgeAfter = refreshes; wake.trySend(Unit) }
                }
                if (!hold) {
                    activeMs += (now - lastTickMs).coerceIn(0, TICK_MS * 4)
                    if (firstFillDone(confirmed = refreshes > judgeAfter)) { reason = "done"; break }
                    if (activeMs >= MAX_BACKGROUND_MS) break
                }
                lastTickMs = now
                delay(TICK_MS)
            }
            // Let the last answers reach the slate (device updates are applied at most every 2 s).
            delay(SETTLE_MS)
            fillDone = true
            log("background end reason=$reason activeS=${activeMs / 1000}")
        } finally {
            background = false
            focus.background = false
            update()
        }
    }

    /**
     * The backend slate is loaded and every first device request was made, or there is no device feed to fill.
     * "No device feed" counts only when [confirmed] by a backend refresh made since the last pause: before that, a
     * missing grant may just have lapsed during playback (the refresh renews it).
     */
    private fun firstFillDone(confirmed: Boolean): Boolean {
        if (store.state.value !is SportsLiveState.Content) return false
        if (fixtures()) return true
        if (!network()) return confirmed
        return !feedFillPending() && !matchFirstPassPending()
    }

    /** Starts the one engine job when a holder needs it, cancels it when none does (main thread). */
    private fun update() {
        val want = foreground > 0 || background
        val running = engine?.isActive == true
        if (want && !running) {
            log("engine start")
            engine = scope.launch { runEngine() }
        } else if (!want && running) {
            log("engine stop")
            engine?.cancel()
            engine = null
        }
    }

    /** One engine job: the backend refresh loop, the device ESPN scheduler, channel matching and device updates. */
    private suspend fun runEngine() = coroutineScope {
        // Device ESPN scores: their own request scheduler (only while Sports is loading; it works off the main thread).
        launch { runScheduler() }
        // 4.6.6 MATCH-LATENCY: channel matching runs on its own queue (never inside a backend refresh). Started at once
        // (before the first refresh below), so a refresh never sends match requests itself.
        launch(start = CoroutineStart.UNDISPATCHED) { runMatcher() }
        // Every stored answer is applied at once, paced (answers close together are one pass), off the main thread.
        launch { revisions().collectPaced(DEVICE_APPLY_MIN_SPACING_MS) { if (store.applyDeviceUpdate()) wake.trySend(Unit) } }
        // The moment the network returns while refreshes are failing (a change only; not the current value).
        launch {
            isOnline.distinctUntilChanged().drop(1).filter { it }
                .collect { if (store.refreshNowIfFailing()) wake.trySend(Unit) }
        }
        while (true) {
            // Background fill held for playback: no backend refresh either (it resumes on the same schedule).
            if (!focus.loading()) {
                withTimeoutOrNull(TICK_MS) { wake.receive() }
                continue
            }
            val wait = store.millisUntilDue()
            if (wait > 0) {
                // A refresh made in between (Retry, network back) moves the schedule: wake and re-read it.
                withTimeoutOrNull(minOf(wait, TICK_MS * 5)) { wake.receive() }
                continue
            }
            store.refresh()
            // Only an answer confirms anything: after a failed refresh a missing grant may still be a lapsed one.
            if ((store.state.value as? SportsLiveState.Content)?.stale == false) refreshes++
        }
    }

    /** BUG-024: the Retry button on "temporarily unavailable". */
    suspend fun retryNow() {
        if (store.refreshNowIfFailing()) wake.trySend(Unit)
    }

    companion object {
        /** After the main screen is composed, before the background fill starts. */
        const val START_DELAY_MS = 6_000L
        /** Playback must have stopped this long before the background fill goes on (channel zapping is not quiet). */
        const val RESUME_QUIET_MS = 5_000L
        /** Most loading time (playback pauses excluded) the background fill may use in one process. */
        const val MAX_BACKGROUND_MS = 20 * 60_000L
        const val TICK_MS = 1_000L
        const val SETTLE_MS = 3_000L
    }
}
