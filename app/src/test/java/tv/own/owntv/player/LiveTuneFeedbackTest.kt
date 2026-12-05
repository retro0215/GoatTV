package tv.own.owntv.player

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
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.features.live.LiveTuneJobs
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * BUG-010 and PERF-007 (Phase 10B): a failed Stalker link lookup is shown (with Retry) instead of failing silently,
 * the customer is told when a channel is still connecting, trying another way or reconnecting, Back cancels a
 * pending tune, and no cancelled or outdated work can start playback or show its failure on another channel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveTuneFeedbackTest {

    private val f = LiveTuneFeedback()

    // ---- loading feedback ----

    @Test fun `a quick channel never flashes anything, a slow one says it is still connecting`() {
        f.begin(0)
        assertEquals(LiveTuneStatus(), f.status(LiveTuneFeedback.SPINNER_DELAY_MS - 1, engineBuffering = true))
        assertEquals(LiveTuneStatus.Stage.CONNECTING, f.status(LiveTuneFeedback.SPINNER_DELAY_MS, true).stage)
        assertTrue(f.status(1_000, true).showsSpinner)
        assertEquals(LiveTuneStatus.Stage.STILL_CONNECTING, f.status(LiveTuneFeedback.STILL_CONNECTING_MS, true).stage)
        assertFalse(f.status(LiveTuneFeedback.CANCEL_HINT_MS - 1, true).cancelHint)
        assertTrue("Press Back to cancel", f.status(LiveTuneFeedback.CANCEL_HINT_MS, true).cancelHint)
    }

    @Test fun `a fallback step says another way is being tried, and the first frame clears everything`() {
        val t = f.begin(0)
        f.onFallback(t)
        assertEquals(LiveTuneStatus.Stage.TRYING_ANOTHER_WAY, f.status(1_000, true).stage)
        f.onOpened(t)
        assertEquals(LiveTuneStatus(), f.status(30_000, engineBuffering = false))
    }

    @Test fun `after opening, only a longer re-buffer says reconnecting`() {
        val t = f.begin(0)
        f.onOpened(t)
        assertEquals(LiveTuneStatus(), f.status(10_000, engineBuffering = true)) // a brief re-buffer: nothing extra
        assertEquals(LiveTuneStatus(), f.status(10_000 + LiveTuneFeedback.RECONNECTING_AFTER_MS - 1, true))
        assertEquals(LiveTuneStatus.Stage.RECONNECTING, f.status(10_000 + LiveTuneFeedback.RECONNECTING_AFTER_MS, true).stage)
        assertEquals("recovered", LiveTuneStatus(), f.status(20_000, engineBuffering = false))
        assertEquals("a new stall starts its own clock", LiveTuneStatus(), f.status(20_500, engineBuffering = true))
    }

    @Test fun `the feedback is words only - no deadline ends a tune`() {
        f.begin(0)
        // Ten minutes in, still connecting: nothing gives up on the customer's behalf (no hard 30 s cap).
        val s = f.status(600_000, engineBuffering = true)
        assertEquals(LiveTuneStatus.Stage.STILL_CONNECTING, s.stage)
        assertNull(s.failure)
    }

    // ---- link failures ----

    private val linkFailure = LiveTuneStatus.LinkFailure(PlaybackFailure.StreamLink, PlayerFailureReason.NETWORK)

    @Test fun `a link failure is shown with the error overlay, not the spinner`() {
        val t = f.begin(0)
        assertTrue(f.onFailed(t, linkFailure))
        val s = f.status(1_000, engineBuffering = false)
        assertEquals(linkFailure, s.failure)
        assertFalse(s.showsSpinner)
    }

    @Test fun `an old channel's failure never appears on the newly selected channel`() {
        val first = f.begin(0)
        val second = f.begin(500) // rapid zap while the first lookup is still running
        assertFalse(f.onFailed(first, linkFailure))
        assertNull(f.status(600, true).failure)
        assertTrue(f.isCurrent(second))
        f.onFailed(second, linkFailure)
        f.begin(2_000) // Retry, or another channel: the failure goes
        assertNull(f.status(2_100, true).failure)
    }

    @Test fun `leaving playback invalidates every outstanding lookup and watcher`() {
        val t = f.begin(0)
        f.end()
        assertFalse(f.isCurrent(t))
        assertFalse(f.onFailed(t, linkFailure))
        f.onFallback(t); f.onOpened(t)
        assertEquals(LiveTuneStatus(), f.status(30_000, true))
    }

    @Test fun `failures are classified from reliable signals only`() {
        fun reason(e: Throwable) = StalkerLinkFailures.classify(e).reason
        assertEquals(PlayerFailureReason.PORTAL_AUTH, reason(StalkerClient.StalkerAuthException("Portal returned an empty payload")))
        assertEquals(PlayerFailureReason.HTTP_401, reason(StalkerClient.StalkerHttpException(401, "HTTP 401")))
        assertEquals(PlayerFailureReason.HTTP_403, reason(StalkerClient.StalkerHttpException(403, "HTTP 403")))
        assertEquals(PlayerFailureReason.HTTP_404, reason(StalkerClient.StalkerHttpException(404, "HTTP 404")))
        assertEquals(PlayerFailureReason.ONE_SESSION_PROVIDER, reason(StalkerClient.StalkerHttpException(458, "HTTP 458")))
        assertEquals(PlayerFailureReason.HTTP_509, reason(StalkerClient.StalkerHttpException(509, "HTTP 509")))
        for (code in listOf(429, 500, 502, 503)) {
            assertEquals(PlayerFailureReason.PORTAL_BUSY, reason(StalkerClient.StalkerHttpException(code, "HTTP $code")))
        }
        assertEquals(PlayerFailureReason.NETWORK, reason(SocketTimeoutException("timeout")))
        assertEquals(PlayerFailureReason.NETWORK, reason(UnknownHostException("portal.example.invalid")))
        assertNull("no guess for an unknown failure", reason(IllegalStateException("?")))
        assertNull(reason(StalkerClient.StalkerHttpException(418, "HTTP 418")))
        assertEquals(PlaybackFailure.StreamLink, StalkerLinkFailures.classify(IllegalStateException("?")).failure)
    }

    @Test fun `a failure never carries the portal address, credentials or a playback URL`() {
        val secret = "http://portal.example.invalid/stalker_portal/server/load.php?mac=00:1A:79:00:00:01&token=synthetic-token"
        val f = StalkerLinkFailures.classify(StalkerClient.StalkerHttpException(503, "HTTP 503 for $secret"))
        assertFalse(f.toString().contains("example.invalid"))
        assertFalse(f.toString().contains("synthetic-token"))
        assertFalse(f.toString().contains("00:1A:79"))
    }

    // ---- cancellation (real coroutines on a virtual clock) ----

    private val scope = TestScope(StandardTestDispatcher())
    private val jobs = LiveTuneJobs<String>()

    @Test fun `Back during a pending Stalker lookup cancels it, and it never starts playback later`() {
        var played = false
        jobs.stalkerFullscreen = scope.launch { delay(5_000); played = true } // create_link still running
        scope.advanceTimeBy(1_000)
        jobs.onFullscreenExit()
        scope.advanceUntilIdle()
        assertFalse(played)
    }

    @Test fun `Back during a pending mpv tune cancels the handoff and mpv's outcome watcher`() {
        var started = false
        var ladderSteps = 0
        jobs.mpvHandoff = scope.launch { delay(OwnTVPlayer.SURFACE_HANDOFF_MS); started = true }
        jobs.mpvOutcome = scope.launch { delay(35_000); ladderSteps++ } // a late mpv failure walking back to Exo
        jobs.onFullscreenExit()
        scope.advanceUntilIdle()
        assertFalse(started)
        assertEquals(0, ladderSteps)
    }

    @Test fun `stopping or backgrounding cancels a pending lookup too`() {
        for (exit in listOf<() -> Unit>({ jobs.onStop() }, { jobs.onBackground() })) {
            var played = false
            jobs.stalkerFullscreen = scope.launch { delay(5_000); played = true }
            exit()
            scope.advanceUntilIdle()
            assertFalse(played)
        }
    }

    // ---- wiring ----

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `wiring - a failed fullscreen lookup is shown, the UHD decoder is released only after a good one`() {
        val vm = source("features/live/LiveViewModel.kt")
        val exo = vm.substringAfter("private fun startOnExoStalker(").substringBefore("/** Start [channel] on the full mpv engine")
        assertTrue(exo.contains("tuneJobs.stalkerFullscreen = viewModelScope.launch"))
        assertTrue(exo.contains("catch (e: kotlinx.coroutines.CancellationException) {\n                throw e"))
        assertTrue(exo.contains("onStalkerLinkFailed(channel, token, e, onExo = true)"))
        val lookup = exo.indexOf("streamUrlResolver.resolve(source, channel.streamUrl)")
        val release = exo.indexOf("previewEngine.releaseDecoderForUhd()")
        assertTrue("released after the lookup", lookup in 0 until release)
        assertTrue(exo.contains("if (_previewChannel.value?.streamUrl != channel.streamUrl || !_liveOnExo.value || !tuneFeedback.isCurrent(token)) return@launch"))
        assertFalse("no silent return any more", exo.contains(".getOrNull() ?: return@launch"))

        val mpv = vm.substringAfter("private suspend fun fallbackToMpv(").substringBefore("private var mpvOutcomeJob")
        assertTrue(mpv.contains("onStalkerLinkFailed(channel, token, e, onExo = false)"))
        assertFalse(mpv.contains(".getOrNull() ?: return\n"))

        val failed = vm.substringAfter("private fun onStalkerLinkFailed(").substringBefore("fun retryTune()")
        assertTrue("the old channel stops", failed.contains("previewEngine.stop()") && failed.contains("player.stop()"))
        assertTrue(failed.contains("if (!tuneFeedback.onFailed(token, failure)) return"))
        assertTrue(vm.contains("fun retryTune() {\n        val channel = _previewChannel.value ?: return\n        ensurePlaying(channel)"))
    }

    @Test fun `wiring - each tune begins the feedback, each exit ends it`() {
        val vm = source("features/live/LiveViewModel.kt")
        // BUG-025: between the two only the profile check, so a start dropped by a profile change shows no "connecting".
        val armed = vm.substringAfter("armLadder(channel, preference)\n        if (epoch != transitions.epoch) return").substringAfter("\n")
        assertTrue(armed.startsWith("        beginTuneFeedback()\n"))
        assertTrue(vm.substringAfter("fun onFullscreenExited() {").substringBefore("_liveOnExo.value = false").contains("endTuneFeedback()"))
        assertTrue(vm.substringAfter("fun clearLiveOnExo() {").substringBefore("exoOutcomeJob?.cancel()").contains("endTuneFeedback()"))
        assertTrue(vm.substringAfter("fun onAppBackgrounded() {").substringBefore("stalkerPreviewCmd = null").contains("endTuneFeedback()"))
        assertTrue(vm.contains("tuneFeedback.onOpened(feedbackToken)")) // both engines
        assertEquals(2, Regex("tuneFeedback\\.onOpened\\(feedbackToken\\)").findAll(vm).count())
        assertTrue(vm.contains("tuneFeedback.onFallback(tuneFeedback.currentToken)"))
    }

    @Test fun `wiring - the HUD shows the failure with Retry and the words under the existing spinner`() {
        val hud = source("player/PlayerHud.kt")
        assertTrue(hud.contains("val tuneFailure = tuneStatus?.failure?.takeIf { engineError == null }"))
        assertTrue(hud.contains("onClick = { if (tuneFailure != null && onRetryTune != null) onRetryTune() else player.retry() }"))
        assertTrue(hud.contains("buffering || tuneStatus?.showsSpinner == true ->"))
        for (key in listOf("player_tune_still_connecting", "player_tune_trying_another_way", "player_tune_reconnecting", "player_tune_back_to_cancel")) {
            assertTrue(key, hud.contains("R.string.$key"))
        }
        val shell = source("features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("tuneStatus = if (isTunedLive) liveTuneStatus else null,"))
        assertTrue(shell.contains("onRetryTune = if (isTunedLive) liveVm::retryTune else null,"))
        val text = source("ui/components/PlayerFailureText.kt")
        assertTrue(text.contains("R.string.player_reason_portal_auth") && text.contains("R.string.player_reason_portal_busy"))
    }
}
