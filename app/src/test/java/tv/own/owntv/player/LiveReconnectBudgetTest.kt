package tv.own.owntv.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BUG-008 (Phase 10B): mpv's live reconnect budget is no longer refilled by every audio tick, so "audio but no
 * picture" and "plays 2.5 s then freezes" are bounded; legitimate audio-only channels, Audio Mode and late first
 * frames are not treated as failures; and the no-video case is handed to the fallback ladder first.
 *
 * The decision pieces run here; mpv itself cannot run on the JVM, so its wiring is checked in source.
 */
class LiveReconnectBudgetTest {

    private val poll = OwnTVPlayer.LIVE_STALL_POLL_MS

    /**
     * The watchdog's per-poll decisions for a stream whose audio clock keeps advancing, replayed against the budget
     * exactly as OwnTVPlayer applies them. Returns the number of reconnects before the error appears, or -1 when it
     * never appears within [polls].
     */
    private fun reconnectsBeforeError(budget: LiveReconnectBudget, polls: Int, picture: (Long) -> Boolean): Int {
        var noVideo = 0
        var now = 0L
        repeat(polls) {
            now += poll
            val noPicture = !picture(now)
            budget.noteProgress(now, pictureOk = !noPicture)
            if (!noPicture) { noVideo = 0; return@repeat }
            if (++noVideo < OwnTVPlayer.LIVE_STALL_LIMIT) return@repeat
            noVideo = 0
            if (!budget.tryConsume()) return budget.used
        }
        return -1
    }

    @Test fun `audio without video is bounded - the error appears after the budget, it no longer loops forever`() {
        val budget = LiveReconnectBudget(OwnTVPlayer.MAX_LIVE_RECONNECTS)
        val reconnects = reconnectsBeforeError(budget, polls = 10_000) { false } // never a single frame
        assertEquals(OwnTVPlayer.MAX_LIVE_RECONNECTS, reconnects)
        assertTrue(budget.exhausted)
    }

    @Test fun `the original defect - resetting on every audio tick never reached the cap`() {
        // What the watchdog did before: the budget went back to 0 on each poll whose position advanced.
        var used = 0
        var noVideo = 0
        var errors = 0
        repeat(10_000) {
            used = 0 // the old reset, one line above the no-video branch
            if (++noVideo < OwnTVPlayer.LIVE_STALL_LIMIT) return@repeat
            noVideo = 0
            if (used < OwnTVPlayer.MAX_LIVE_RECONNECTS) used++ else errors++
        }
        assertEquals("the old shape reconnects forever and never shows the error", 0, errors)
    }

    @Test fun `a brief recovery between failures does not refill the budget`() {
        val b = LiveReconnectBudget(3)
        assertTrue(b.tryConsume())
        b.noteProgress(1_000, pictureOk = true)
        b.noteProgress(30_000, pictureOk = true) // 29 s of picture: not yet a minute
        assertEquals(1, b.used)
        b.noteUnhealthy() // froze again
        b.noteProgress(31_000, pictureOk = true)
        b.noteProgress(60_000, pictureOk = true) // 29 s since the last failure
        assertEquals(1, b.used)
    }

    @Test fun `a minute of healthy playback with a picture forgives past failures`() {
        val b = LiveReconnectBudget(6)
        repeat(4) { b.tryConsume() }
        assertFalse(b.noteProgress(0, pictureOk = true))
        assertFalse(b.noteProgress(LiveReconnectBudget.HEALTHY_MS - 1, pictureOk = true))
        assertTrue(b.noteProgress(LiveReconnectBudget.HEALTHY_MS, pictureOk = true))
        assertEquals(0, b.used)
        assertEquals("same rule as the ExoPlayer live engine", LivePreviewEngine.HEALTHY_MS, LiveReconnectBudget.HEALTHY_MS)
    }

    @Test fun `audio progress without a picture never forgives the budget`() {
        val b = LiveReconnectBudget(6)
        b.tryConsume()
        var now = 0L
        repeat(200) { now += poll; b.noteProgress(now, pictureOk = false) }
        assertEquals(1, b.used)
    }

    @Test fun `a feed that plays 2_5 s then freezes is bounded too`() {
        val b = LiveReconnectBudget(OwnTVPlayer.MAX_LIVE_RECONNECTS)
        var now = 0L
        var errorShown = false
        repeat(1_000) {
            now += poll
            b.noteProgress(now, pictureOk = true) // one healthy poll after each reconnect
            repeat(OwnTVPlayer.LIVE_STALL_LIMIT) { now += poll; b.noteUnhealthy() } // then frozen
            if (!b.tryConsume()) { errorShown = true; return@repeat }
        }
        assertTrue(errorShown)
    }

    @Test fun `a new item starts with a full budget`() {
        val b = LiveReconnectBudget(2)
        b.tryConsume(); b.tryConsume()
        assertFalse(b.tryConsume())
        b.reset()
        assertTrue(b.tryConsume())
    }

    @Test fun `legitimate audio-only channels and Audio Mode are never a no-video failure`() {
        // A radio channel: no video track selected at all.
        assertFalse(LiveNoVideoCheck.noPicture(audioMode = false, videoCodec = null, heightPx = 0))
        // Audio Mode: the app turned the picture off on purpose.
        assertFalse(LiveNoVideoCheck.noPicture(audioMode = true, videoCodec = "h264", heightPx = 0))
        // A video track that decodes.
        assertFalse(LiveNoVideoCheck.noPicture(audioMode = false, videoCodec = "hevc", heightPx = 2160))
        // A video track with no frame yet.
        assertTrue(LiveNoVideoCheck.noPicture(audioMode = false, videoCodec = "h264", heightPx = 0))
        // And a radio channel forgives the budget normally.
        val b = LiveReconnectBudget(6)
        assertEquals(-1, reconnectsBeforeError(b, polls = 500) { true })
    }

    @Test fun `a delayed first frame is not a failure`() {
        // The picture arrives 7.5 s in (three polls): no reconnect is spent.
        val b = LiveReconnectBudget(6)
        assertEquals(-1, reconnectsBeforeError(b, polls = 200) { now -> now > 3 * poll })
        assertEquals(0, b.used)
    }

    @Test fun `the ladder says whether another rung is left`() = runBlocking {
        val ladder = LiveLadder()
        ladder.arm("http://example.invalid/live/1.ts", EnginePreference.EXO_FIRST) { false }
        assertTrue(ladder.hasNext()) // exo -> mpv
        ladder.advance()
        assertFalse(ladder.hasNext()) // on mpv, nothing after it: mpv keeps its own bounded reconnects
        ladder.arm("http://example.invalid/live/2.ts", EnginePreference.EXO_FIRST, budgetMs = 1_000, nowMs = 0) { false }
        assertFalse("an expired budget has no next rung", ladder.hasNext(nowMs = 1_000))
    }

    // ---- wiring (mpv cannot run on the JVM) ----

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `wiring - the watchdog no longer resets the budget on progress and hands no-video to the ladder first`() {
        val p = source("player/OwnTVPlayer.kt")
        assertFalse("the per-poll reset is gone", p.contains("liveStallReconnects = 0"))
        assertFalse(Regex("""liveStallReconnects\+\+""").containsMatchIn(p))
        val watchdog = p.substringAfter("var noVideoStalls = 0").substringBefore("private fun startLoad(")
        assertTrue(watchdog.contains("liveReconnects.noteProgress(System.currentTimeMillis(), pictureOk = !noPicture)"))
        assertFalse("only a minute of healthy playback forgives the budget", watchdog.contains("liveReconnects.reset()"))
        val handoff = watchdog.indexOf("if (liveNoVideoHandoff?.invoke() == true)")
        val noVideoConsume = watchdog.indexOf("if (liveReconnects.tryConsume()) {", startIndex = handoff)
        assertTrue("handoff is asked before mpv reconnects", handoff in 0 until noVideoConsume)
        assertTrue(watchdog.contains("_error.value = PlaybackFailure.AudioNoVideo"))
        // The mid-play reconnect keeps the attempt it spent (retry() alone refilled the budget).
        assertTrue(p.contains("reload(url, isLive = true, resetRetries = true, keepLiveBudget = true)"))
        assertTrue(p.contains("if (!keepLiveBudget) liveReconnects.reset() // genuinely new item"))
        assertTrue(p.contains("} else if (liveReconnects.exhausted) {"))
    }

    @Test fun `wiring - Live TV installs the handoff only while it owns the mpv channel`() {
        val vm = source("features/live/LiveViewModel.kt")
        val watch = vm.substringAfter("private fun watchMpvOutcome(channel: ChannelEntity) {").substringBefore("mpvOutcomeJob = viewModelScope.launch {\n            val failure")
        assertTrue(watch.contains("!isStillOnMpv(channel) || !ladder.owns(channel.streamUrl) || !ladder.hasNext() || !tuneFeedback.isCurrent(feedbackToken)"))
        assertTrue(watch.contains("mpvHandoffJob = viewModelScope.launch"))
        assertTrue(vm.substringAfter("private fun endTuneFeedback() {").substringBefore("\n    }").contains("player.liveNoVideoHandoff = null"))
        assertTrue(vm.substringAfter("private suspend fun startOnExo(channel: ChannelEntity) {").substringBefore("val source").contains("player.liveNoVideoHandoff = null"))
    }
}
