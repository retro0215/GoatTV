package tv.own.owntv.player

/**
 * BUG-008: the consecutive-failure budget shared by mpv's live reconnect paths (the silent-freeze watchdog, the
 * audio-without-video watchdog and the mid-play END_FILE reconnect).
 *
 * Before, the freeze watchdog reset the counter to 0 on every poll on which the audio clock advanced — and the
 * audio-without-video check ran right after that reset, on exactly such a poll. A channel whose audio plays but
 * whose video never decodes therefore reconnected about every 10 s forever (attempt 1/6, 1/6, 1/6 …), never showed
 * an error and never reached the other engine. A feed that plays 2.5 s and then freezes looped the same way.
 *
 * Now the budget is forgiven only after [healthyMs] of continuous healthy playback **with a picture** (or with no
 * video track to wait for — a radio channel, or Audio Mode), the same 60 s rule the ExoPlayer live engine already
 * uses. A brief recovery between failures no longer refills it, so the attempts stay bounded and the error UI (and
 * the fallback ladder) takes over once they are spent. A genuinely new item still starts with a full budget.
 *
 * Pure and clock-free so the decision can be unit-tested; the caller passes its own clock.
 */
internal class LiveReconnectBudget(
    val max: Int,
    private val healthyMs: Long = HEALTHY_MS,
) {
    /** Reconnects spent since the last forgiveness or new item. */
    var used: Int = 0
        private set

    /** When the current run of healthy, picture-producing polls began; null while unhealthy. */
    private var healthySinceMs: Long? = null

    val exhausted: Boolean get() = used >= max

    /** Spend one reconnect. False when the budget is already exhausted (the caller then surfaces the error). */
    fun tryConsume(): Boolean {
        if (exhausted) return false
        used++
        healthySinceMs = null // the reconnect itself starts a new healthy window
        return true
    }

    /**
     * One watchdog poll on which the audio clock advanced. [pictureOk] is true when video frames are decoding, or when
     * there is no video to wait for. Returns true when this poll forgave the budget.
     */
    fun noteProgress(nowMs: Long, pictureOk: Boolean): Boolean {
        if (!pictureOk) {
            healthySinceMs = null
            return false
        }
        val since = healthySinceMs ?: nowMs.also { healthySinceMs = it }
        if (used > 0 && nowMs - since >= healthyMs) {
            used = 0
            return true
        }
        return false
    }

    /** A poll on which playback was not healthy (frozen, no picture, buffering, error). */
    fun noteUnhealthy() {
        healthySinceMs = null
    }

    /** A genuinely new item. */
    fun reset() {
        used = 0
        healthySinceMs = null
    }

    companion object {
        /** Same as [LivePreviewEngine.HEALTHY_MS]: a minute of real playback before past failures are forgiven. */
        const val HEALTHY_MS = 60_000L
    }
}

/**
 * BUG-008: whether a playing live stream is "audio without a picture": a video track was selected (mpv sets
 * `video-codec` at track selection) and not one frame has been decoded. A legitimate audio-only channel (radio)
 * has no video track, so it is never this; Audio Mode (`vid=no`) is the app turning the picture off on purpose.
 */
internal object LiveNoVideoCheck {
    fun noPicture(audioMode: Boolean, videoCodec: String?, heightPx: Int): Boolean =
        !audioMode && videoCodec != null && heightPx == 0
}
