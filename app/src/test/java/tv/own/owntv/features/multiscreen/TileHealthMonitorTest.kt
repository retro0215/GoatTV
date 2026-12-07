package tv.own.owntv.features.multiscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.multiscreen.TileHealthMonitor.Phase
import tv.own.owntv.features.multiscreen.TileHealthMonitor.Verdict

/**
 * Phase 10O Stage 6B-1 (MULTISCREEN-4TILE-FREEZE-001): what counts as a frozen, starved, overloaded, stalled or ended
 * tile, and what never does. Pure: every sample carries its own time.
 */
class TileHealthMonitorTest {

    private val poll = TileHealthMonitor.POLL_MS

    /** A tile driven poll by poll: [step] moves the clock and the counters the way the test says. */
    private class Tile(val m: TileHealthMonitor = TileHealthMonitor()) {
        var at = 0L
        var pos = 0L
        var frames = 0L
        var dropped = 0L
        var queued = 0L
        var phase = Phase.READY
        var playWhenReady = true
        var hasVideo = true
        fun step(dt: Long = TileHealthMonitor.POLL_MS, frames: Int = 0, pos: Long = dt, dropped: Int = 0, queued: Int = 0): TileHealthMonitor.Result {
            at += dt; this.pos += pos; this.frames += frames; this.dropped += dropped; this.queued += queued
            return m.sample(TileHealthMonitor.Sample(at, phase, playWhenReady, this.pos, hasVideo, this.frames, this.dropped, this.queued))
        }
        /** Plays normally for [polls] polls. */
        fun play(polls: Int) = repeat(polls) { assertNull(step(frames = 60, queued = 60).verdict) }
    }

    @Test fun `a playing tile is healthy and never judged`() {
        val t = Tile()
        repeat(200) {
            val r = t.step(frames = 60, queued = 60)
            assertNull(r.verdict)
            if (it > 0) assertTrue(r.healthy)
        }
    }

    @Test fun `a frozen picture with a running clock is PICTURE_FROZEN after three polls, never before`() {
        val t = Tile(); t.play(4)
        assertNull("1st poll without a frame", t.step().verdict)
        assertNull("2nd", t.step().verdict)
        val third = t.step()
        assertEquals(Verdict.PICTURE_FROZEN, third.verdict)
        assertFalse(third.healthy)
        assertEquals("repeated while it holds", Verdict.PICTURE_FROZEN, t.step().verdict)
    }

    @Test fun `input taken but nothing out is DECODER_STARVED`() {
        val t = Tile(); t.play(4)
        repeat(2) { assertNull(t.step(queued = 30).verdict) }
        assertEquals(Verdict.DECODER_STARVED, t.step(queued = 30).verdict)
    }

    @Test fun `frames that are produced but dropped are an overload, not a freeze`() {
        val t = Tile(); t.play(4)
        var v: Verdict? = null
        var elapsed = 0L
        while (v == null && elapsed < 60_000) {
            v = t.step(dropped = 50, queued = 60).verdict
            elapsed += poll
        }
        assertEquals(Verdict.OVERLOADED, v)
        assertTrue("only after the overload window", elapsed >= TileHealthMonitor.OVERLOAD_MS)
    }

    @Test fun `one good poll breaks the frozen run`() {
        val t = Tile(); t.play(4)
        t.step(); t.step()
        assertNull(t.step(frames = 1).verdict)
        t.step(); t.step()
        assertEquals(Verdict.PICTURE_FROZEN, t.step().verdict)
    }

    @Test fun `a tile that never drew a frame, or has no video, is never PICTURE_FROZEN`() {
        val neverDrew = Tile()
        repeat(20) { assertTrue(neverDrew.step(queued = 10).verdict != Verdict.PICTURE_FROZEN) }
        val radio = Tile().apply { hasVideo = false }
        repeat(20) { assertNull(radio.step().verdict) }
    }

    @Test fun `READY with video and never a frame since the load is NO_PICTURE after 8 s - a radio tile never is`() {
        val t = Tile()
        t.m.reset(0)
        assertNull(t.step(dt = 1).verdict) // READY at 1 ms
        assertNull(t.step(dt = TileHealthMonitor.NO_PICTURE_MS - 1).verdict)
        assertEquals(Verdict.NO_PICTURE, t.step(dt = 1).verdict)
        val radio = Tile().apply { hasVideo = false }
        radio.m.reset(0)
        repeat(10) { assertNull(radio.step().verdict) }
        val firstFrame = Tile()
        firstFrame.m.reset(0)
        repeat(10) { assertNull("frames come: never NO_PICTURE", firstFrame.step(frames = 1).verdict) }
    }

    @Test fun `a radio tile whose clock stops is NO_PROGRESS`() {
        val t = Tile().apply { hasVideo = false }
        repeat(3) { t.step() }
        var v: Verdict? = null
        var n = 0
        while (v == null && n < 10) { v = t.step(pos = 0).verdict; n++ }
        assertEquals(Verdict.NO_PROGRESS, v)
    }

    @Test fun `buffering after playing is STALLED_BUFFERING at 12 s, not at 11`() {
        val t = Tile(); t.play(3)
        t.phase = Phase.BUFFERING
        assertNull(t.step(dt = 1).verdict) // buffering starts
        assertNull(t.step(dt = 11_000 - 1).verdict)
        t.phase = Phase.READY
        assertNull("11 s then READY: nothing", t.step(frames = 30).verdict)
        t.phase = Phase.BUFFERING
        assertNull(t.step(dt = 1).verdict)
        assertEquals(Verdict.STALLED_BUFFERING, t.step(dt = TileHealthMonitor.STALL_MS).verdict)
    }

    @Test fun `a tile that never starts is START_TIMEOUT after 20 s from its load`() {
        val t = Tile().apply { phase = Phase.BUFFERING }
        t.m.reset(0)
        assertNull(t.step(dt = TileHealthMonitor.START_TIMEOUT_MS - 1).verdict)
        assertEquals(Verdict.START_TIMEOUT, t.step(dt = 1).verdict)
    }

    @Test fun `a live stream that ended after playing is STREAM_ENDED`() {
        val t = Tile(); t.play(2)
        t.phase = Phase.ENDED
        assertEquals(Verdict.STREAM_ENDED, t.step(frames = 0).verdict)
    }

    @Test fun `a paused tile, an idle tile and a fresh load are never judged`() {
        val paused = Tile(); paused.play(4); paused.playWhenReady = false
        repeat(20) { assertNull(paused.step().verdict) }
        val idle = Tile(); idle.play(4); idle.phase = Phase.IDLE
        repeat(20) { assertNull(idle.step().verdict) }
        val reloaded = Tile(); reloaded.play(4)
        reloaded.m.reset(reloaded.at)
        repeat(2) { reloaded.step() }
        assertNull("counters re-based after a reload: nothing inherited", reloaded.step().verdict)
    }

    @Test fun `a grace period after a layout change delays every verdict, then the windows start again`() {
        val t = Tile(); t.play(4)
        t.m.extendGrace(t.at + 8_000)
        repeat(3) { assertNull(t.step().verdict) } // 7.5 s frozen inside the grace
        assertNull("the first poll after the grace starts a new window", t.step().verdict)
        assertNull(t.step().verdict)
        assertEquals(Verdict.PICTURE_FROZEN, t.step().verdict)
    }

    @Test fun `a new decoder whose counters start again is not progress`() {
        val t = Tile(); t.play(4)
        t.frames = 0 // a new decoder after a restart without reset: smaller counter
        t.step(); t.step()
        assertEquals(Verdict.PICTURE_FROZEN, t.step().verdict)
    }
}

class TileQualityTest {

    @Test fun `nothing is capped without pressure, and never in fullscreen`() {
        assertEquals(0, TileQuality.effectiveLevel(0, memoryCapped = false, fullscreen = false))
        assertNull(TileQuality.maxHeight(0, 540))
        assertEquals(0, TileQuality.effectiveLevel(2, memoryCapped = true, fullscreen = true))
    }

    @Test fun `the cap follows the tile's size - level 1 still covers the tile, level 2 is one step below`() {
        assertEquals(540, TileQuality.maxHeight(1, 540))   // 2x2 on a 1080p screen
        assertEquals(360, TileQuality.maxHeight(2, 540))
        assertEquals(1080, TileQuality.maxHeight(1, 1080)) // 2x2 on a 4K screen keeps 1080p
        assertEquals(720, TileQuality.maxHeight(2, 1080))
        assertEquals(720, TileQuality.maxHeight(1, 600))
        assertEquals(2160, TileQuality.maxHeight(1, 3000))
        assertEquals(360, TileQuality.maxHeight(5, 540))
        assertEquals("unknown size: a 2x2 tile of a 1080p screen", 540, TileQuality.maxHeight(1, 0))
    }

    @Test fun `memory pressure is one level, the tile's own pressure can go further`() {
        assertEquals(1, TileQuality.effectiveLevel(0, memoryCapped = true, fullscreen = false))
        assertEquals(2, TileQuality.effectiveLevel(2, memoryCapped = true, fullscreen = false))
        assertEquals(TileQuality.MAX_PRESSURE_LEVEL, TileQuality.effectiveLevel(9, memoryCapped = false, fullscreen = false))
    }

    @Test fun `a cap counts only when the stream offers a smaller version than the one playing`() {
        assertTrue(TileQuality.wouldLower(540, listOf(1080, 720, 540), 1080))
        assertFalse("single version: nothing to lower", TileQuality.wouldLower(540, listOf(1080), 1080))
        assertFalse("single version under the cap, playing height unknown: still nothing to lower", TileQuality.wouldLower(720, listOf(540), 0))
        assertFalse("nothing at or under the cap", TileQuality.wouldLower(360, listOf(1080, 720), 1080))
        assertFalse("already at or under the cap", TileQuality.wouldLower(720, listOf(1080, 720), 720))
        assertTrue("playing height unknown", TileQuality.wouldLower(720, listOf(1080, 720), 0))
    }
}
