package tv.own.owntv.core.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-C: a feed's second copy of a programme is dropped while reading; real programmes never are. */
class FeedDedupeTest {
    private val min = 60_000L

    @Test fun `a copy a minute later on the same channel id is dropped, the first one stays`() {
        val d = FeedDedupe()
        assertTrue(d.accept("sky.de", 0, 120 * min, "Film"))
        assertFalse(d.accept("sky.de", 1 * min, 121 * min, "Film"))
        assertEquals(1, d.dropped)
    }

    @Test fun `back-to-back episodes of one show both stay, also with a minute of sloppy overlap`() {
        val d = FeedDedupe()
        assertTrue(d.accept("c", 0, 30 * min, "News"))
        assertTrue(d.accept("c", 30 * min, 60 * min, "News"))
        assertTrue(d.accept("c", 59 * min, 90 * min, "News"))
        assertEquals(0, d.dropped)
    }

    @Test fun `different titles, or the same title on another channel, always stay`() {
        val d = FeedDedupe()
        assertTrue(d.accept("c", 0, 60 * min, "A"))
        assertTrue(d.accept("c", 0, 60 * min, "B"))
        assertTrue(d.accept("other", 0, 60 * min, "A"))
    }

    @Test fun `a short copy inside a long one counts, by half of the shorter`() {
        assertTrue(FeedDedupe.isCopy(0, 120 * min, 10 * min, 40 * min))
        assertFalse(FeedDedupe.isCopy(0, 60 * min, 50 * min, 80 * min)) // 10 of 30 minutes
        assertTrue(FeedDedupe.isCopy(0, 0, 0, 0))
        assertFalse(FeedDedupe.isCopy(0, 0, 1, 1))
    }

    @Test fun `past its cap it stops recording, so it stops dropping, and never drops a new programme`() {
        val d = FeedDedupe(cap = 2)
        assertTrue(d.accept("c", 0, 10 * min, "A"))
        assertTrue(d.accept("c", 10 * min, 20 * min, "B"))
        assertTrue(d.accept("c", 20 * min, 30 * min, "C")) // not recorded
        assertTrue(d.accept("c", 20 * min, 30 * min, "C")) // so its copy is kept (write-through stays correct)
        assertFalse(d.accept("c", 0, 10 * min, "A"))
    }
}
