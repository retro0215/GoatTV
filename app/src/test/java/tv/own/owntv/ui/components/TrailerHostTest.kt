package tv.own.owntv.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.ui.components.TrailerPlayerHold.Action
import java.io.File

/**
 * BUG-016: a fullscreen trailer now covers the mini player and pauses the mini or audio player, which resumes only if
 * the trailer paused it. BEHAVIOURAL on the pause rule and the host's requests; source checks for the shell's drawing
 * order and the three screens (Compose UI is not run in unit tests).
 */
class TrailerHostTest {

    private val mpv = Any()
    private val exo = Any()

    @Test fun `a playing mini or audio player is paused for the trailer and resumed after`() {
        val hold = TrailerPlayerHold()
        assertEquals(Action.PAUSE, hold.onChange(trailerOpen = true, playerBehind = true, engine = mpv, isPlaying = true))
        assertEquals(Action.RESUME, hold.onChange(trailerOpen = false, playerBehind = true, engine = mpv, isPlaying = false))
        assertEquals("only once", Action.NONE, hold.onChange(trailerOpen = false, playerBehind = true, engine = mpv, isPlaying = false))
    }

    @Test fun `what the trailer did not pause is never resumed`() {
        val hold = TrailerPlayerHold()
        assertEquals("customer had paused", Action.NONE, hold.onChange(true, playerBehind = true, engine = mpv, isPlaying = false))
        assertEquals(Action.NONE, hold.onChange(false, playerBehind = true, engine = mpv, isPlaying = false))
        assertEquals("no player behind", Action.NONE, hold.onChange(true, playerBehind = false, engine = mpv, isPlaying = true))
        assertEquals(Action.NONE, hold.onChange(false, playerBehind = false, engine = mpv, isPlaying = true))
    }

    @Test fun `closed, opened full screen, another engine or already playing - left as it is`() {
        fun pausedThen(behind: Boolean, engine: Any, playing: Boolean): Action {
            val hold = TrailerPlayerHold()
            hold.onChange(true, playerBehind = true, engine = mpv, isPlaying = true)
            return hold.onChange(false, playerBehind = behind, engine = engine, isPlaying = playing)
        }
        assertEquals("player closed meanwhile", Action.NONE, pausedThen(behind = false, engine = mpv, playing = false))
        assertEquals("a live channel on another engine now", Action.NONE, pausedThen(behind = true, engine = exo, playing = false))
        assertEquals("already playing again", Action.NONE, pausedThen(behind = true, engine = mpv, playing = true))
    }

    @Test fun `the host shows the newest request and a stale clear never removes it`() {
        val host = TrailerHost()
        var exited = 0
        val first = host.show("key1") { exited++ }
        val second = host.show("key2") { exited++ }
        host.clear(first)
        assertEquals("key2", host.current?.videoKey)
        host.current!!.onExit()
        assertEquals(1, exited)
        host.clear(second)
        assertNull(host.current)
    }

    private fun src(path: String) = (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path"))
        .readText().filterNot(Char::isWhitespace)

    @Test fun `wiring - the shell draws the trailer after the video layer and pauses through the hold (source check)`() {
        val shell = src("features/shell/OwnTVShell.kt")
        val trailerAt = shell.indexOf("tv.own.owntv.ui.components.TrailerPlayerScreen(videoKey=request.videoKey,onExit=request.onExit)")
        assertTrue(trailerAt > shell.indexOf("MiniPlayer("))
        assertTrue(trailerAt < shell.indexOf("reminderBanner?.let{banner->"))
        assertTrue(shell.contains("tv.own.owntv.ui.components.LocalTrailerHostprovidestrailerHost"))
        assertTrue(shell.contains("trailerHold.onChange(trailerOpen,behind,engine,playing)"))
        assertTrue(shell.contains("valbehind=playerMode==PlayerMode.MINI||playerMode==PlayerMode.AUDIO"))
        assertTrue(shell.contains("TrailerPlayerHold.Action.PAUSE,tv.own.owntv.ui.components.TrailerPlayerHold.Action.RESUME->engine.togglePlayPause()"))
        for (screen in listOf("features/home/HomeScreen.kt", "features/movies/MoviesScreen.kt", "features/series/SeriesScreen.kt")) {
            val s = src(screen)
            assertTrue(screen, s.contains("Trailer(videoKey=key"))
            assertTrue(screen, !s.contains("TrailerPlayerScreen("))
        }
    }
}
