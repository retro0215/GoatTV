package tv.own.owntv.player

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 4.6.7: holds for video outside the app-wide engines (Multiscreen, Rooms, trailers) count once each. */
class PlaybackActivityTest {
    @After fun tearDown() = PlaybackActivity.reset()

    @Test fun eachHoldCountsOnce_andTheLastReleaseEndsIt() {
        assertFalse(PlaybackActivity.activeNow())
        val multiscreen = PlaybackActivity.hold()
        val rooms = PlaybackActivity.hold()
        multiscreen.set(true)
        multiscreen.set(true) // idempotent: a second "on" is not a second hold
        rooms.set(true)
        assertTrue(PlaybackActivity.activeNow())
        multiscreen.set(false)
        assertTrue("Rooms still plays", PlaybackActivity.activeNow())
        rooms.set(false)
        rooms.set(false) // idempotent: never below zero
        assertFalse(PlaybackActivity.activeNow())
        multiscreen.set(true)
        assertTrue(PlaybackActivity.activeNow())
    }
}
