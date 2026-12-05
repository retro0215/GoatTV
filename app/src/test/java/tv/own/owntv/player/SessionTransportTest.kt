package tv.own.owntv.player

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.ui.components.TrailerPlayerHold
import tv.own.owntv.ui.components.TrailerPlayerHold.Action
import java.io.File

/**
 * BUG-016 (Phase 10L): a remote's Play/Pause key goes to the media session, not to the trailer on screen, so it started
 * the mini or audio player the trailer had paused. BEHAVIOURAL on the real session commands and the trailer's pause
 * rule; a source check for the shell's wiring (Compose UI is not run in unit tests). Real remotes: device checklist.
 */
class SessionTransportTest {

    private val playing = MutableStateFlow(false)
    private val positionMs = MutableStateFlow(60_000L)
    private var live = false
    private val engine = mockk<PlaybackEngine>(relaxed = true) {
        every { isPlaying } returns playing
        every { position } returns positionMs
        every { isLiveContent } answers { live }
        every { togglePlayPause() } answers { playing.value = !playing.value }
    }
    private var covered = false
    private val session = SessionTransport(covered = { covered }, withEngine = { it(engine) })

    /** What Android sends for a Play/Pause key: Pause while the session says playing, Play otherwise. */
    private fun playPauseKey() = if (playing.value) session.onPause() else session.onPlay()

    @Test fun `outside a trailer every command works as before`() {
        playPauseKey()
        assertTrue(playing.value)
        session.onPlay() // already playing: no toggle
        assertTrue(playing.value)
        playPauseKey()
        assertFalse(playing.value)
        playing.value = true
        session.onStop()
        assertFalse("Stop is a pause", playing.value)
        session.onStop()
        assertFalse("and never starts playback", playing.value)

        session.onSkipToNext(); session.onSkipToPrevious()
        session.onFastForward(); session.onRewind(); session.onSeekTo(90_000L)
        verify(exactly = 1) { engine.next() }
        verify(exactly = 1) { engine.previous() }
        verify(exactly = 2) { engine.seekBy(30_000L) } // fast forward, and the seek from 1:00 to 1:30
        verify(exactly = 1) { engine.seekBy(-30_000L) }
    }

    @Test fun `live content is still never seeked`() {
        live = true
        session.onFastForward(); session.onRewind(); session.onSeekTo(1L)
        verify(exactly = 0) { engine.seekBy(any()) }
    }

    @Test fun `under a trailer nothing starts, skips or seeks the hidden player, however often it is pressed`() {
        covered = true
        repeat(3) { playPauseKey() }
        session.onPlay(); session.onSkipToNext(); session.onSkipToPrevious()
        session.onFastForward(); session.onRewind(); session.onSeekTo(5L)
        assertFalse(playing.value)
        verify(exactly = 0) { engine.togglePlayPause() }
        verify(exactly = 0) { engine.next() }
        verify(exactly = 0) { engine.previous() }
        verify(exactly = 0) { engine.seekBy(any()) }
    }

    @Test fun `pause and stop still silence a hidden player that is somehow playing`() {
        covered = true
        playing.value = true
        session.onPause()
        assertFalse(playing.value)
        playing.value = true
        session.onStop()
        assertFalse(playing.value)
    }

    @Test fun `the key works again as soon as the trailer is closed`() {
        covered = true
        playPauseKey()
        assertFalse(playing.value)
        covered = false
        playPauseKey()
        assertTrue(playing.value)
    }

    @Test fun `a command still waiting when the trailer opens is refused when it runs`() {
        val queue = mutableListOf<() -> Unit>()
        val queued = SessionTransport(covered = { covered }, withEngine = { block -> queue += { block(engine) } })
        queued.onPlay()
        covered = true
        queue.forEach { it() }
        assertFalse(playing.value)
    }

    // ---- the key together with the trailer's own pause and resume ----

    private val hold = TrailerPlayerHold()

    private fun trailer(open: Boolean, behind: Boolean = true): Action {
        covered = open && behind
        return hold.onChange(open, behind, engine, playing.value).also { if (it != Action.NONE) engine.togglePlayPause() }
    }

    @Test fun `a playing player stays paused through the key presses and resumes when the trailer exits`() {
        playing.value = true
        assertEquals(Action.PAUSE, trailer(open = true))
        repeat(3) { playPauseKey(); assertFalse(playing.value) }
        assertEquals(Action.RESUME, trailer(open = false))
        assertTrue(playing.value)
    }

    @Test fun `a player the customer had paused stays paused through the key presses and after the trailer`() {
        assertEquals(Action.NONE, trailer(open = true))
        playPauseKey()
        assertEquals(Action.NONE, trailer(open = false))
        assertFalse(playing.value)
    }

    @Test fun `a player that starts late, under the trailer, is paused once and resumed after`() {
        assertEquals("still connecting", Action.NONE, trailer(open = true))
        playing.value = true // the stream connects; the shell passes on each isPlaying change
        assertEquals(Action.PAUSE, trailer(open = true))
        assertFalse(playing.value)
        assertEquals("its own pause is not acted on", Action.NONE, trailer(open = true))
        playPauseKey()
        assertFalse(playing.value)
        assertEquals(Action.RESUME, trailer(open = false))
        assertTrue(playing.value)
    }

    @Test fun `a full-screen player is not covered, so its keys keep working`() {
        trailer(open = true, behind = false)
        playPauseKey()
        assertTrue(playing.value)
    }

    // ---- wiring ----

    private fun src(path: String) = (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path"))
        .readText().filterNot(Char::isWhitespace)

    @Test fun `wiring - the session uses these commands and the shell sets and clears the cover (source check)`() {
        val session = src("player/PlaybackSession.kt")
        assertTrue(session.contains("setCallback(SessionTransport(covered={coveredByTrailer},withEngine=::withEngine))"))
        val shell = src("features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("valplayerCovered=trailerOpen&&behind"))
        assertTrue(shell.contains("playbackSession.coveredByTrailer=playerCoveredonDispose{playbackSession.coveredByTrailer=false}"))
        assertTrue(shell.contains("if(trailerOpen)engine.isPlaying.collect{apply(it)}elseapply(engine.isPlaying.value)"))
        assertTrue(
            "the cover is in place before the trailer's pause",
            shell.indexOf("DisposableEffect(playbackSession,playerCovered)") < shell.indexOf("trailerHold.onChange("),
        )
        assertFalse("automatic Home previews never use the trailer host", src("features/home/HomeAutoPreview.kt").contains("Trailer("))
    }
}
