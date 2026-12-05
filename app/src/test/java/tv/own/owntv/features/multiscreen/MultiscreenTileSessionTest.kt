package tv.own.owntv.features.multiscreen

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.player.PlaybackFailure
import tv.own.owntv.player.SurroundMode
import java.io.File

/**
 * Multiscreen tile sessions with fake players and a controllable clock: BUG-020 (recovery and OK = Retry), BUG-021
 * (identity / format fallbacks on the tile's own player), BUG-028 (a tile is built from its playlist), stale
 * callbacks, parking, and AUDIO-013 (one audible tile, mute switches the audio track off, no tile takes Android audio
 * focus itself). Nothing is played or fetched.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
class MultiscreenTileSessionTest {

    private val scope = TestScope(StandardTestDispatcher())
    private val source = SourceEntity(id = 1, name = "Portal", type = SourceType.M3U, url = "", userAgent = null)
    private val uaSource = source.copy(id = 2, userAgent = "PlaylistAgent/1.0")
    private fun ch(id: Long, src: Long = 1) = ChannelEntity(id = id, sourceId = src, name = "C$id", streamUrl = "http://provider.example.invalid/live/$id.ts")

    private class Fake {
        val player = mockk<ExoPlayer>(relaxed = true)
        val listeners = mutableListOf<Player.Listener>()
        var params: TrackSelectionParameters = TrackSelectionParameters.DEFAULT
        var volume = 1f
        var paramWrites = 0
        lateinit var ua: () -> String
        init {
            every { player.addListener(any()) } answers { listeners += firstArg<Player.Listener>() }
            every { player.removeListener(any()) } answers { listeners -= firstArg<Player.Listener>() }
            every { player.trackSelectionParameters } answers { params }
            every { player.trackSelectionParameters = any() } answers { params = firstArg(); paramWrites++ }
            every { player.volume } answers { volume }
            every { player.volume = any() } answers { volume = firstArg() }
        }
        fun audioOff() = C.TRACK_TYPE_AUDIO in params.disabledTrackTypes
        fun error(code: Int, http: Int? = null) {
            val cause = http?.let {
                HttpDataSource.InvalidResponseCodeException(it, null, null, emptyMap(), mockk<DataSpec>(relaxed = true), ByteArray(0))
            }
            listeners.toList().forEach { l -> l.onPlayerError(PlaybackException("synthetic", cause, code)) }
        }
        fun ready() = listeners.toList().forEach { it.onPlaybackStateChanged(Player.STATE_READY) }
    }

    private val fakes = mutableMapOf<Long, Fake>()
    private val loads = mutableListOf<Pair<String, Boolean>>()
    private var shown: (Long) -> Boolean = { true }

    private val state = MultiscreenState(
        newPlayer = { channel, _, _, _, ua -> Fake().also { it.ua = ua; fakes[channel.id] = it }.player },
        scope = scope,
        mediaItemFor = { url, hls -> loads += url to hls; mockk<MediaItem>(relaxed = true) },
        isShown = { shown(it) },
        now = { scope.testScheduler.currentTime },
    )

    private fun add(c: ChannelEntity, src: SourceEntity = source) = state.getOrCreatePlayer(c, src, SurroundMode.AUTO, true)

    // ---- BUG-028 ----

    @Test fun `a tile is built once, from its playlist - its User-Agent and address for its whole life`() {
        add(ch(1, 2), uaSource)
        add(ch(1, 2), uaSource)
        assertEquals(1, fakes.size)
        assertEquals("PlaylistAgent/1.0", fakes.getValue(1).ua())
        assertEquals(listOf("http://provider.example.invalid/live/1.ts" to false), loads)
        add(ch(3))
        assertEquals(HttpClient.DEFAULT_USER_AGENT, fakes.getValue(3).ua())
        val screen = (File("src/main/java/tv/own/owntv/features/multiscreen/MultiscreenScreen.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/multiscreen/MultiscreenScreen.kt")).readText()
        assertTrue("no player until the playlist is known", screen.contains("player = source?.let { msState.getOrCreatePlayer(channel, it, surroundMode, hwDecoding) }"))
    }

    // ---- BUG-020 / BUG-021 ----

    @Test fun `a dropped tile reloads by itself with back-off, then shows its failure, and OK retries at once`() {
        add(ch(1)); val f = fakes.getValue(1)
        repeat(3) { i ->
            f.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            scope.advanceTimeBy((2_000L shl i) - 1); scope.runCurrent()
            assertEquals("not before the back-off", 1 + i, loads.size)
            scope.advanceTimeBy(1); scope.runCurrent()
            assertEquals(2 + i, loads.size)
        }
        assertNull(state.failureOf(1))
        f.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        assertEquals(MultiscreenTileRecovery.Failure.NETWORK, state.failureOf(1))
        assertEquals("the HUD sees it (it was a constant null)", PlaybackFailure.LostConnection, state.engineFor(1)!!.error.value)
        state.retry(1); scope.runCurrent()
        assertEquals(5, loads.size)
        assertNull(state.failureOf(1))
        f.ready()
        assertNull(state.engineFor(1)!!.error.value)
    }

    @Test fun `Phase 10F - a tile that connects and drops at once is reloaded 3 times, then waits for OK`() {
        add(ch(1)); val f = fakes.getValue(1)
        repeat(20) {
            val before = loads.size
            f.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            scope.advanceTimeBy(10_000); scope.runCurrent()
            if (loads.size > before) f.ready() // every reload plays for a moment, then drops again
            scope.advanceTimeBy(1_000)
        }
        assertEquals("first load + 3 reloads, not one per drop", 4, loads.size)
        assertEquals(MultiscreenTileRecovery.Failure.NETWORK, state.failureOf(1))
        state.retry(1); scope.runCurrent()
        assertEquals("OK still retries", 5, loads.size)
    }

    @Test fun `a refused default identity retries on the same player as the fallback User-Agent`() {
        add(ch(1)); val f = fakes.getValue(1)
        f.error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403); scope.runCurrent()
        assertEquals(HttpClient.FALLBACK_USER_AGENT, f.ua())
        assertEquals(2, loads.size)
        assertEquals("no new player or surface", 1, fakes.size)
    }

    @Test fun `a format failure tries the other form of the channel`() {
        add(ch(1)); val f = fakes.getValue(1)
        f.error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404); scope.runCurrent()
        assertEquals("http://provider.example.invalid/live/1.m3u8" to true, loads.last())
    }

    @Test fun `stale callbacks - a removed, replaced, parked or no longer allowed tile is never reloaded`() {
        add(ch(1)); val old = fakes.getValue(1)
        old.error(PlaybackException.ERROR_CODE_TIMEOUT)
        state.release(1)
        add(ch(1)); val fresh = fakes.getValue(1)
        scope.advanceTimeBy(10_000); scope.runCurrent()
        assertEquals("only the new tile's own first load", 2, loads.size)
        old.error(PlaybackException.ERROR_CODE_TIMEOUT); scope.advanceTimeBy(10_000); scope.runCurrent()
        assertEquals("a released player's listener is gone", 2, loads.size)
        verify(exactly = 0) { fresh.player.stop() }

        fresh.error(PlaybackException.ERROR_CODE_TIMEOUT)
        state.setActive(emptySet()) // parked behind fullscreen or the app left
        scope.advanceTimeBy(10_000); scope.runCurrent()
        assertEquals(2, loads.size)

        state.setActive(setOf(1L))
        fresh.error(PlaybackException.ERROR_CODE_TIMEOUT)
        shown = { false } // the profile's rules changed while the reload waited
        scope.advanceTimeBy(10_000); scope.runCurrent()
        assertEquals(2, loads.size)
    }

    @Test fun `OK on a failed tile retries, otherwise opens fullscreen - wiring`() {
        val screen = (File("src/main/java/tv/own/owntv/features/multiscreen/MultiscreenScreen.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/multiscreen/MultiscreenScreen.kt")).readText()
        val click = screen.substringAfter("onTileClick = {").substringBefore("onTileLongClick")
        assertTrue(click.contains("if (msState.failureOf(id) != null) {\n                                msState.retry(id)"))
        assertTrue(click.indexOf("msState.retry(id)") < click.indexOf("enterFullscreen(id)"))
    }

    // ---- AUDIO-013 ----

    @Test fun `one audible tile - the others' audio track is off - mute switches the track off too, focus moves touch only two tiles`() {
        listOf(1L, 2L, 3L, 4L).forEach { add(ch(it)) }
        state.applyAudioFocus(2)
        assertEquals(listOf(true, false, true, true), listOf(1L, 2L, 3L, 4L).map { fakes.getValue(it).audioOff() })
        assertEquals(0f, fakes.getValue(1).volume)
        assertEquals(1f, fakes.getValue(2).volume)

        val writesBefore = fakes.mapValues { it.value.paramWrites }
        state.applyAudioFocus(3)
        val touched = fakes.filter { it.value.paramWrites != writesBefore[it.key] }.keys
        assertEquals("only the old and the new audible tile are reselected", setOf(2L, 3L), touched)

        state.toggleMute(3)
        assertTrue("a passthrough tile is silenced by its track, not volume alone", fakes.getValue(3).audioOff())
        assertTrue(listOf(1L, 2L, 4L).all { fakes.getValue(it).audioOff() })
        state.toggleMute(3)
        assertFalse(fakes.getValue(3).audioOff())

        fakes.values.forEach { f -> verify(exactly = 0) { f.player.setAudioAttributes(any(), any()) } }
    }

    @Test fun `AUDIO-013 wiring - tiles never handle audio focus, the audible tile is the app's playback session`() {
        val screen = (File("src/main/java/tv/own/owntv/features/multiscreen/MultiscreenScreen.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/multiscreen/MultiscreenScreen.kt")).readText()
        assertTrue(screen.contains(".setAudioAttributes(audioAttributes, false)"))
        assertFalse(Regex("""setAudioAttributes\([^)]*,\s*(true|focused)\)""").containsMatchIn(screen))
        assertTrue(screen.contains("playbackSession.attachOverlay(audibleEngine)"))
        assertTrue(screen.contains("onDispose { playbackSession.attachOverlay(null) }"))
    }

    @Test fun `releasing frees every tile and cancels pending reloads`() {
        add(ch(1)); add(ch(2))
        fakes.getValue(1).error(PlaybackException.ERROR_CODE_TIMEOUT)
        state.releaseAll()
        scope.advanceTimeBy(10_000); scope.runCurrent()
        assertEquals(2, loads.size)
        fakes.values.forEach { verify(exactly = 1) { it.player.release() } }
        assertTrue(state.players.isEmpty())
    }
}
