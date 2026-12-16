package tv.own.owntv.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Playback reliability (Firestick report): the screen is kept on by ONE owner for every surface that plays video, and
 * a movie or episode survives more than one dropped connection. Neither is claimed as the cause of the customer
 * reports; they close confirmed gaps: the Live TV preview pane held nothing, an ExoPlayer rebuffer dropped the flag
 * (then the TV could sleep at once if the remote had been idle), and a VOD gave up on its second drop.
 */

/**
 * A small bounded history of keep-awake and reconnect events for the exported playback report. No URL, title or
 * credential is ever passed in; each line is redacted once more anyway. Identical consecutive lines are kept once.
 */
object PlaybackSessionLog {
    const val MAX_LINES = 80
    private val lines = ArrayDeque<String>()
    private var last: String? = null
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** Also forwarded here when set (the app points it at the live diagnostics ring). */
    @Volatile var mirror: ((String) -> Unit)? = null

    @Synchronized fun event(text: String) {
        val safe = runCatching { tv.own.owntv.core.diagnostics.SensitiveText.redact(text) }.getOrDefault(text)
        if (safe == last) return
        last = safe
        lines.addLast("${stamp.format(Date())} $safe")
        while (lines.size > MAX_LINES) lines.removeFirst()
        runCatching { mirror?.invoke(safe) }
    }

    @Synchronized fun snapshot(): String = lines.joinToString("\n")

    @Synchronized internal fun clear() {
        lines.clear()
        last = null
    }
}

/**
 * The single owner of "keep the screen on while something plays" ([keepOn]; MainActivity writes the window flag from
 * it and nothing else does). Each playback surface is a holder reporting what it is doing:
 *  - ACTIVE / BUFFERING keep the screen on — buffering and reconnecting included — but only while the holder has made
 *    real progress in the last [STALE_MS]. Progress is reported separately ([progress]); repeated state callbacks
 *    never extend it, so a session stuck "buffering" cannot hold the device awake forever.
 *  - Leaving ACTIVE/BUFFERING without a deliberate reason (an engine handoff, a surface moving) keeps it on for
 *    [HANDOFF_GRACE_MS], so a handoff never drops it. A deliberate pause, a terminal failure, a deliberate stop
 *    ([deliberateStop]), backgrounding and a profile change release it at once and cancel any grace.
 *  - PLAY-KEEPAWAKE-001: a FAILED that an automatic fallback may follow (the holder says so: Live on either engine)
 *    gets the same [HANDOFF_GRACE_MS], because the engine's error reaches this policy before the ViewModel's fallback
 *    decision does. The ViewModel then either starts a handoff ([handoffStarted]: kept on while the next engine
 *    loads, until any holder reports buffering/playing or [HANDOFF_MAX_MS] passes) or gives up ([recoveryGaveUp]:
 *    released at once, as a terminal failure always was). Once the remote has been idle past the device's timeout,
 *    the screensaver starts the moment the flag drops, and re-adding it does not end the screensaver; so an
 *    unattended engine handoff must never drop it, not even for a moment.
 *  - [hold] / [release] pin a holder that has no player to report (Rooms).
 * Releasing one holder never clears another's: the screen stays on while any holder keeps it.
 * The app-wide engines [attach] when Koin first creates them (no screen references them for this); the deadline tick
 * runs from the first attachment for the life of the process.
 */
class PlaybackKeepAwake(
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val log: (String) -> Unit = PlaybackSessionLog::event,
) {
    enum class Activity { ACTIVE, BUFFERING, PAUSED, STOPPED, FAILED }

    private class Holder {
        var activity = Activity.STOPPED
        var lastProgressAt = 0L
        var graceUntil = 0L
        var pinned = false
        var staleLogged = false
        var lastBufferLogAt = Long.MIN_VALUE / 2
    }

    private val holders = LinkedHashMap<String, Holder>()
    private var foreground = true
    /** Until this time, a holder that stops gets no grace: the customer just asked for the stop. */
    private var noGraceUntil = Long.MIN_VALUE / 2
    /** Until this time, a FAILED gets no grace: the automatic recovery has just given up ([recoveryGaveUp]). */
    private var noFailureGraceUntil = Long.MIN_VALUE / 2
    /** An automatic fallback/retry in progress ([handoffStarted]): kept on until this time (0 = none). */
    private var handoffUntil = 0L
    private var handoffStartedAt = 0L
    private var handoffReason = ""
    private val _keepOn = MutableStateFlow(false)
    val keepOn: StateFlow<Boolean> = _keepOn.asStateFlow()
    /** Process-lifetime: the app-wide engines live as long as the process, and so does their tracking. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var ticker: Job? = null

    /**
     * Tracks an app-wide engine as [holder] for the life of the process, and starts the deadline tick (grace ends,
     * stale holders) on the first attachment. Called once per engine, from its Koin definition.
     */
    fun attach(
        holder: String,
        isPlaying: StateFlow<Boolean>,
        buffering: StateFlow<Boolean>,
        error: StateFlow<PlaybackFailure?>,
        hasMedia: StateFlow<Boolean>,
        pausedByUser: StateFlow<Boolean>,
        position: Flow<Long>? = null,
        failureMayHandOff: () -> Boolean = { false },
        stallIsBuffering: () -> Boolean = { false },
    ): Job {
        startTicking()
        return track(appScope, holder, isPlaying, buffering, error, hasMedia, pausedByUser, position, failureMayHandOff, stallIsBuffering)
    }

    @Synchronized private fun startTicking() {
        if (ticker != null) return
        ticker = appScope.launch {
            while (true) {
                delay(TICK_MS)
                tick()
            }
        }
    }

    /**
     * [holder] now does [activity]. [deliberate]: the customer asked for it (no grace; it also ends a handoff).
     * [mayHandOff]: for a FAILED, an automatic fallback or retry may follow (see the class comment).
     */
    @Synchronized fun report(holder: String, activity: Activity, deliberate: Boolean = false, mayHandOff: Boolean = false) {
        val h = holders.getOrPut(holder) { Holder() }
        val was = h.activity
        if (was == activity) {
            evaluate()
            return
        }
        val t = now()
        val wasActive = was.playing
        val isActive = activity.playing
        if (isActive && !wasActive) {
            h.lastProgressAt = t // a start is activity, once; later state changes are not
            h.staleLogged = false
            if (handoffActive(t)) endHandoff("keep-awake handoff ended: $holder ${activity.name.lowercase()} after ${(t - handoffStartedAt) / 1000} s")
        }
        if (deliberate && handoffActive(t)) endHandoff("keep-awake handoff cancelled: $holder ${activity.name.lowercase()} by the customer")
        val graceAllowed = foreground && !deliberate && t >= noGraceUntil
        // Still holding: playing, or inside a grace (an engine often drops isPlaying a moment before it sets its error).
        val wasHolding = wasActive || t < h.graceUntil
        val failureGrace = activity == Activity.FAILED && wasHolding && mayHandOff && graceAllowed && t >= noFailureGraceUntil
        h.graceUntil = when {
            wasActive && !isActive && graceAllowed && (activity == Activity.PAUSED || activity == Activity.STOPPED) -> t + HANDOFF_GRACE_MS
            failureGrace -> t + HANDOFF_GRACE_MS
            // FAILED -> STOPPED while the failed engine is let go for its successor: a grace already given stands.
            !wasActive && activity == Activity.STOPPED && graceAllowed -> h.graceUntil
            else -> 0L
        }
        h.activity = activity
        when {
            failureGrace ->
                log("playback $holder failed: keep-awake kept ${HANDOFF_GRACE_MS / 1000} s for an automatic fallback")
            activity == Activity.FAILED && wasActive -> log("playback $holder failed: keep-awake released")
            activity == Activity.STOPPED && wasActive ->
                log("playback $holder ended" + if (h.graceUntil > 0) " (handoff grace ${HANDOFF_GRACE_MS / 1000} s)" else "")
            activity == Activity.PAUSED && wasActive ->
                log(if (h.graceUntil > 0) "playback $holder not playing (grace ${HANDOFF_GRACE_MS / 1000} s)" else "playback $holder paused")
            activity == Activity.BUFFERING && was == Activity.ACTIVE && t - h.lastBufferLogAt >= BUFFER_LOG_GAP_MS -> {
                h.lastBufferLogAt = t
                log("playback $holder buffering")
            }
        }
        evaluate()
    }

    /** Real progress: the position advanced or frames were rendered. */
    @Synchronized fun progress(holder: String) {
        val h = holders[holder] ?: return
        if (!h.activity.playing) return
        h.lastProgressAt = now()
        h.staleLogged = false
        evaluate()
    }

    /** Pin [holder] on (no player to report: Rooms keeps the screen on while it is open). */
    @Synchronized fun hold(holder: String) {
        holders.getOrPut(holder) { Holder() }.pinned = true
        evaluate()
    }

    @Synchronized fun release(holder: String) {
        holders[holder]?.let {
            it.pinned = false
            it.graceUntil = 0L
        }
        evaluate()
    }

    /**
     * An automatic fallback or retry has started (the Live ladder moved to its next rung). The screen stays on while
     * the next engine loads: until any holder reports buffering or playing, a deliberate stop or pause, backgrounding,
     * a profile change, [recoveryGaveUp], or [HANDOFF_MAX_MS]. [reason] is a fixed label: never a URL or a title.
     */
    @Synchronized fun handoffStarted(reason: String) {
        val t = now()
        if (!foreground || t < noGraceUntil) return // the customer just left, or the app is not on screen
        handoffStartedAt = t
        handoffUntil = t + HANDOFF_MAX_MS
        handoffReason = reason
        log("keep-awake handoff started ($reason, up to ${HANDOFF_MAX_MS / 1000} s)")
        evaluate()
    }

    /** The automatic recovery gave up for good (the error is on screen): release at once, as any terminal failure. */
    @Synchronized fun recoveryGaveUp(reason: String) {
        val t = now()
        noFailureGraceUntil = t + DELIBERATE_WINDOW_MS // its FAILED may still be on its way here
        val held = handoffActive(t) || holders.values.any { !it.activity.playing && t < it.graceUntil }
        handoffUntil = 0L
        cancelGrace()
        if (held) log("automatic recovery gave up ($reason): keep-awake released")
        evaluate()
    }

    /** The customer stopped playback (left the player): no handoff grace for it, or for anything stopping with it. */
    @Synchronized fun deliberateStop() {
        noGraceUntil = now() + DELIBERATE_WINDOW_MS
        cancelHandoff("the customer left the player")
        cancelGrace()
        evaluate()
    }

    @Synchronized fun background() {
        if (_keepOn.value) log("app backgrounded during playback: keep-awake released")
        foreground = false
        cancelHandoff("app backgrounded")
        cancelGrace()
        evaluate()
    }

    @Synchronized fun foreground() {
        foreground = true
        evaluate()
    }

    /** A profile change ends the previous profile's playback: never keep the screen on for it. */
    @Synchronized fun profileTransition() {
        cancelHandoff("profile change")
        cancelGrace()
        evaluate()
    }

    /** Re-check deadlines (grace ends, a holder goes stale). The app calls it every few seconds. */
    @Synchronized fun tick() = evaluate()

    private fun cancelGrace() {
        holders.values.forEach { it.graceUntil = 0L }
    }

    private fun handoffActive(t: Long) = handoffUntil != 0L && t < handoffUntil

    private fun endHandoff(line: String) {
        handoffUntil = 0L
        log(line)
    }

    private fun cancelHandoff(why: String) {
        if (handoffActive(now())) endHandoff("keep-awake handoff cancelled: $why")
        handoffUntil = 0L
    }

    private fun keeps(h: Holder, t: Long): Boolean =
        h.pinned || (h.activity.playing && t - h.lastProgressAt < STALE_MS) || t < h.graceUntil

    private fun evaluate() {
        val t = now()
        if (handoffUntil != 0L && t >= handoffUntil) {
            handoffUntil = 0L
            log("keep-awake handoff expired after ${HANDOFF_MAX_MS / 1000} s ($handoffReason): no engine reported playing")
        }
        holders.forEach { (name, h) ->
            if (h.activity.playing && !h.pinned && !h.staleLogged && t - h.lastProgressAt >= STALE_MS) {
                h.staleLogged = true
                log("playback $name made no progress for ${STALE_MS / 60_000} min: keep-awake released")
            }
        }
        val keepers = if (!foreground) emptyList() else holders.filter { keeps(it.value, t) }.keys.toList() +
            (if (handoffActive(t)) listOf("handoff") else emptyList())
        val on = keepers.isNotEmpty()
        if (on != _keepOn.value) {
            log(if (on) "keep-awake on (${keepers.joinToString()})" else "keep-awake off")
            _keepOn.value = on
        }
    }

    private val Activity.playing: Boolean get() = this == Activity.ACTIVE || this == Activity.BUFFERING

    companion object {
        const val HANDOFF_GRACE_MS = 10_000L
        /** The longest an automatic fallback/retry ([handoffStarted]) keeps the screen on before an engine plays. */
        const val HANDOFF_MAX_MS = 60_000L
        const val STALE_MS = 10L * 60_000
        const val DELIBERATE_WINDOW_MS = 3_000L
        const val BUFFER_LOG_GAP_MS = 30_000L
        const val TICK_MS = 5_000L

        /** What an engine's flows mean for the screen. */
        fun activityOf(isPlaying: Boolean, buffering: Boolean, failed: Boolean, hasMedia: Boolean): Activity = when {
            !hasMedia -> Activity.STOPPED
            failed -> Activity.FAILED
            isPlaying -> Activity.ACTIVE
            buffering -> Activity.BUFFERING
            else -> Activity.PAUSED
        }

        /**
         * PLAY-KEEPAWAKE-001 (onn 15 Dec 04:59:32Z): a live stream that stopped playing while it still has media, no
         * error and no pause the customer asked for is stalled, not paused (ExoPlayer reports READY/not playing between
         * re-buffers). Live content never pauses by itself, so with [stallIsBuffering] that is BUFFERING: the screen stays
         * on through the automatic recovery that follows, bounded by [STALE_MS]. Deliberate pauses, stops (no media) and
         * failures keep their own meaning.
         */
        fun liveActivityOf(
            isPlaying: Boolean, buffering: Boolean, failed: Boolean, hasMedia: Boolean, pausedByUser: Boolean, stallIsBuffering: Boolean,
        ): Activity {
            val a = activityOf(isPlaying, buffering, failed, hasMedia)
            return if (a == Activity.PAUSED && stallIsBuffering && !pausedByUser) Activity.BUFFERING else a
        }

        /**
         * Multiscreen with every tile muted (PLAY-KEEPAWAKE-001): which tile keeps the screen on. The first playing
         * tile, else the first buffering one, else the first tile; null with no tiles. [tiles] are in screen order.
         */
        fun keepAwakeTile(tiles: List<TileActivity>): Int? = when {
            tiles.isEmpty() -> null
            else -> tiles.indexOfFirst { it.playing && !it.failed }.takeIf { it >= 0 }
                ?: tiles.indexOfFirst { it.buffering && !it.failed }.takeIf { it >= 0 }
                ?: 0
        }
    }

    /** One Multiscreen tile's engine state, for [keepAwakeTile]. */
    data class TileActivity(val playing: Boolean, val buffering: Boolean, val failed: Boolean)
}

/**
 * Feeds one engine into [keepAwake] as [holder]. [pausedByUser] marks a pause the customer asked for (no grace).
 * [position] is the engine's real progress; an engine without one (ExoPlayer live, whose "playing" already means frames
 * are flowing) counts each [PROGRESS_TICK_MS] spent playing as progress. [failureMayHandOff] says, at the moment the
 * engine fails, whether an automatic fallback may follow (Live), so the failure keeps the grace (PLAY-KEEPAWAKE-001).
 */
fun PlaybackKeepAwake.track(
    scope: CoroutineScope,
    holder: String,
    isPlaying: StateFlow<Boolean>,
    buffering: StateFlow<Boolean>,
    error: StateFlow<PlaybackFailure?>,
    hasMedia: StateFlow<Boolean>,
    pausedByUser: StateFlow<Boolean>,
    position: Flow<Long>? = null,
    failureMayHandOff: () -> Boolean = { false },
    stallIsBuffering: () -> Boolean = { false },
): Job = scope.launch {
    launch {
        combine(isPlaying, buffering, error, hasMedia, pausedByUser) { playing, buf, err, media, paused ->
            val stall = runCatching(stallIsBuffering).getOrDefault(false)
            PlaybackKeepAwake.liveActivityOf(playing, buf, err != null, media, paused, stall) to paused
        }.distinctUntilChanged().collect { (activity, paused) ->
            val failed = activity == PlaybackKeepAwake.Activity.FAILED
            report(
                holder, activity,
                deliberate = activity == PlaybackKeepAwake.Activity.PAUSED && paused,
                mayHandOff = failed && runCatching(failureMayHandOff).getOrDefault(false),
            )
        }
    }
    if (position != null) {
        launch { position.distinctUntilChanged().collect { if (isPlaying.value) progress(holder) } }
    } else {
        launch {
            while (true) {
                delay(PROGRESS_TICK_MS)
                if (isPlaying.value) progress(holder)
            }
        }
    }
}

private const val PROGRESS_TICK_MS = 30_000L

/**
 * VOD reconnection (Movies & Series, both engines): a movie used to get ONE silent reload for its whole runtime, so the
 * second dropped connection — at any point in a two-hour film — ended it with an error. Now it has [max] reconnects,
 * and every [refillMs] of genuinely healthy playback (the position advancing, not buffering) gives one back, up to
 * [max]. A film that drops every twenty minutes recovers every time; one that keeps failing stops after [max] tries.
 * Thread-safe: mpv's event thread and the main thread both reach it.
 */
internal class VodReconnectBudget(val max: Int = MAX, private val refillMs: Long = REFILL_MS) {
    var used: Int = 0
        @Synchronized get
        private set
    private var healthySinceMs: Long? = null

    val exhausted: Boolean @Synchronized get() = used >= max

    /** Spend one reconnect: the attempt number (1..max), or null when none is left. */
    @Synchronized fun tryConsume(): Int? {
        if (used >= max) return null
        used++
        healthySinceMs = null
        return used
    }

    /** A moment of healthy playback. True when it gave a reconnect back. */
    @Synchronized fun noteProgress(nowMs: Long): Boolean {
        val since = healthySinceMs ?: nowMs.also { healthySinceMs = it }
        if (used > 0 && nowMs - since >= refillMs) {
            used--
            healthySinceMs = nowMs
            return true
        }
        return false
    }

    /** Buffering, stalled or failing: the healthy run starts again. */
    @Synchronized fun noteUnhealthy() {
        healthySinceMs = null
    }

    /** A genuinely new item. */
    @Synchronized fun reset() {
        used = 0
        healthySinceMs = null
    }

    companion object {
        const val MAX = 4
        const val REFILL_MS = 60_000L
    }
}

/** What a dropped VOD connection allows: reconnect, reconnect after the provider lets go, or nothing. */
internal object VodReconnect {
    enum class Kind { RECOVERABLE, CONNECTION_LIMIT, TERMINAL }

    private val DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L, 8_000L)
    const val CONNECTION_LIMIT_MIN_MS = 10_000L
    const val RETRY_AFTER_CAP_MS = 60_000L

    /**
     * Network errors, timeouts, an early end of stream and 5xx are worth another connection; 408/429 and the
     * one-session statuses (458/509) are too, once the provider has released the old one; any other 4xx
     * (401/403/404/410 …) is the server refusing this title, and repeating cannot fix it.
     */
    fun classify(httpStatus: Int?): Kind = when {
        httpStatus == null -> Kind.RECOVERABLE
        // 509 is how many panels say "connection limit reached" (it is not in LiveStreamQuirks' session-limit set).
        httpStatus == 408 || httpStatus == 429 || httpStatus == 509 || LiveStreamQuirks.isSessionLimit(httpStatus) -> Kind.CONNECTION_LIMIT
        httpStatus in 400..499 -> Kind.TERMINAL
        else -> Kind.RECOVERABLE
    }

    /** The status in mpv's "HTTP error NNN" line (any class, unlike the 4xx-only refusal parser), or null. */
    fun mpvStatus(mpvError: String?): Int? =
        MPV_HTTP_STATUS.find(mpvError ?: return null)?.groupValues?.get(1)?.toIntOrNull()

    private val MPV_HTTP_STATUS = Regex("""HTTP error (\d{3})""", RegexOption.IGNORE_CASE)

    /** 2, 4, 8, 8 s; at least 10 s on a connection limit; a valid server Retry-After (capped at 60 s) wins if longer. */
    fun delayMs(attempt: Int, kind: Kind, retryAfterMs: Long? = null): Long {
        var d = DELAYS_MS[(attempt - 1).coerceIn(0, DELAYS_MS.size - 1)]
        if (kind == Kind.CONNECTION_LIMIT) d = maxOf(d, CONNECTION_LIMIT_MIN_MS)
        retryAfterMs?.takeIf { it > 0 }?.let { d = maxOf(d, minOf(it, RETRY_AFTER_CAP_MS)) }
        return d
    }

    /** A Retry-After header: delta-seconds, or an HTTP date relative to [nowWallMs]. Null when absent or invalid. */
    fun parseRetryAfter(value: String?, nowWallMs: Long): Long? {
        val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        v.toLongOrNull()?.let { return if (it >= 0) it * 1000 else null }
        return runCatching {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            (fmt.parse(v)!!.time - nowWallMs).takeIf { it > 0 }
        }.getOrNull()
    }
}
