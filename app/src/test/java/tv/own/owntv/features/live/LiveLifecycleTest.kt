package tv.own.owntv.features.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.shell.LivePreviewSections
import tv.own.owntv.features.shell.MainSection
import java.io.File

/**
 * Phase 8A Live TV lifecycle (BUG-002/003/004/005/006/007/009). [LiveTuneJobs] is exercised with real coroutines on
 * a virtual clock; the engines themselves (Media3, mpv) cannot run on the JVM, so their wiring is checked in source
 * and the actual decoder/connection release is a device check.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveLifecycleTest {

    private val scope = TestScope(StandardTestDispatcher())
    private val tuned = mutableListOf<String>()
    private val jobs = LiveTuneJobs<String>()

    /** What LiveViewModel.zapTo does: the tune waits out the zap delay, cancelled by the next press. */
    private fun zap(channel: String) {
        jobs.pendingZap?.cancel()
        jobs.pendingZapChannel = channel
        jobs.pendingZap = scope.launch {
            delay(ZAP_DELAY_MS)
            jobs.pendingZap = null
            jobs.pendingZapChannel = null
            tuned += channel
        }
    }

    @Test fun `rapid zapping opens one stream - the last channel`() {
        listOf("ch1", "ch2", "ch3", "ch4").forEach { zap(it); scope.advanceTimeBy(100) }
        scope.advanceUntilIdle()
        assertEquals(listOf("ch4"), tuned)
    }

    @Test fun `BUG-002 - leaving fullscreen during the zap delay never tunes the channel`() {
        zap("ch2")
        scope.advanceTimeBy(100)
        jobs.onFullscreenExit()
        scope.advanceUntilIdle()
        assertTrue(tuned.isEmpty())
    }

    @Test fun `BUG-002 - stopping playback during the zap delay never tunes the channel`() {
        zap("ch2")
        jobs.onStop()
        scope.advanceUntilIdle()
        assertTrue(tuned.isEmpty())
    }

    @Test fun `BUG-003 - backgrounding cancels every watcher and hands back the pending zap to finish on return`() {
        var ladderSteps = 0
        jobs.exoOutcome = scope.launch { delay(EXO_OPEN_TIMEOUT_MS); ladderSteps++ } // the open watcher
        jobs.mpvOutcome = scope.launch { delay(EXO_OPEN_TIMEOUT_MS); ladderSteps++ }
        zap("ch7")
        val resume = jobs.onBackground()
        scope.advanceUntilIdle()
        assertEquals("no fallback ladder for a stream the app stopped itself", 0, ladderSteps)
        assertTrue(tuned.isEmpty())
        assertEquals("ch7", resume.zap)
        assertNull("nothing pending: nothing to resume", jobs.onBackground().zap)
    }

    @Test fun `BUG-004 - an mpv handoff in flight is cancelled by leaving, stopping or backgrounding`() {
        for (exit in listOf<() -> Unit>({ jobs.onFullscreenExit() }, { jobs.onStop() }, { jobs.onBackground() })) {
            var mpvStarted = false
            jobs.mpvHandoff = scope.launch { delay(SURFACE_HANDOFF_MS); mpvStarted = true }
            exit()
            scope.advanceUntilIdle()
            assertFalse(mpvStarted)
        }
    }

    @Test fun `BUG-006 - a slow preview lookup for an earlier focus never loads`() {
        val first = jobs.previewRequest()
        val second = jobs.previewRequest()
        assertFalse(jobs.isCurrentPreview(first))
        assertTrue(jobs.isCurrentPreview(second))
        jobs.onStop()
        assertFalse("a stop invalidates every lookup", jobs.isCurrentPreview(second))
    }

    @Test fun `BUG-009 - the live preview survives only on the sections that draw it`() {
        val draws = setOf(MainSection.LIVE_TV, MainSection.SPORTS, MainSection.MULTISCREEN, MainSection.EPG)
        for (s in MainSection.values()) {
            assertEquals(s.name, s !in draws, LivePreviewSections.mustStopPreview(s, playerActive = false))
            assertFalse("full screen / mini player keep it: ${s.name}", LivePreviewSections.mustStopPreview(s, playerActive = true))
        }
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    private fun body(src: String, signature: String): String = src.substringAfter(signature).let { rest ->
        // Up to the next top-level member of the class (4-space indent).
        rest.substring(0, Regex("\n    (fun |private |internal |override |val |var |/\\*\\*)").find(rest)?.range?.first ?: rest.length)
    }

    @Test fun `wiring - every exit cancels the pending live work, and the open watcher treats a stop as abandoned`() {
        val vm = source("features/live/LiveViewModel.kt")
        assertTrue(body(vm, "fun onFullscreenExited() {").contains("tuneJobs.onFullscreenExit()"))
        assertTrue(body(vm, "fun clearLiveOnExo() {").contains("tuneJobs.onStop()"))
        val stop = body(vm, "fun stopPreview() {")
        assertTrue(stop.contains("tuneJobs.onStop()") && stop.contains("stalkerPreviewCmd = null")) // BUG-005
        assertTrue(body(vm, "fun onAppBackgrounded() {").contains("tuneJobs.onBackground()"))
        val mpv = body(vm, "private fun startOnMpv(")
        assertTrue("BUG-004: tracked", mpv.contains("mpvHandoffJob = viewModelScope.launch"))
        assertTrue("BUG-005", vm.contains("stalkerPreviewCmd == channel.streamUrl && previewEngine.currentUrl != null &&"))
        assertTrue("BUG-005", vm.contains("if (stalkerPreviewCmd == channel.streamUrl && previewEngine.currentUrl != null) {"))
        assertTrue("BUG-006", vm.contains("if (!tuneJobs.isCurrentPreview(request)) return@launch"))
        assertTrue("BUG-003", vm.contains("if (terminal == tv.own.owntv.player.LivePreviewEngine.State.IDLE) return@launch"))
        assertFalse("no job field of its own left", Regex("private var (pendingZapTuneJob|stalkerPreviewJob|exoOutcomeJob|mpvHandoffJob|mpvOutcomeJob): Job\\? = null").containsMatchIn(vm))

        val shell = source("features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("Lifecycle.Event.ON_STOP -> liveVm.onAppBackgrounded()"))
        assertTrue(shell.contains("Lifecycle.Event.ON_START -> liveVm.onAppForegrounded()"))
        assertTrue("BUG-009", shell.contains("LivePreviewSections.mustStopPreview(selectedSection, playerActive = playerMode != PlayerMode.NONE)"))
        assertTrue("BUG-009", source("di/PlayerModule.kt").contains("get<OwnTVPlayer>().hasActiveStream || get<LivePreviewEngine>().currentUrl != null"))
    }

    @Test fun `wiring - BUG-007 a replay across a delay runs only for the tune it was scheduled for`() {
        val engine = source("player/LivePreviewEngine.kt")
        assertFalse(engine.contains("abandonIfRetuned"))
        val play = engine.substringAfter("        drmConfig: String? = null,\n    ) {")
        assertTrue(play.trimStart().startsWith("tuneGeneration++"))
        assertTrue(engine.substringAfter("    fun stop() {").trimStart().startsWith("tuneGeneration++"))
        val rebuild = engine.substringAfter("private fun rebuildForSettingChange(").substringBefore("// --- \"No sound?")
        assertTrue(rebuild.indexOf("val generation = tuneGeneration") in 0 until rebuild.indexOf("delay(OwnTVPlayer.CORE_RESET_SETTLE_MS)"))
        assertTrue(rebuild.contains("if (tuneGeneration != generation || currentUrl != url) {"))
        val retry = engine.substringAfter("override fun retry() {").substringBefore("override fun selectAudio(")
        assertTrue(retry.indexOf("if (tuneGeneration != generation) return@launch") in 0 until retry.indexOf("play(fresh ?: url"))
    }

    private companion object {
        const val ZAP_DELAY_MS = 400L
        const val EXO_OPEN_TIMEOUT_MS = 12_000L
        const val SURFACE_HANDOFF_MS = 500L
    }
}
