package tv.own.owntv.player

import tv.own.owntv.core.stalker.StalkerClient
import java.io.IOException

/**
 * PERF-007 / BUG-010 (Phase 10B): what the full-screen live player tells the customer while a channel is connecting,
 * recovering, or could not get a stream link. Rendered by [PlayerHud] under its existing spinner and inside its
 * existing error overlay (with the same Retry button).
 *
 * [stage] drives the line under the spinner; [cancelHint] adds "Press Back to cancel" once a tune has run long;
 * [failure] is a link failure Live TV hit before any engine had a URL to play (a Stalker `create_link` that failed),
 * which the engines themselves cannot report.
 */
data class LiveTuneStatus(
    val stage: Stage = Stage.NONE,
    val cancelHint: Boolean = false,
    val failure: LinkFailure? = null,
) {
    enum class Stage { NONE, CONNECTING, STILL_CONNECTING, TRYING_ANOTHER_WAY, RECONNECTING }

    /** [failure] is the headline; [reason] the plain-language cause when the signal is reliable. Never a URL. */
    data class LinkFailure(val failure: PlaybackFailure, val reason: PlayerFailureReason?)

    /** Whether the HUD should show its spinner for this status (the engine's own buffering shows it too). */
    val showsSpinner: Boolean get() = failure == null && stage != Stage.NONE
}

/**
 * The state machine behind [LiveTuneStatus] for one full-screen live session. Pure: the caller passes its clock and
 * whether the engine on screen is buffering, so every transition is unit-tested.
 *
 * Each tune gets a token from [begin]; asynchronous work (a Stalker link lookup, an engine watcher) reports back
 * with the token it started under, so a late result for a channel the customer has already left never reaches the
 * channel now on screen. [end] (leaving playback) invalidates every outstanding token.
 *
 * Nothing here changes how long anything waits: the timers below only decide which words appear. There is no
 * whole-tune limit (Phase 9C: a hard cap would abandon provider back-offs, mpv's rescue rung and slow portals).
 */
internal class LiveTuneFeedback {
    private var token = 0
    private var active = false
    private var startedAtMs = 0L
    private var fallbackSteps = 0
    private var opened = false
    private var stallSinceMs: Long? = null
    private var failure: LiveTuneStatus.LinkFailure? = null

    val currentToken: Int get() = token

    fun isCurrent(t: Int): Boolean = active && t == token

    /** A new tune of a channel: clears the previous channel's failure and timers. */
    fun begin(nowMs: Long): Int {
        token++
        active = true
        startedAtMs = nowMs
        fallbackSteps = 0
        opened = false
        stallSinceMs = null
        failure = null
        return token
    }

    /** The fallback ladder moved this tune to another engine or format. */
    fun onFallback(t: Int) {
        if (!isCurrent(t)) return
        fallbackSteps++
        opened = false
        stallSinceMs = null
    }

    /** The engine on screen produced the channel (first frame / opened). */
    fun onOpened(t: Int) {
        if (!isCurrent(t)) return
        opened = true
        stallSinceMs = null
    }

    /** A confirmed link failure for this tune; ignored when it belongs to an older one. */
    fun onFailed(t: Int, f: LiveTuneStatus.LinkFailure): Boolean {
        if (!isCurrent(t)) return false
        failure = f
        return true
    }

    /** Leaving playback: nothing outstanding may report any more. */
    fun end() {
        token++
        active = false
        failure = null
        stallSinceMs = null
    }

    fun status(nowMs: Long, engineBuffering: Boolean): LiveTuneStatus {
        if (!active) return LiveTuneStatus()
        failure?.let { return LiveTuneStatus(failure = it) }
        if (!opened) {
            val elapsed = nowMs - startedAtMs
            val stage = when {
                fallbackSteps > 0 -> LiveTuneStatus.Stage.TRYING_ANOTHER_WAY
                elapsed >= STILL_CONNECTING_MS -> LiveTuneStatus.Stage.STILL_CONNECTING
                // A short delay first, so a channel that opens quickly never flashes a spinner.
                elapsed >= SPINNER_DELAY_MS -> LiveTuneStatus.Stage.CONNECTING
                else -> LiveTuneStatus.Stage.NONE
            }
            return LiveTuneStatus(stage = stage, cancelHint = elapsed >= CANCEL_HINT_MS)
        }
        if (!engineBuffering) {
            stallSinceMs = null
            return LiveTuneStatus()
        }
        val since = stallSinceMs ?: nowMs.also { stallSinceMs = it }
        val stalled = nowMs - since
        // A brief re-buffer is normal on live TV; only a longer one says "reconnecting".
        if (stalled < RECONNECTING_AFTER_MS) return LiveTuneStatus()
        return LiveTuneStatus(stage = LiveTuneStatus.Stage.RECONNECTING, cancelHint = stalled >= CANCEL_HINT_MS)
    }

    companion object {
        const val SPINNER_DELAY_MS = 750L
        const val STILL_CONNECTING_MS = 8_000L
        const val CANCEL_HINT_MS = 20_000L
        const val RECONNECTING_AFTER_MS = 3_000L
        /** How often Live TV re-reads [status] while a full-screen session is active. */
        const val TICK_MS = 500L
    }
}

/**
 * BUG-010: turn a failed Stalker link lookup into what the customer is told. Only reliable signals are used — the
 * exception types and HTTP status the Stalker client already throws. The raw message is never shown (it can name
 * the portal), so nothing here can leak a credential, host or playback URL.
 */
internal object StalkerLinkFailures {
    fun classify(error: Throwable): LiveTuneStatus.LinkFailure {
        val reason = when (error) {
            is StalkerClient.StalkerAuthException -> PlayerFailureReason.PORTAL_AUTH
            is StalkerClient.StalkerHttpException -> when (error.code) {
                401 -> PlayerFailureReason.HTTP_401
                403 -> PlayerFailureReason.HTTP_403
                404 -> PlayerFailureReason.HTTP_404
                458 -> PlayerFailureReason.ONE_SESSION_PROVIDER
                509 -> PlayerFailureReason.HTTP_509
                429, in 500..599 -> PlayerFailureReason.PORTAL_BUSY
                else -> null
            }
            is IOException -> PlayerFailureReason.NETWORK
            else -> null
        }
        return LiveTuneStatus.LinkFailure(PlaybackFailure.StreamLink, reason)
    }
}
