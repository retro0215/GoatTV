package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** P2-B: mpv waits for 2 s of live video before resuming after a stall; films keep mpv's 1 s. */
class MpvResumeWaitTest {
    @Test
    fun `live waits two seconds, films one`() {
        assertEquals("2", mpvResumeWaitSecs(live = true))
        assertEquals("1", mpvResumeWaitSecs(live = false))
    }
}
