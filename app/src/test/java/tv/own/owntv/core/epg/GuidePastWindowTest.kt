package tv.own.owntv.core.epg

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.epg.GuidePastWindow.Companion.DAY_MS
import tv.own.owntv.core.epg.GuidePastWindow.Companion.MAX_PAST_MS
import tv.own.owntv.core.epg.GuidePastWindow.Companion.PLAIN_PAST_MS

/** P2-C: the past is kept only where it can be watched (catch-up) or the user chose the guide by hand. */
class GuidePastWindowTest {
    private val now = 1_000L * DAY_MS
    private val w = GuidePastWindow(now, mapOf("bbc1" to 3, "sky" to 14, "zero" to 0), keepFull = setOf("manual"), unfiltered = false)

    @Test fun `a plain channel keeps six hours`() = assertEquals(now - PLAIN_PAST_MS, w.from("cnn"))

    @Test fun `catch-up keeps its archive depth, at most seven days, and all of it when the depth is unknown`() {
        assertEquals(now - 3 * DAY_MS, w.from("bbc1"))
        assertEquals(now - MAX_PAST_MS, w.from("sky"))
        assertEquals(now - MAX_PAST_MS, w.from("zero"))
    }

    @Test fun `a hand-matched guide id keeps the full past`() = assertEquals(now - MAX_PAST_MS, w.from("manual"))

    @Test fun `an import that cannot tell which ids it needs keeps the full past for all`() {
        val u = GuidePastWindow(now, emptyMap(), emptySet(), unfiltered = true)
        assertEquals(now - MAX_PAST_MS, u.from("cnn"))
    }
}
