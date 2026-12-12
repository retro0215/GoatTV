package tv.own.owntv.features.live

import kotlinx.coroutines.Job

/**
 * Phase 8A: every delayed or in-flight live tune, owned in one place so leaving can cancel all of it.
 *
 * Before, each of these jobs was cancelled only by the next job of its own kind, so work started for a screen
 * the user had already left ran anyway:
 *  - BUG-002: a CH+/CH− tune waiting out its zap delay still ran after leaving fullscreen or stopping — and
 *    played the channel unmuted with no player on screen.
 *  - BUG-003: the ExoPlayer open watcher kept counting down after the app went to the background and then
 *    walked the fallback ladder on a stream the app had stopped itself.
 *  - BUG-004: the mpv handoff (and mpv-first starts) were untracked launches nobody could cancel.
 *  - BUG-006: a Stalker preview link lookup finished after the user had moved on and loaded the old channel.
 *
 * [onFullscreenExit], [onStop] and [onBackground] say what each exit cancels; [previewRequest] / [isCurrentPreview]
 * let an asynchronous preview check that it is still the one the user asked for.
 */
internal class LiveTuneJobs<C> {
    var pendingZap: Job? = null
    /** The channel [pendingZap] is about to tune (so a backgrounded zap can be finished on return). */
    var pendingZapChannel: C? = null
    var stalkerPreview: Job? = null
    /** PERF-007 / BUG-010: a full-screen Stalker link lookup (create_link) for the channel being tuned. */
    var stalkerFullscreen: Job? = null
    var exoOutcome: Job? = null
    var mpvHandoff: Job? = null
    var mpvOutcome: Job? = null
    /**
     * PLAYER-RETRY-OVERLAY-STUCK-001: after the fallback ladder ran out, waits for the engine still on screen to
     * genuinely play again (a Retry from the error card restarts that engine without a new tune) so the
     * connecting/recovery words can clear. At most one; every exit cancels it.
     */
    var lateOpen: Job? = null

    private var previewSeq = 0

    /** A new preview request; anything started for an older one must not load. */
    fun previewRequest(): Int = ++previewSeq

    fun isCurrentPreview(seq: Int): Boolean = seq == previewSeq

    fun cancelZap() {
        pendingZap?.cancel()
        pendingZap = null
        pendingZapChannel = null
    }

    /**
     * Leaving fullscreen: the stream may stay in the preview pane, but no deferred tune or mpv handoff lands.
     * PERF-007: nor does a full-screen Stalker link lookup still in flight (it would start the channel unmuted
     * behind the Live TV screen), and mpv's outcome watcher ends with mpv's playback, so a late mpv failure
     * cannot walk the ladder back onto ExoPlayer after Back.
     */
    fun onFullscreenExit() {
        cancelZap()
        mpvHandoff?.cancel()
        mpvHandoff = null
        stalkerFullscreen?.cancel(); stalkerFullscreen = null
        mpvOutcome?.cancel(); mpvOutcome = null
        lateOpen?.cancel(); lateOpen = null
    }

    /** Stopping live playback: nothing started for it may run later. */
    fun onStop() {
        cancelZap()
        stalkerPreview?.cancel(); stalkerPreview = null
        stalkerFullscreen?.cancel(); stalkerFullscreen = null
        exoOutcome?.cancel(); exoOutcome = null
        mpvHandoff?.cancel(); mpvHandoff = null
        mpvOutcome?.cancel(); mpvOutcome = null
        lateOpen?.cancel(); lateOpen = null
        previewSeq++
    }

    /** What was in flight when the app went to the background (see [onBackground]). */
    data class Suspended<C>(
        /** A CH+/CH− target still waiting out its delay: tuned on return instead of the previous channel. */
        val zap: C?,
        /** The ExoPlayer outcome/stall watcher was guarding the channel: re-armed on return (BUG-034). */
        val exoWatcher: Boolean,
        /** The mpv outcome watcher was guarding the channel: re-armed on return. */
        val mpvWatcher: Boolean,
    )

    /**
     * App backgrounded (Home, screensaver): the engines release their streams, so every watcher and pending tune
     * is cancelled. Returns what was running, so the return can re-arm exactly that — no more (no job
     * accumulates across repeated screensaver cycles) and no less (BUG-034: a restored stream had no watcher).
     */
    fun onBackground(): Suspended<C> {
        val suspended = Suspended(
            zap = pendingZapChannel.takeIf { pendingZap?.isActive == true },
            exoWatcher = exoOutcome?.isActive == true,
            mpvWatcher = mpvOutcome?.isActive == true,
        )
        onStop()
        return suspended
    }
}
