package tv.own.owntv.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.player.PlaybackKeepAwake.Activity
import java.io.File

/**
 * PLAY-KEEPAWAKE-001, the defect as captured on the onn (15 Dec 2026, 'US: ESPN' on ExoPlayer, remote idle):
 *
 *   04:59:30.511  playback live buffering
 *   04:59:32.414  playback live not playing (grace 10 s)      <- a stall reported as "not playing", not as buffering
 *   04:59:43.339  re-buffer flap ... giving up on ExoPlayer    <- 10.9 s later: the grace had already run out
 *   04:59:43.349  keep-awake off                               <- the screensaver starts here
 *   04:59:43.459  falling back to mpv + TS
 *   04:59:44.170  keep-awake on (player)
 *
 * These tests drive the real [track] flows with that timeline. "No gap" = no "keep-awake off" line.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackKeepAwakeLiveStallTest {

    private var clock = 0L
    private val events = ArrayList<String>()
    private fun policy() = PlaybackKeepAwake(now = { clock }, log = { events += it })
    private fun offs() = events.count { it == "keep-awake off" }

    @Before fun clean() = PlaybackSessionLog.clear()

    /** One engine's flows, as LivePreviewEngine / OwnTVPlayer expose them. */
    private class Engine {
        val playing = MutableStateFlow(false)
        val buffering = MutableStateFlow(false)
        val error = MutableStateFlow<PlaybackFailure?>(null)
        val media = MutableStateFlow(false)
        val paused = MutableStateFlow(false)
    }

    private fun TestScope.attach(k: PlaybackKeepAwake, holder: String, e: Engine, stallIsBuffering: Boolean, mayHandOff: Boolean = true): Job =
        launch {
            k.track(this, holder, e.playing, e.buffering, e.error, e.media, e.paused,
                failureMayHandOff = { mayHandOff }, stallIsBuffering = { stallIsBuffering })
        }

    /** Advances the policy clock to [ms] (absolute, from 04:59:00.000 = 0), ticking every 5 s like the real ticker. */
    private fun PlaybackKeepAwake.to(ms: Long) {
        while (clock + PlaybackKeepAwake.TICK_MS < ms) { clock += PlaybackKeepAwake.TICK_MS; tick() }
        clock = ms; tick()
    }

    /** Opens 'US: ESPN' on ExoPlayer and plays it unattended for ~1 h 49 min, as on the onn, ending at 04:59:30.000. */
    private fun TestScope.exoPlayingUnattended(k: PlaybackKeepAwake, exo: Engine) {
        clock = -(109L * 60_000)
        exo.media.value = true; exo.buffering.value = true; runCurrent() // keep-awake on (live)
        clock += 2_000
        exo.buffering.value = false; runCurrent()                         // opened; READY a moment before isPlaying
        exo.playing.value = true; runCurrent()
        while (clock < 30_000 - 60_000) { clock += 60_000; k.progress("live"); k.tick() }
        clock = 30_000; k.tick()
        assertTrue(k.keepOn.value)
    }

    /** The onn 04:59:30 to 04:59:45 sequence, timestamps in ms after 04:59:00. */
    private fun TestScope.replayOnnFailure(k: PlaybackKeepAwake, exo: Engine, mpv: Engine) {
        k.to(30_511); exo.playing.value = false; exo.buffering.value = true; runCurrent()   // playback live buffering
        k.to(32_414); exo.buffering.value = false; runCurrent()                               // READY, not playing: the stall
        k.to(43_339)                                                                          // 10.9 s of stall
        exo.error.value = PlaybackFailure.Channel; runCurrent()                               // failLoad(): re-buffer flap
        k.to(43_459); k.handoffStarted("live fallback to mpv")                                // LiveViewModel.advanceLadder
        exo.error.value = null; exo.media.value = false; runCurrent()                         // previewEngine.stop()
        k.to(44_170); mpv.media.value = true; mpv.buffering.value = true; runCurrent()         // keep-awake on (player)
        k.to(45_546); mpv.buffering.value = false; mpv.playing.value = true; runCurrent()     // opened on mpv
        k.progress("player")
        k.to(60_000)
    }

    @Test fun `the exact onn sequence - Exo stall, give-up and mpv fallback - never drops the flag`() = runTest {
        val k = policy()
        val exo = Engine(); val mpv = Engine()
        val jobs = listOf(attach(k, "live", exo, stallIsBuffering = true), attach(k, "player", mpv, stallIsBuffering = true))
        exoPlayingUnattended(k, exo)
        val offsBefore = offs()
        replayOnnFailure(k, exo, mpv)
        assertTrue(k.keepOn.value)
        assertEquals("no keep-awake gap at any point of the recovery", offsBefore, offs())
        assertFalse("the stall is not reported as 'not playing' any more", events.any { it.startsWith("playback live not playing") })
        assertTrue(events.any { it.startsWith("keep-awake handoff started (live fallback to mpv") })
        assertTrue(events.any { it.startsWith("keep-awake handoff ended: player buffering") })
        jobs.forEach(Job::cancel)
    }

    @Test fun `control - with 4_6_5's stall-as-paused mapping the same timeline drops the flag, as on the onn`() = runTest {
        val k = policy()
        val exo = Engine(); val mpv = Engine()
        val jobs = listOf(attach(k, "live", exo, stallIsBuffering = false), attach(k, "player", mpv, stallIsBuffering = false))
        exoPlayingUnattended(k, exo)
        val offsBefore = offs()
        replayOnnFailure(k, exo, mpv)
        assertTrue("the replay reproduces the customer-visible gap without the fix", offs() > offsBefore)
        assertTrue(events.any { it.startsWith("playback live not playing (grace 10 s)") })
        jobs.forEach(Job::cancel)
    }

    @Test fun `repeated re-buffer flaps and automatic recoveries hold with no gap`() = runTest {
        val k = policy()
        val exo = Engine()
        val job = attach(k, "live", exo, stallIsBuffering = true)
        exoPlayingUnattended(k, exo)
        val offsBefore = offs()
        repeat(5) { round ->
            val base = 30_000L + round * 120_000L
            // Twelve re-buffers in half a second, then a few seconds stuck READY/not playing...
            repeat(12) { i ->
                k.to(base + i * 40L); exo.playing.value = false; exo.buffering.value = true; runCurrent()
                k.to(base + i * 40L + 20); exo.buffering.value = false; runCurrent()
            }
            k.to(base + 9_000)
            // ...then the engine's own reconnect brings it back and it plays for a while.
            exo.buffering.value = true; runCurrent()
            k.to(base + 11_000); exo.buffering.value = false; exo.playing.value = true; runCurrent()
            k.progress("live")
            k.to(base + 110_000); k.progress("live")
        }
        assertTrue(k.keepOn.value)
        assertEquals("no gap through five rounds of flaps and recoveries", offsBefore, offs())
        job.cancel()
    }

    @Test fun `a stall that never recovers is bounded by the 10 minute no-progress rule`() = runTest {
        val k = policy()
        val exo = Engine()
        val job = attach(k, "live", exo, stallIsBuffering = true)
        exoPlayingUnattended(k, exo)
        k.progress("live")
        exo.playing.value = false; runCurrent() // stuck READY/not playing, no error, no customer pause
        // Flapping does not refresh the progress clock: only real progress does.
        repeat(100) { exo.buffering.value = true; runCurrent(); clock += 3_000; exo.buffering.value = false; runCurrent(); clock += 3_000; k.tick() }
        assertTrue("600 s of no progress", clock - 30_000 >= PlaybackKeepAwake.STALE_MS)
        k.to(clock + PlaybackKeepAwake.TICK_MS)
        assertFalse("never an indefinite hold", k.keepOn.value)
        assertTrue(events.any { it == "playback live made no progress for 10 min: keep-awake released" })
        job.cancel()
    }

    @Test fun `a customer pause on Live still releases at once`() = runTest {
        val k = policy()
        val exo = Engine()
        val job = attach(k, "live", exo, stallIsBuffering = true)
        exoPlayingUnattended(k, exo)
        exo.paused.value = true; runCurrent()   // togglePlayPause(): pausedByUser is set before pause()
        exo.playing.value = false; runCurrent()
        assertFalse(k.keepOn.value)
        assertTrue(events.any { it == "playback live paused" })
        job.cancel()
    }

    @Test fun `a stopped channel is a stop, not a stall`() = runTest {
        val k = policy()
        val exo = Engine()
        val job = attach(k, "live", exo, stallIsBuffering = true)
        exoPlayingUnattended(k, exo)
        k.deliberateStop()
        exo.playing.value = false; exo.media.value = false; runCurrent()
        assertFalse("a deliberate stop releases at once", k.keepOn.value)
        job.cancel()
    }

    @Test fun `a terminal failure releases at once when the recovery gives up`() = runTest {
        val k = policy()
        val exo = Engine()
        val job = attach(k, "live", exo, stallIsBuffering = true)
        exoPlayingUnattended(k, exo)
        exo.playing.value = false; exo.buffering.value = true; runCurrent()
        k.to(32_000); exo.buffering.value = false; runCurrent() // stall
        k.to(41_000); exo.error.value = PlaybackFailure.Channel; runCurrent()
        assertTrue("kept for the fallback decision", k.keepOn.value)
        k.recoveryGaveUp("live fallback ladder exhausted")
        assertFalse("error on screen: released at once", k.keepOn.value)
        job.cancel()
    }

    @Test fun `VOD keeps its meaning - a not-playing without a pause flag is still a pause`() {
        assertEquals(Activity.PAUSED, PlaybackKeepAwake.liveActivityOf(false, false, false, true, pausedByUser = false, stallIsBuffering = false))
        assertEquals(Activity.BUFFERING, PlaybackKeepAwake.liveActivityOf(false, false, false, true, pausedByUser = false, stallIsBuffering = true))
        assertEquals(Activity.PAUSED, PlaybackKeepAwake.liveActivityOf(false, false, false, true, pausedByUser = true, stallIsBuffering = true))
        assertEquals(Activity.STOPPED, PlaybackKeepAwake.liveActivityOf(false, false, false, false, pausedByUser = false, stallIsBuffering = true))
        assertEquals(Activity.FAILED, PlaybackKeepAwake.liveActivityOf(false, false, true, true, pausedByUser = false, stallIsBuffering = true))
        assertEquals(Activity.ACTIVE, PlaybackKeepAwake.liveActivityOf(true, false, false, true, pausedByUser = false, stallIsBuffering = true))
    }

    @Test fun `wiring - both Live engines treat a stall as buffering, mpv only for live content`() {
        val module = (File("src/main/java/tv/own/owntv/di/PlayerModule.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/di/PlayerModule.kt")).readText()
        assertTrue(module.contains("stallIsBuffering = { p.isLiveContent }"))
        assertTrue(module.contains("stallIsBuffering = { true }"))
    }
}
