package tv.own.owntv.features.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.features.home.HomeAutoPreview
import tv.own.owntv.features.shell.components.AmbientPulse
import tv.own.owntv.player.LiveDiagnosticsLog
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Phase 8B: BUG-017 (Home automatic previews), PERF-011 (ambient pulse), BUG-034 (screensaver restore), BUG-035
 * (diagnostics log) and BUG-033 (mpv → ExoPlayer release order). Decisions and the log are exercised for real;
 * Compose, Media3 and mpv cannot run on the JVM, so their wiring is checked in source and the rest is a device check.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Phase8BLifecycleTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    // ---------- BUG-017 ----------

    @Test fun `BUG-017 - with previews off no YouTube trailer is composed, and a late dwell result is dropped`() {
        assertFalse(HomeAutoPreview.youtubeAllowed(autoPreview = false))
        assertTrue(HomeAutoPreview.youtubeAllowed(autoPreview = true))
        assertNull(HomeAutoPreview.afterDwell("trailer", previewEnabledNow = false))
        assertEquals("trailer", HomeAutoPreview.afterDwell("trailer", previewEnabledNow = true))
    }

    @Test fun `BUG-017 wiring - every automatic entry point uses the gate, the manual trailer screen does not`() {
        val home = source("features/home/HomeScreen.kt")
        val surface = home.substringAfter("private fun HeroPreviewSurface(")
        assertTrue(surface.indexOf("HomeAutoPreview.youtubeAllowed(autoPreview)") in 0 until surface.indexOf("YouTubePlayerView(context)"))
        assertEquals("both surfaces get the gate", 2, Regex("autoPreview = autoPreview,").findAll(home).count())
        assertEquals("hero row: same gate as its ExoPlayer preview", 1, Regex("autoPreview = isPreviewActive,").findAll(home).count())
        assertEquals("the four trailer rows", 4, Regex("autoPreview = previewEnabled,").findAll(home).count())
        // Trailer Stage 1: one dwell (HomeTrailerDwell) serves the four rows; its result still passes the gate.
        assertEquals(1, Regex("HomeAutoPreview\\.afterDwell\\(resolved, previewEnabledNow\\)").findAll(home).count())
        assertTrue(home.contains("resolve = { item?.let { vm.resolveTrailerHero(it) as? HeroItem.TrailerHero } }"))
        val disable = home.substringAfter("vm.setPreviewEnabled(previewEnabled)").substringBefore("DisposableEffect(heroPreviewEngine)")
        assertTrue(disable.contains("activeTrailerItem = null"))
        // BUG-016 (Phase 10J): the deliberate trailer is now drawn by the shell through Trailer(...), still ungated.
        assertTrue("the deliberate trailer is not an automatic preview", home.contains("Trailer(videoKey = key)"))
        assertFalse(source("ui/components/TrailerHost.kt").contains("autoPreview"))
    }

    // ---------- PERF-011 ----------

    @Test fun `PERF-011 - the pulse runs only while the shell is on screen, and the settings still decide`() {
        assertTrue(AmbientPulse.active(pulseSetting = true, animationsOff = false, fullscreen = false, multiscreen = false))
        assertFalse(AmbientPulse.active(true, false, fullscreen = true, multiscreen = false))
        assertFalse(AmbientPulse.active(true, false, fullscreen = false, multiscreen = true))
        assertFalse(AmbientPulse.active(pulseSetting = false, animationsOff = false, fullscreen = false, multiscreen = false))
        assertFalse(AmbientPulse.active(pulseSetting = true, animationsOff = true, fullscreen = false, multiscreen = false))
        val shell = source("features/shell/OwnTVShell.kt").substringAfter("SolidAmbientBackdrop(").substringBefore("modifier = Modifier.fillMaxSize(),")
        assertTrue(shell.contains("AmbientPulse.active(") && shell.contains("fullscreen = playerMode == PlayerMode.FULLSCREEN") && shell.contains("multiscreen = isMultiscreen"))
    }

    // ---------- BUG-034 ----------

    private val scope = TestScope(StandardTestDispatcher())

    @Test fun `BUG-034 - background records exactly the watchers that ran, and repeated cycles accumulate nothing`() {
        val jobs = LiveTuneJobs<String>()
        jobs.exoOutcome = scope.launch { delay(60_000) }
        val first = jobs.onBackground()
        assertTrue(first.exoWatcher); assertFalse(first.mpvWatcher); assertNull(first.zap)
        repeat(20) {
            val s = jobs.onBackground() // screensaver on and off with nothing re-armed in between
            assertFalse(s.exoWatcher || s.mpvWatcher)
        }
        assertNull(jobs.exoOutcome); assertNull(jobs.mpvOutcome); assertNull(jobs.mpvHandoff); assertNull(jobs.pendingZap)
        scope.advanceUntilIdle()
    }

    @Test fun `BUG-034 wiring - the restore re-arms only what ran and a Stalker restore mints a fresh link first`() {
        val vm = source("features/live/LiveViewModel.kt")
        val fg = vm.substringAfter("fun onAppForegrounded() {").substringBefore("\n    }\n")
        assertTrue(fg.contains("if (s.exoWatcher && isStill(channel) && previewEngine.isRestoringOrPlaying) watchExoOutcome(channel)"))
        assertTrue(fg.contains("if (s.mpvWatcher && isStillOnMpv(channel) && player.hasActiveStream) watchMpvOutcome(channel)"))
        assertTrue(fg.indexOf("ensurePlaying(channel)") < fg.indexOf("watchExoOutcome"))
        val engine = source("player/LivePreviewEngine.kt")
        val restore = engine.substringAfter("    fun onAppForegrounded() {").substringBefore("/** BUG-034: the background restore")
        assertTrue(restore.indexOf("provider.freshUrl()") in 0 until restore.lastIndexOf("play(fresh ?: r.url"))
        assertTrue("the stored link is replayed directly only without a provider",
            Regex("""val provider = reconnectUrlProvider\s+if \(provider == null\) \{""").containsMatchIn(restore))
        assertTrue(restore.indexOf("val generation = tuneGeneration") < restore.indexOf("scope.launch"))
        assertTrue(restore.contains("if (tuneGeneration != generation || currentUrl != null) return@launch"))
        assertTrue("the re-armed watcher waits, it does not read IDLE", restore.indexOf("_state.value = State.LOADING") < restore.indexOf("scope.launch"))
    }

    // ---------- BUG-035 ----------

    private var wasEnabled = LiveDiagnosticsLog.enabled

    @After fun resetLog() {
        LiveDiagnosticsLog.useForTest(null, null)
        LiveDiagnosticsLog.enabled = wasEnabled
    }

    /** An executor the test runs by hand: proves nothing is written on the caller's thread. */
    private class ManualExecutor : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks += command }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    @Test fun `BUG-035 - an event never touches the file on the caller's thread, and lines land in order`() {
        val file = tmp.newFile("live_diagnostics.log")
        val writer = ManualExecutor()
        LiveDiagnosticsLog.enabled = true
        LiveDiagnosticsLog.useForTest(file, writer)
        repeat(50) { LiveDiagnosticsLog.event("event $it") }
        assertEquals("nothing written by the caller", 0L, file.length())
        assertEquals("one drain scheduled for the burst", 1, writer.tasks.size)
        writer.runAll()
        assertEquals((0 until 50).map { "event $it" }, file.readLines().map { it.substringAfter(' ').substringAfter(' ') })
    }

    @Test fun `BUG-035 - concurrent loggers keep a consistent, time-ordered record`() {
        val file = tmp.newFile("live_diagnostics.log")
        val writer = java.util.concurrent.Executors.newSingleThreadExecutor()
        LiveDiagnosticsLog.enabled = true
        LiveDiagnosticsLog.useForTest(file, writer)
        val threads = 8
        val each = 100
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) { t -> Thread { start.await(); repeat(each) { LiveDiagnosticsLog.event("t$t-$it") }; done.countDown() }.start() }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        writer.shutdown(); assertTrue(writer.awaitTermination(10, TimeUnit.SECONDS))
        val ring = LiveDiagnosticsLog.snapshot().lines()
        assertEquals(threads * each, ring.size)
        val stamps = ring.map { it.substring(0, 18) } // "MM-dd HH:mm:ss.SSS"
        assertEquals("timestamps never go backwards", stamps.sorted(), stamps)
        assertEquals("the file matches the ring, line for line", ring, file.readLines())
        for (t in 0 until threads) { // each thread's own lines in its own order
            val mine = ring.map { it.substringAfterLast(' ') }.filter { it.startsWith("t$t-") }
            assertEquals((0 until each).map { "t$t-$it" }, mine)
        }
    }

    @Test fun `BUG-035 - a stalled writer cannot grow memory without bound, and the file says what was dropped`() {
        val file = tmp.newFile("live_diagnostics.log")
        val writer = ManualExecutor()
        LiveDiagnosticsLog.enabled = true
        LiveDiagnosticsLog.useForTest(file, writer)
        val total = LiveDiagnosticsLog.MAX_PENDING + 500
        repeat(total) { LiveDiagnosticsLog.event("line $it") }
        writer.runAll()
        val lines = file.readLines()
        assertEquals(LiveDiagnosticsLog.MAX_PENDING + 1, lines.size) // the kept tail + one "dropped" marker
        assertTrue(lines.first().contains("500 diagnostic lines dropped"))
        assertTrue(lines.last().endsWith("line ${total - 1}"))
    }

    @Test fun `BUG-035 - credentials are redacted, and a failing write loses only the file copy`() {
        val unwritable = tmp.newFolder("not-a-file") // appending to a directory fails
        LiveDiagnosticsLog.enabled = true
        LiveDiagnosticsLog.useForTest(unwritable, Executor { it.run() })
        LiveDiagnosticsLog.event("open http://synthuser:synthpass@provider.invalid/live/1.ts")
        val ring = LiveDiagnosticsLog.snapshot()
        assertFalse(ring.contains("synthpass"))
        assertTrue("kept in memory although the file write failed", ring.contains("provider.invalid"))
    }

    // ---------- BUG-033 ----------

    @Test fun `BUG-033 wiring - ExoPlayer opens only after mpv has let go, and a superseded tune stops there`() {
        val start = source("features/live/LiveViewModel.kt").substringAfter("private suspend fun startOnExo(channel: ChannelEntity) {")
            .substringBefore("private fun startOnExoStalker(")
        val wait = start.indexOf("player.stopAndAwaitRelease()")
        assertTrue(wait > 0)
        assertTrue("only when mpv holds a stream", start.indexOf("if (player.hasActiveStream) {") in 0 until wait)
        assertTrue(start.indexOf("if (!_liveOnExo.value || _previewChannel.value?.streamUrl != channel.streamUrl) return") in wait until start.indexOf("previewEngine.play("))
        assertFalse("no new fixed delay on this path", start.substringBefore("previewEngine.play(").contains("delay("))
    }
}
