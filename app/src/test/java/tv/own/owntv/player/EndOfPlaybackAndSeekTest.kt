package tv.own.owntv.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.home.ContinueAction
import tv.own.owntv.features.home.ContinueActions
import tv.own.owntv.features.shell.MainSection
import tv.own.owntv.features.shell.PlayerCompletion
import tv.own.owntv.features.shell.PlayerExitSettle
import java.io.File

/**
 * Phase 10O Stage 6B-4 / 6B-5 and PLAYER-EXIT-SLOW-001: the end of a film or a series finale leaves the player for the
 * details page, rapid seeks become one, and a Back during the return from full screen is not misrouted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EndOfPlaybackAndSeekTest {

    // ---- 6B-5: seek coalescing ----

    private val scope = TestScope(StandardTestDispatcher())
    private val applied = mutableListOf<Long>()
    private val seeks = SeekCoalescer(scope) { applied += it }

    @Test fun `presses close together become one seek to the sum, shown at once`() {
        var shown = 0L
        repeat(10) { shown = seeks.seekBy(30_000, currentMs = 60_000, durationMs = 7_200_000); scope.advanceTimeBy(300) }
        assertEquals("each press moves the target on from the last one", 360_000L, shown)
        assertEquals(360_000L, seeks.pendingTarget)
        assertTrue("nothing applied while presses keep coming", applied.isEmpty())
        scope.advanceTimeBy(SeekCoalescer.WINDOW_MS + 1); scope.runCurrent()
        assertEquals("exactly one seek, to the final target", listOf(360_000L), applied)
        assertNull(seeks.pendingTarget)
    }

    @Test fun `presses far apart are separate seeks, each from the then current position`() {
        seeks.seekBy(30_000, 60_000, 7_200_000); scope.advanceTimeBy(1_000); scope.runCurrent()
        seeks.seekBy(-10_000, 95_000, 7_200_000); scope.advanceTimeBy(1_000); scope.runCurrent()
        assertEquals(listOf(90_000L, 85_000L), applied)
    }

    @Test fun `a target stays inside the title and short of its very end`() {
        assertEquals(0L, seeks.seekBy(-300_000, 60_000, 7_200_000))
        seeks.cancel()
        assertEquals(7_200_000L - SeekCoalescer.END_GUARD_MS, seeks.seekBy(600_000, 7_000_000, 7_200_000))
        seeks.cancel()
        assertEquals("unknown length: no upper bound", 9_999_000L, SeekCoalescer.clamp(9_999_000, 0))
    }

    @Test fun `a new title or a stop drops the pending seek`() {
        seeks.seekBy(30_000, 0, 7_200_000)
        seeks.cancel()
        scope.advanceTimeBy(5_000); scope.runCurrent()
        assertTrue(applied.isEmpty())
        assertNull(seeks.pendingTarget)
    }

    // ---- 6B-4: where a finished title goes ----

    @Test fun `a finished film or finale opens its details page from full screen only`() {
        assertEquals(PlayerCompletion.Destination.MOVIE_DETAILS, PlayerCompletion.destination(true, MainSection.MOVIES, true, false))
        assertEquals(PlayerCompletion.Destination.MOVIE_DETAILS, PlayerCompletion.destination(true, MainSection.HOME, true, false))
        assertEquals(PlayerCompletion.Destination.SERIES_DETAILS, PlayerCompletion.destination(true, MainSection.SERIES, false, true))
        assertEquals("mini player / audio bar just close", PlayerCompletion.Destination.CLOSE, PlayerCompletion.destination(false, MainSection.MOVIES, true, false))
        assertEquals("a download returns to Downloads", PlayerCompletion.Destination.CLOSE, PlayerCompletion.destination(true, MainSection.DOWNLOADS, true, false))
        assertEquals("a title no view model started", PlayerCompletion.Destination.CLOSE, PlayerCompletion.destination(true, MainSection.SEARCH, false, false))
    }

    @Test fun `the Continue chip opens the details of a finished title instead of resuming at its end`() {
        assertEquals(ContinueAction.DETAILS, ContinueActions.of(5_990_000, 6_000_000, ContinueAction.PLAY))
        assertEquals("the Mark-watched sentinel", ContinueAction.DETAILS, ContinueActions.of(1, 1, ContinueAction.NEXT_UP))
        assertEquals(ContinueAction.RESUME, ContinueActions.of(3_000_000, 6_000_000, ContinueAction.PLAY))
        assertEquals(ContinueAction.PLAY, ContinueActions.of(0, 0, ContinueAction.PLAY))
        assertEquals(ContinueAction.NEXT_UP, ContinueActions.of(0, 0, ContinueAction.NEXT_UP))
        assertEquals("unknown length: resume, never guess finished", ContinueAction.RESUME, ContinueActions.of(3_000, 0, ContinueAction.PLAY))
    }

    // ---- PLAYER-EXIT-SLOW-001 ----

    @Test fun `a Back during the return from full screen is swallowed, and only then`() {
        assertTrue(PlayerExitSettle.swallowsBack(nowMs = 10_500, exitedAtMs = 10_000, restorePending = true))
        assertFalse("focus already back on the card", PlayerExitSettle.swallowsBack(10_500, 10_000, restorePending = false))
        assertFalse("the window is over", PlayerExitSettle.swallowsBack(10_000 + PlayerExitSettle.WINDOW_MS, 10_000, true))
        assertFalse("never left full screen", PlayerExitSettle.swallowsBack(500, 0, true))
    }

    // ---- wiring (source checks: the player needs mpv and a surface) ----

    private fun src(path: String): String =
        (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path")).readText()

    @Test fun `wiring - every end-of-file path that continues nothing completes the title`() {
        val p = src("player/OwnTVPlayer.kt")
        val exo = p.substringAfter("private fun onExoEnded() {").substringBefore("private fun captureFreezeThen")
        assertTrue("ExoPlayer end", exo.contains("} else if (reachedEnd) {") && exo.contains("finishCompletedAt(loadGeneration)"))
        val mpv = p.substringAfter("// A VOD finished. If it reached the end").substringBefore("// The item did NOT reach its end")
        assertTrue("mpv end", mpv.contains("} else if (reachedEnd) {") && mpv.contains("finishCompletedAt(loadGeneration)"))
        assertEquals("both season ends remember their load", 2, Regex("""emitQueueEnded\(gen\)""").findAll(p).count())
        val finish = p.substringAfter("private fun finishCompletedAt(gen: Int) {").substringBefore("private fun emitQueueEnded")
        assertTrue("a later load or a stop is never completed", finish.contains("gen != loadGeneration") && finish.contains("currentUrl == null"))
        assertTrue(finish.contains("_isPlaying.value = false") && finish.contains("_completions.value"))
    }

    @Test fun `wiring - the shell leaves the player on a completion, and pending seeks hold the position`() {
        val shell = src("features/shell/OwnTVShell.kt")
        val effect = shell.substringAfter("val completions by player.completions").substringBefore("BackHandler {")
        assertTrue(effect.indexOf("movieVm.movieOnPlayer()") in 0 until effect.indexOf("exitPlayer()"))
        assertTrue(effect.contains("openMovieDetails(it)") && effect.contains("seriesVm.openSeries(it)"))
        val back = shell.substringAfter("BackHandler {").substringBefore("// ---- Programme reminders")
        assertTrue("full screen exits first, then the settle guard", back.indexOf("exitPlayer()") < back.indexOf("PlayerExitSettle.swallowsBack"))
        val p = src("player/OwnTVPlayer.kt")
        assertTrue(p.contains("if (seeks.pendingTarget == null) _position.value = value * 1000"))
        assertTrue(p.contains("if (seeks.pendingTarget == null) _position.value = positionMs"))
        val stop = p.substringAfter("    fun stop() {").substringBefore("    fun endForProfileChange()")
        assertTrue(stop.contains("seeks.cancel()"))
        val load = p.substringAfter("    private fun loadUrl(")
        assertTrue("a pending seek is dropped before the new load starts", load.substringBefore("loadGeneration++").contains("seeks.cancel()"))
        assertTrue("a new title (not a retry) gets the full cache back", load.substringAfter("if (resetRetries) {").substringBefore("autoNextCancelled = false").contains("restoreTrimmedCache()"))
    }
}
