package tv.own.owntv.features.multiscreen

/**
 * Phase 10O Stage 6B-1 (MULTISCREEN-4TILE-FREEZE-001): whether one Multiscreen tile is really playing.
 *
 * A tile used to be judged only by the errors its player raised. On the onn with four tiles a tile froze on its last
 * frame for minutes while its player stayed "playing" (its clock keeps running when the tile is muted), so no error
 * came, nothing recovered it and nothing was shown. This monitor looks at what the tile actually produces, from
 * samples [MultiscreenState] takes every [POLL_MS] of the tiles that are on screen:
 *  - [Verdict.PICTURE_FROZEN]: the tile is READY and should play, it has drawn frames before, and for [FROZEN_POLLS]
 *    polls in a row no new frame was drawn and none was dropped either (a decoder that drops frames is alive but
 *    late: see [Verdict.OVERLOADED]);
 *  - [Verdict.DECODER_STARVED]: the same, while the decoder kept taking input (input accepted, nothing out);
 *  - [Verdict.NO_PICTURE]: READY with a video track for [NO_PICTURE_MS] since it was (re)loaded, and not one frame
 *    drawn (a restarted decoder that never produces a picture; Live TV's no-video check);
 *  - [Verdict.OVERLOADED]: for [OVERLOAD_MS] the tile drew nothing but kept dropping frames (the decoder or the
 *    composition cannot keep up; a lower quality may help, a restart alone would not);
 *  - [Verdict.STALLED_BUFFERING]: buffering for [STALL_MS] after it had played (Media3's own limit is 10 minutes);
 *  - [Verdict.START_TIMEOUT]: never reached READY within [START_TIMEOUT_MS] of being loaded;
 *  - [Verdict.NO_PROGRESS]: READY, but its position has not moved for [NO_PROGRESS_MS] and no frame was drawn
 *    (covers a tile without a video track, whose picture cannot be checked);
 *  - [Verdict.STREAM_ENDED]: a live tile that played reached the end of its stream.
 * Nothing is judged while the tile is not meant to play, before it has played (except the start timeout), or during
 * a grace period ([extendGrace], after a layout change), so a resize or a slow start is never taken for a freeze. A
 * verdict is repeated on every poll while it holds, so a caller that may not act yet can act on a later poll; the
 * caller [reset]s the monitor when it acts (and on every load), so new counters never inherit the old ones.
 *
 * Pure and clock-free: every sample carries its time.
 */
internal class TileHealthMonitor(
    private val frozenPolls: Int = FROZEN_POLLS,
    private val stallMs: Long = STALL_MS,
    private val startTimeoutMs: Long = START_TIMEOUT_MS,
    private val noProgressMs: Long = NO_PROGRESS_MS,
    private val overloadMs: Long = OVERLOAD_MS,
    private val noPictureMs: Long = NO_PICTURE_MS,
) {
    enum class Phase { IDLE, BUFFERING, READY, ENDED }

    enum class Verdict { PICTURE_FROZEN, DECODER_STARVED, NO_PICTURE, OVERLOADED, STALLED_BUFFERING, START_TIMEOUT, NO_PROGRESS, STREAM_ENDED }

    /**
     * One look at the tile. [renderedFrames] counts frames handed to the screen (the player's frame-metadata callback),
     * [droppedFrames] frames the decoder produced but threw away, [queuedInput] samples given to the decoder. All three
     * only grow while one decoder lives; a smaller value means a new decoder and is never taken as progress.
     */
    data class Sample(
        val atMs: Long,
        val phase: Phase,
        val playWhenReady: Boolean,
        val positionMs: Long,
        val hasVideo: Boolean,
        val renderedFrames: Long,
        val droppedFrames: Long,
        val queuedInput: Long,
    )

    /** [verdict]: what is wrong (null: nothing to act on). [healthy]: playing with a picture (or no video to wait for). */
    data class Result(val verdict: Verdict?, val healthy: Boolean)

    private var loadedAtMs = 0L
    private var graceUntilMs = 0L
    private var played = false
    private var readySinceMs: Long? = null
    private var everRendered = false
    private var last: Sample? = null
    private var frozenCount = 0
    private var frozenInputBase = 0L
    private var bufferingSinceMs: Long? = null
    private var lastProgressAtMs: Long? = null
    private var overloadSinceMs: Long? = null

    /** A new load, reload or resume at [atMs]: nothing seen before counts. [graceMs] delays every verdict. */
    fun reset(atMs: Long, graceMs: Long = 0L) {
        loadedAtMs = atMs
        graceUntilMs = atMs + graceMs
        played = false
        readySinceMs = null
        everRendered = false
        last = null
        clearWindows()
    }

    /** The tile was moved or resized: no verdict before [untilMs], and the windows start again after it. */
    fun extendGrace(untilMs: Long) {
        if (untilMs > graceUntilMs) graceUntilMs = untilMs
        clearWindows()
    }

    private fun clearWindows() {
        frozenCount = 0
        frozenInputBase = 0L
        bufferingSinceMs = null
        lastProgressAtMs = null
        overloadSinceMs = null
    }

    fun sample(s: Sample): Result {
        val prev = last
        last = s
        if (!s.playWhenReady) {
            // Paused on purpose (or stopped): nothing to judge, and no window may span the pause.
            clearWindows()
            return Result(null, healthy = false)
        }
        val inGrace = s.atMs < graceUntilMs
        return when (s.phase) {
            Phase.READY -> ready(s, prev, inGrace)
            Phase.BUFFERING -> {
                frozenCount = 0
                overloadSinceMs = null
                lastProgressAtMs = null
                val since = bufferingSinceMs ?: s.atMs.also { bufferingSinceMs = it }
                val verdict = when {
                    inGrace -> null
                    played && s.atMs - since >= stallMs -> Verdict.STALLED_BUFFERING
                    !played && s.atMs - loadedAtMs >= startTimeoutMs -> Verdict.START_TIMEOUT
                    else -> null
                }
                Result(verdict, healthy = false)
            }
            Phase.ENDED -> {
                clearWindows()
                Result(if (played && !inGrace) Verdict.STREAM_ENDED else null, healthy = false)
            }
            Phase.IDLE -> {
                // Stopped or failed: the error path owns it. A tile that never left IDLE is not "starting".
                clearWindows()
                Result(null, healthy = false)
            }
        }
    }

    private fun ready(s: Sample, prev: Sample?, inGrace: Boolean): Result {
        val wasReady = prev != null && prev.phase == Phase.READY && prev.playWhenReady
        played = true
        if (readySinceMs == null) readySinceMs = s.atMs
        bufferingSinceMs = null
        val framesMoved = prev != null && s.renderedFrames > prev.renderedFrames
        val dropsMoved = prev != null && s.droppedFrames > prev.droppedFrames
        if (framesMoved) everRendered = true
        if (!wasReady || s.positionMs != prev?.positionMs) lastProgressAtMs = s.atMs

        val pictureChecked = s.hasVideo && everRendered && wasReady
        if (pictureChecked && !framesMoved) {
            if (dropsMoved) {
                // Frames come out of the decoder but are all late: alive, overloaded, not frozen.
                frozenCount = 0
                if (overloadSinceMs == null) overloadSinceMs = s.atMs
            } else {
                if (frozenCount == 0) frozenInputBase = prev?.queuedInput ?: s.queuedInput
                frozenCount++
                overloadSinceMs = null
            }
        } else {
            frozenCount = 0
            overloadSinceMs = null
        }
        val healthy = if (s.hasVideo) framesMoved else s.positionMs != prev?.positionMs
        if (inGrace) {
            // Watch, but do not count: a resize or a new decoder next door must not add up to a verdict.
            frozenCount = 0
            overloadSinceMs = null
            lastProgressAtMs = s.atMs
            return Result(null, healthy)
        }
        val overloadedSince = overloadSinceMs
        val progressAt = lastProgressAtMs
        val readySince = readySinceMs
        val verdict = when {
            frozenCount >= frozenPolls ->
                if (s.queuedInput > frozenInputBase) Verdict.DECODER_STARVED else Verdict.PICTURE_FROZEN
            s.hasVideo && !everRendered && dropsMoved.not() && readySince != null && s.atMs - readySince >= noPictureMs -> Verdict.NO_PICTURE
            overloadedSince != null && s.atMs - overloadedSince >= overloadMs -> Verdict.OVERLOADED
            !(s.hasVideo && framesMoved) && progressAt != null && s.atMs - progressAt >= noProgressMs -> Verdict.NO_PROGRESS
            else -> null
        }
        return Result(verdict, healthy)
    }

    companion object {
        /** How often [MultiscreenState] samples each tile (the same rhythm as Live TV's progress watchdog). */
        const val POLL_MS = 2_500L

        /** Polls without a new frame before a picture counts as frozen (about 7.5 s, as in Live TV). */
        const val FROZEN_POLLS = 3

        /** Buffering after the tile has played: Live TV's stall limit. */
        const val STALL_MS = 12_000L

        /** A tile that never starts: four tiles starting together on a slow box still make it well inside this. */
        const val START_TIMEOUT_MS = 20_000L

        /** READY without a moving position (and no frame): Live TV's no-progress backstop. */
        const val NO_PROGRESS_MS = 8_000L

        /** READY with video and no frame since the load: Live TV's no-video timeout. */
        const val NO_PICTURE_MS = 8_000L

        /** Frames only dropped, never drawn, for this long: the tile is overloaded. */
        const val OVERLOAD_MS = 20_000L
    }
}

/** The verdicts about the picture (the decoder or the screen), as opposed to the stream. */
internal val TileHealthMonitor.Verdict.isPicture: Boolean
    get() = this == TileHealthMonitor.Verdict.PICTURE_FROZEN || this == TileHealthMonitor.Verdict.DECODER_STARVED ||
        this == TileHealthMonitor.Verdict.NO_PICTURE || this == TileHealthMonitor.Verdict.OVERLOADED
