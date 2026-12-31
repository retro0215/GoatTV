package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.skip.SkipKind
import tv.own.owntv.core.skip.SkipMode
import tv.own.owntv.core.skip.SkipSegment

/** P2-A: every skip rule, row by row (ported from upstream OwnTV_Core 283e783b; GoatTV has no stop-at-end timer). */
class SkipPlannerTest {

    private val duration = 3_000_000L
    private val credits = SkipSegment(SkipKind.CREDITS, 2_900_000, duration)
    private val intro = SkipSegment(SkipKind.INTRO, 436_000, 536_000)

    private val nextOnAutoplay = SkipPlanner.Situation(nextFollows = true, autoPlayNext = true)
    private val nextAutoplayOff = SkipPlanner.Situation(nextFollows = true, autoPlayNext = false)
    private val lastOrFilm = SkipPlanner.Situation(nextFollows = false, autoPlayNext = true)

    /** The HUD's timing before P2-A: the card 30 s before the advance at duration - 8 s. */
    private val todays = UpNext(
        cardAtMs = duration - OwnTVPlayer.END_TOLERANCE_MS - SkipPlanner.CARD_LEAD_MS,
        advanceAtMs = duration - OwnTVPlayer.END_TOLERANCE_MS,
        notice = false,
        coreAdvances = false,
    )

    @Test fun `next episode with autoplay - button mode shows the card at the credits with a 10 s countdown`() {
        assertEquals(UpNext(2_900_000, 2_910_000, notice = false, coreAdvances = true), SkipPlanner.upNext(credits, duration, SkipMode.BUTTON, nextOnAutoplay))
        assertNull(SkipPlanner.action(credits, isEndCredits = true, SkipMode.BUTTON, nextOnAutoplay))
    }

    @Test fun `next episode with autoplay - automatic mode moves on after a 3 s notice`() {
        assertEquals(UpNext(2_900_000, 2_903_000, notice = true, coreAdvances = true), SkipPlanner.upNext(credits, duration, SkipMode.AUTO, nextOnAutoplay))
        assertNull(SkipPlanner.action(credits, isEndCredits = true, SkipMode.AUTO, nextOnAutoplay))
    }

    @Test fun `autoplay off - both modes give a Next episode button and nothing moves by itself`() {
        for (mode in listOf(SkipMode.BUTTON, SkipMode.AUTO)) {
            assertEquals(SkipAction.NEXT_EPISODE, SkipPlanner.action(credits, true, mode, nextAutoplayOff))
            assertEquals(todays, SkipPlanner.upNext(credits, duration, mode, nextAutoplayOff))
        }
    }

    @Test fun `a film or a season's last episode - Skip credits, never automatic`() {
        for (mode in listOf(SkipMode.BUTTON, SkipMode.AUTO)) {
            assertEquals(SkipAction.SKIP_CREDITS, SkipPlanner.action(credits, true, mode, lastOrFilm))
            assertFalse(SkipPlanner.upNext(credits, duration, mode, lastOrFilm).coreAdvances)
        }
    }

    @Test fun `credits off or unknown - the card and advance stay exactly as before`() {
        assertEquals(todays, SkipPlanner.upNext(credits, duration, SkipMode.OFF, nextOnAutoplay))
        assertNull(SkipPlanner.action(credits, true, SkipMode.OFF, nextOnAutoplay))
        assertEquals(todays, SkipPlanner.upNext(null, duration, SkipMode.BUTTON, nextOnAutoplay))
    }

    @Test fun `middle credits and every other part skip past themselves`() {
        val middle = SkipSegment(SkipKind.CREDITS, 2_000_000, 2_100_000)
        assertEquals(SkipAction.SKIP_CREDITS, SkipPlanner.action(middle, false, SkipMode.BUTTON, nextOnAutoplay))
        assertEquals(SkipAction.SKIP_INTRO, SkipPlanner.action(intro, false, SkipMode.AUTO, nextOnAutoplay))
        assertEquals(SkipAction.SKIP_RECAP, SkipPlanner.action(intro.copy(kind = SkipKind.RECAP), false, SkipMode.BUTTON, lastOrFilm))
        assertEquals(SkipAction.SKIP_PREVIEW, SkipPlanner.action(intro.copy(kind = SkipKind.PREVIEW), false, SkipMode.BUTTON, lastOrFilm))
        assertNull(SkipPlanner.action(intro, false, SkipMode.OFF, nextOnAutoplay))
    }

    @Test fun `an automatic skip fires only when the playhead plays into the part`() {
        assertTrue(SkipPlanner.playedInto(previousMs = 435_500, positionMs = 436_200, segment = intro))
        assertTrue(SkipPlanner.playedInto(previousMs = null, positionMs = 0, segment = SkipSegment(SkipKind.INTRO, 0, 60_000)))
        assertFalse(SkipPlanner.playedInto(previousMs = 100_000, positionMs = 450_000, segment = intro))
        assertFalse(SkipPlanner.playedInto(previousMs = null, positionMs = 450_000, segment = intro))
        assertFalse(SkipPlanner.playedInto(previousMs = 900_000, positionMs = 440_000, segment = intro))
    }

    @Test fun `the next episode starts only when the playhead plays past the moment`() {
        assertTrue(SkipPlanner.playedPast(previousMs = 2_909_500, positionMs = 2_910_200, atMs = 2_910_000))
        assertFalse(SkipPlanner.playedPast(previousMs = 2_000_000, positionMs = 2_950_000, atMs = 2_910_000))
        assertFalse(SkipPlanner.playedPast(previousMs = null, positionMs = 2_950_000, atMs = 2_910_000))
        assertFalse(SkipPlanner.playedPast(previousMs = 2_920_000, positionMs = 2_921_000, atMs = 2_910_000))
    }
}
