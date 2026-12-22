package tv.own.owntv.player

import tv.own.owntv.core.skip.SkipKind
import tv.own.owntv.core.skip.SkipMode
import tv.own.owntv.core.skip.SkipSegment

/** What the skip button offers. */
enum class SkipAction { SKIP_INTRO, SKIP_RECAP, SKIP_CREDITS, SKIP_PREVIEW, NEXT_EPISODE }

/** The part the playhead is in and what its button does. [enteredAtMs] is where the playhead met it. */
data class ActiveSkip(val segment: SkipSegment, val action: SkipAction, val enteredAtMs: Long)

/**
 * When the next-episode card appears ([cardAtMs]) and when the episode moves on ([advanceAtMs]). [notice] = a short
 * "Next episode" notice instead of the card. [coreAdvances] = the skip controller moves on at [advanceAtMs] itself;
 * otherwise the end of the file does, exactly as before P2-A.
 */
data class UpNext(val cardAtMs: Long, val advanceAtMs: Long, val notice: Boolean, val coreAdvances: Boolean)

/**
 * P2-A: every skip decision, kept free of the player so each rule is unit-tested. Hand-ported from upstream
 * OwnTV_Core 283e783b (player-core SkipPlanner); GoatTV has no sleep timer that stops at an item's end.
 *
 * End credits never seek to the end of the file (that shows a black end and only then the next episode). Where a
 * next episode follows and Autoplay next is on, the credits start is where the next episode is offered (Button: the
 * card with a 10 s countdown) or begins (Automatic: a 3 s notice). With Autoplay next off the button plays the next
 * episode on request. A film or a season's last episode finishes the way its natural end would, never automatically.
 */
internal object SkipPlanner {
    const val CARD_COUNTDOWN_MS = 10_000L
    const val NOTICE_MS = 3_000L
    /** The card's lead before the end-of-file advance: what the HUD has always used. */
    const val CARD_LEAD_MS = 30_000L
    /** A playhead that reaches a part within this of its previous position got there by playing. */
    const val PLAYED_INTO_MS = 3_000L

    data class Situation(val nextFollows: Boolean, val autoPlayNext: Boolean) {
        val movesOnByItself: Boolean get() = nextFollows && autoPlayNext
    }

    fun upNext(endCredits: SkipSegment?, durationMs: Long, creditsMode: SkipMode, s: Situation): UpNext {
        if (endCredits == null || creditsMode == SkipMode.OFF || !s.movesOnByItself) {
            val advance = durationMs - OwnTVPlayer.END_TOLERANCE_MS
            return UpNext(advance - CARD_LEAD_MS, advance, notice = false, coreAdvances = false)
        }
        val start = endCredits.startMs
        return if (creditsMode == SkipMode.AUTO) {
            UpNext(start, start + NOTICE_MS, notice = true, coreAdvances = true)
        } else {
            UpNext(start, start + CARD_COUNTDOWN_MS, notice = false, coreAdvances = true)
        }
    }

    /** The button for [segment], or null when it shows none (part off, or the card handles the end credits). */
    fun action(segment: SkipSegment, isEndCredits: Boolean, mode: SkipMode, s: Situation): SkipAction? {
        if (mode == SkipMode.OFF) return null
        if (!isEndCredits) {
            return when (segment.kind) {
                SkipKind.INTRO -> SkipAction.SKIP_INTRO
                SkipKind.RECAP -> SkipAction.SKIP_RECAP
                SkipKind.CREDITS -> SkipAction.SKIP_CREDITS
                SkipKind.PREVIEW -> SkipAction.SKIP_PREVIEW
            }
        }
        return when {
            s.movesOnByItself -> null
            s.nextFollows && !s.autoPlayNext -> SkipAction.NEXT_EPISODE
            else -> SkipAction.SKIP_CREDITS
        }
    }

    /**
     * Whether an automatic skip may fire on reaching [segment]: only when the playhead played into it (or the item
     * opened at or just before it: an intro from 0:00). A seek or a resume that lands inside a part is the viewer
     * choosing to be there.
     */
    fun playedInto(previousMs: Long?, positionMs: Long, segment: SkipSegment): Boolean =
        if (previousMs == null) positionMs < segment.startMs + PLAYED_INTO_MS
        else previousMs < segment.startMs && positionMs - previousMs in 0..PLAYED_INTO_MS

    /**
     * Whether the playhead played past [atMs], the moment the next episode starts. A seek beyond it is the viewer
     * choosing to watch the credits, so only playing through it moves on; the end of the file still does as before.
     */
    fun playedPast(previousMs: Long?, positionMs: Long, atMs: Long): Boolean =
        previousMs != null && previousMs < atMs && positionMs >= atMs && positionMs - previousMs in 0..PLAYED_INTO_MS
}
