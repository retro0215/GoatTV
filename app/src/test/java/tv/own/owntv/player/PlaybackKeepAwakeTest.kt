package tv.own.owntv.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.player.PlaybackKeepAwake.Activity
import tv.own.owntv.player.PlaybackKeepAwake.TileActivity
import java.io.File

/**
 * PLAY-KEEPAWAKE-001: the screensaver appeared during unattended Sports/Live playback. Once the remote has been idle
 * past the device's timeout, Android starts the screensaver the moment FLAG_KEEP_SCREEN_ON drops, and putting the flag
 * back does not end it. So the flag must never drop, not even for a moment, while an automatic fallback or retry
 * hands the channel from one engine to the next; and it must still drop at once for everything deliberate or final.
 *
 * "No gap" is asserted on the policy's own transitions: every change of [PlaybackKeepAwake.keepOn] is logged
 * ("keep-awake on" / "keep-awake off"), and [offs] counts the drops.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackKeepAwakeTest {

    private var clock = 1_000_000L
    private val events = ArrayList<String>()
    private fun policy() = PlaybackKeepAwake(now = { clock }, log = { events += it })
    private fun offs() = events.count { it == "keep-awake off" }
    private fun PlaybackKeepAwake.at(ms: Long) { clock += ms; tick() }

    private fun src(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Before fun clean() = PlaybackSessionLog.clear()

    /** Live (or Sports) full screen on ExoPlayer, playing unattended for a while. */
    private fun liveOnExo(): PlaybackKeepAwake = policy().apply {
        report("live", Activity.ACTIVE)
        repeat(6) { at(5 * 60_000L); progress("live") } // half an hour, remote idle
        assertTrue(keepOn.value)
    }

    // ---------- the Exo -> mpv fallback ----------

    @Test fun `Exo fails, the ladder hands the channel to mpv - the flag never drops`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true) // the engine's error reaches the policy first
        assertTrue("kept for the decision", k.keepOn.value)
        k.at(5)
        k.handoffStarted("live fallback to mpv") // then the ViewModel steps the ladder
        k.report("live", Activity.STOPPED) // previewEngine.stop(): the failed engine is let go
        k.at(508) // the surface hand-off pause
        k.report("player", Activity.BUFFERING) // mpv starts loading
        assertTrue(k.keepOn.value)
        k.at(4_000)
        k.report("player", Activity.ACTIVE); k.progress("player")
        repeat(6) { k.at(5 * 60_000L); k.progress("player") }
        assertTrue(k.keepOn.value)
        assertEquals("no gap at any point", 0, offs())
        assertTrue(events.any { it.startsWith("keep-awake handoff started (live fallback to mpv") })
        assertTrue(events.any { it.startsWith("keep-awake handoff ended: player buffering") })
    }

    @Test fun `the ViewModel may step the ladder before the engine's FAILED arrives - still no gap`() {
        val k = liveOnExo()
        k.handoffStarted("live fallback to mpv")
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.report("live", Activity.STOPPED)
        k.at(600)
        k.report("player", Activity.BUFFERING)
        k.report("player", Activity.ACTIVE)
        assertTrue(k.keepOn.value)
        assertEquals(0, offs())
    }

    @Test fun `a slow next engine is covered past the 10 s grace by the handoff, up to its maximum`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.handoffStarted("live fallback to mpv")
        k.report("live", Activity.STOPPED)
        k.at(25_000) // a Stalker portal resolving a fresh link, a slow panel
        assertTrue("past the 10 s grace, the next engine has not reported yet", k.keepOn.value)
        k.report("player", Activity.BUFFERING)
        k.at(40_000)
        assertTrue("the loading engine holds by itself", k.keepOn.value)
        assertEquals(0, offs())
    }

    @Test fun `mpv to ExoPlayer and an ExoPlayer format rung are handoffs too`() {
        val k = policy()
        k.report("player", Activity.ACTIVE)
        k.report("player", Activity.FAILED, mayHandOff = true) // Live on mpv
        k.handoffStarted("live fallback to ExoPlayer")
        k.report("player", Activity.STOPPED) // stopAndAwaitRelease
        k.at(1_500)
        k.report("live", Activity.BUFFERING)
        k.report("live", Activity.FAILED, mayHandOff = true) // the HLS rung fails before its first frame...
        k.handoffStarted("live fallback to ExoPlayer") // ...the ladder tries the .ts rung on the same engine
        k.at(800)
        k.report("live", Activity.BUFFERING)
        k.report("live", Activity.ACTIVE)
        assertTrue(k.keepOn.value)
        assertEquals(0, offs())
    }

    // ---------- giving up ----------

    @Test fun `retries exhausted - the error is on screen and the flag drops at once`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true)
        assertTrue(k.keepOn.value)
        k.recoveryGaveUp("live fallback ladder exhausted")
        assertFalse(k.keepOn.value)
        assertTrue(events.any { it.startsWith("automatic recovery gave up (live fallback ladder exhausted)") })
    }

    @Test fun `gave up before the FAILED arrived - the late FAILED gets no grace`() {
        val k = liveOnExo()
        k.recoveryGaveUp("live fallback ladder exhausted")
        k.report("live", Activity.FAILED, mayHandOff = true)
        assertFalse(k.keepOn.value)
        assertTrue(events.any { it == "playback live failed: keep-awake released" })
    }

    @Test fun `a handoff whose last rung fails too ends with the give-up, not the 60 s maximum`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.handoffStarted("live fallback to mpv")
        k.report("live", Activity.STOPPED)
        k.at(600)
        k.report("player", Activity.BUFFERING)
        k.report("player", Activity.FAILED, mayHandOff = true)
        k.recoveryGaveUp("live fallback ladder exhausted")
        assertFalse(k.keepOn.value)
    }

    @Test fun `a failure nobody hands off releases when its 10 s grace ends`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.at(9_000); assertTrue(k.keepOn.value)
        k.at(1_001); assertFalse(k.keepOn.value)
    }

    @Test fun `a VOD failure (no automatic fallback follows) still releases at once`() {
        val k = policy()
        k.report("player", Activity.ACTIVE)
        k.report("player", Activity.FAILED) // mayHandOff defaults to false
        assertFalse(k.keepOn.value)
        assertTrue(events.contains("playback player failed: keep-awake released"))
    }

    // ---------- the bound ----------

    @Test fun `the handoff expires after 60 s when no engine ever reports`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.handoffStarted("live fallback to mpv")
        k.report("live", Activity.STOPPED)
        k.at(59_000); assertTrue(k.keepOn.value)
        k.at(1_001); assertFalse(k.keepOn.value)
        assertTrue(events.any { it.startsWith("keep-awake handoff expired after 60 s (live fallback to mpv)") })
        assertEquals(PlaybackKeepAwake.HANDOFF_MAX_MS, 60_000L)
    }

    @Test fun `the 10 minute no-progress rule still applies once the next engine is playing`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.handoffStarted("live fallback to mpv")
        k.report("player", Activity.BUFFERING)
        repeat(21) { k.at(30_000) } // stuck "buffering" for 10.5 min, no progress
        assertFalse(k.keepOn.value)
        assertTrue(events.any { it.contains("player made no progress") })
    }

    // ---------- deliberate releases stay instant ----------

    @Test fun `a deliberate stop during a handoff releases at once`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.handoffStarted("live fallback to mpv")
        k.report("live", Activity.STOPPED)
        k.deliberateStop() // Back while "Trying another way"
        assertFalse(k.keepOn.value)
        assertTrue(events.any { it == "keep-awake handoff cancelled: the customer left the player" })
        k.handoffStarted("live fallback to mpv") // a late ladder step from the abandoned tune
        k.report("player", Activity.STOPPED)
        assertFalse("nothing restarts it inside the deliberate window", k.keepOn.value)
    }

    @Test fun `a customer pause during a handoff releases at once`() {
        val k = policy()
        k.report("player", Activity.ACTIVE)
        k.handoffStarted("live fallback to ExoPlayer")
        k.report("player", Activity.PAUSED, deliberate = true)
        assertFalse("a deliberate report also ends a pending handoff", k.keepOn.value)
        assertTrue(events.any { it.startsWith("keep-awake handoff cancelled: player paused by the customer") })
    }

    @Test fun `a transitional not-playing just before the failure still counts as holding`() {
        val k = liveOnExo()
        k.report("live", Activity.PAUSED) // isPlaying dropped a moment before the error was set
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.at(9_000)
        assertTrue(k.keepOn.value)
        val v = policy()
        v.report("player", Activity.ACTIVE)
        v.report("player", Activity.PAUSED)
        v.report("player", Activity.FAILED) // VOD: the transitional grace does not outlive the failure
        assertFalse(v.keepOn.value)
    }

    @Test fun `backgrounding during a handoff releases at once, and coming back does not revive it`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.handoffStarted("live fallback to mpv")
        k.background()
        assertFalse(k.keepOn.value)
        assertTrue(events.any { it == "keep-awake handoff cancelled: app backgrounded" })
        k.handoffStarted("live fallback to mpv") // ignored off screen
        k.at(1_000)
        k.foreground()
        assertFalse("no holder is playing: nothing to keep on", k.keepOn.value)
    }

    @Test fun `a profile change during a handoff releases at once`() {
        val k = liveOnExo()
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.handoffStarted("live fallback to mpv")
        k.profileTransition()
        assertFalse(k.keepOn.value)
    }

    // ---------- holders overlap ----------

    @Test fun `overlapping holders - a give-up never clears a pin, and a handoff ending keeps the others`() {
        val k = policy()
        k.hold("rooms")
        k.report("live", Activity.ACTIVE)
        k.report("live", Activity.FAILED, mayHandOff = true)
        k.handoffStarted("live fallback to mpv")
        k.recoveryGaveUp("live fallback ladder exhausted")
        assertTrue("Rooms is still open", k.keepOn.value)
        k.release("rooms")
        assertFalse(k.keepOn.value)

        k.report("multiscreen", Activity.ACTIVE)
        k.handoffStarted("live fallback to mpv")
        k.at(61_000); k.progress("multiscreen")
        assertTrue("the handoff expiring never clears a playing holder", k.keepOn.value)
        assertTrue(events.any { it.startsWith("keep-awake handoff expired") })
    }

    @Test fun `the keepers line names the handoff while it holds`() {
        val k = policy()
        k.handoffStarted("live fallback to mpv")
        assertTrue(k.keepOn.value)
        assertTrue(events.any { it == "keep-awake on (handoff)" })
    }

    // ---------- engine flows ----------

    @Test fun `track - a Live engine's failure keeps the grace, a VOD failure does not, reconnects hold`() = runTest {
        val k = policy()
        val playing = MutableStateFlow(false)
        val buffering = MutableStateFlow(false)
        val error = MutableStateFlow<PlaybackFailure?>(null)
        val media = MutableStateFlow(true)
        val paused = MutableStateFlow(false)
        var live = true
        val job = launch { k.track(this, "player", playing, buffering, error, media, paused, MutableStateFlow(0L), failureMayHandOff = { live }) }
        runCurrent()
        playing.value = true; runCurrent()
        assertTrue(k.keepOn.value)
        // An engine-internal reconnect (mpv reconnect options, ExoPlayer's reconnect ladder): buffering, no error.
        playing.value = false; buffering.value = true; runCurrent()
        clock += 45_000; k.tick()
        assertTrue("a reconnect window holds", k.keepOn.value)
        buffering.value = false; error.value = PlaybackFailure.LostConnection; runCurrent()
        assertTrue("Live: kept for the ViewModel's fallback decision", k.keepOn.value)
        k.recoveryGaveUp("live fallback ladder exhausted")
        assertFalse(k.keepOn.value)

        clock += 10_000
        live = false
        error.value = null; playing.value = true; runCurrent()
        assertTrue(k.keepOn.value)
        playing.value = false; error.value = PlaybackFailure.LostConnection; runCurrent()
        assertFalse("VOD: released at once, as before", k.keepOn.value)
        job.cancel()
    }

    // ---------- Multiscreen ----------

    @Test fun `multiscreen with every tile muted tracks the first playing tile`() {
        fun t(playing: Boolean = false, buffering: Boolean = false, failed: Boolean = false) = TileActivity(playing, buffering, failed)
        assertNull(PlaybackKeepAwake.keepAwakeTile(emptyList()))
        assertEquals(1, PlaybackKeepAwake.keepAwakeTile(listOf(t(), t(playing = true), t(playing = true))))
        assertEquals("a failed tile is skipped", 2, PlaybackKeepAwake.keepAwakeTile(listOf(t(playing = true, failed = true), t(), t(playing = true))))
        assertEquals("else the first buffering tile", 2, PlaybackKeepAwake.keepAwakeTile(listOf(t(), t(failed = true), t(buffering = true))))
        assertEquals("else the first tile (it reports its own state)", 0, PlaybackKeepAwake.keepAwakeTile(listOf(t(failed = true), t())))
    }

    @Test fun `multiscreen all muted - the tracked tile holds, and moving to another tile keeps it on`() = runTest {
        val k = policy()
        val loaded = MutableStateFlow(true)
        val noPause = MutableStateFlow(false)
        val tile1 = MutableStateFlow(true)
        val tile2 = MutableStateFlow(true)
        val noErr = MutableStateFlow<PlaybackFailure?>(null)
        var job = launch { k.track(this, "multiscreen", tile1, MutableStateFlow(false), noErr, loaded, noPause) }
        runCurrent()
        assertTrue("all muted still holds", k.keepOn.value)
        job.cancel() // the first tile stopped playing: Multiscreen moves to the next playing tile
        job = launch { k.track(this, "multiscreen", tile2, MutableStateFlow(false), noErr, loaded, noPause) }
        runCurrent()
        assertTrue(k.keepOn.value)
        assertEquals(0, offs())
        job.cancel()
    }

    // ---------- wiring ----------

    @Test fun `wiring - the Live ladder reports handoffs and give-ups, engines say when a failure may hand off`() {
        val vm = src("features/live/LiveViewModel.kt")
        val advance = vm.substringAfter("private suspend fun advanceLadder(").substringBefore("private suspend fun switchToExo(")
        val exhausted = advance.substringAfter("?: run {").substringBefore("return false\n        }")
        assertTrue(exhausted.contains("keepAwake?.recoveryGaveUp(\"live fallback ladder exhausted\")"))
        val stepped = advance.substringAfter("val label = ladder.label(next)")
        assertTrue(stepped.contains("keepAwake?.handoffStarted(if (next.onMpv) \"live fallback to mpv\" else \"live fallback to ExoPlayer\")"))
        assertTrue("the handoff starts before either engine is touched",
            stepped.indexOf("keepAwake?.handoffStarted(") < stepped.indexOf("fallbackToMpv(") &&
                stepped.indexOf("keepAwake?.handoffStarted(") < stepped.indexOf("switchToExo("))
        val module = src("di/AppModule.kt")
        assertTrue("bound by name with the keep-awake owner", module.substringAfter("LiveViewModel(").substringBefore("\n        )").contains("keepAwake = get(),"))
        assertFalse(module.contains("viewModelOf(::LiveViewModel)"))
        val players = src("di/PlayerModule.kt")
        assertTrue(players.contains("failureMayHandOff = { p.isLiveContent }"))
        assertTrue(players.contains("attach(\"live\", e.isPlaying, e.buffering, e.error, e.hasMedia, e.pausedByUser, failureMayHandOff = { true }, stallIsBuffering = { true })"))
        val ms = src("features/multiscreen/MultiscreenScreen.kt")
        assertTrue(ms.contains("PlaybackKeepAwake.keepAwakeTile(tiles.toList())"))
        assertTrue(ms.contains("LaunchedEffect(keepAwakeEngine)"))
    }
}
