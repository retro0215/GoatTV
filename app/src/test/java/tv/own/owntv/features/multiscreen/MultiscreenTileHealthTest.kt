package tv.own.owntv.features.multiscreen

import android.content.ComponentCallbacks2
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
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
import tv.own.owntv.player.SurroundMode

/**
 * Phase 10O Stage 6B-1 / 6B-2 (MULTISCREEN-4TILE-FREEZE-001): tile health inside [MultiscreenState], with fake players
 * whose state, clock, frames and decoder counters the test moves, and virtual time. Nothing is played or fetched.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
class MultiscreenTileHealthTest {

    private val scope = TestScope(StandardTestDispatcher())
    private val source = SourceEntity(id = 1, name = "Portal", type = SourceType.M3U, url = "", userAgent = null)
    private fun ch(id: Long) = ChannelEntity(id = id, sourceId = 1, name = "C$id", streamUrl = "http://provider.example.invalid/live/$id.ts")
    private val poll = TileHealthMonitor.POLL_MS

    private class Fake {
        val player = mockk<ExoPlayer>(relaxed = true)
        var params: TrackSelectionParameters = TrackSelectionParameters.DEFAULT
        var volume = 1f
        var state = Player.STATE_BUFFERING
        var pwr = true
        var pos = 0L
        var format: Format? = null
        var tracks: Tracks = Tracks.EMPTY
        val counters = DecoderCounters()
        var frameListener: VideoFrameMetadataListener? = null
        var stops = 0
        var mediaItems = 0
        var prepares = 0
        val listeners = mutableListOf<Player.Listener>()
        init {
            every { player.addListener(any()) } answers { listeners += firstArg<Player.Listener>() }
            every { player.removeListener(any()) } answers { listeners -= firstArg<Player.Listener>() }
            every { player.trackSelectionParameters } answers { params }
            every { player.trackSelectionParameters = any() } answers { params = firstArg() }
            every { player.volume } answers { volume }
            every { player.volume = any() } answers { volume = firstArg() }
            every { player.playbackState } answers { state }
            every { player.playWhenReady } answers { pwr }
            every { player.currentPosition } answers { pos }
            every { player.videoFormat } answers { format }
            every { player.videoDecoderCounters } answers { counters }
            every { player.currentTracks } answers { tracks }
            every { player.totalBufferedDuration } returns 3_000L
            every { player.setVideoFrameMetadataListener(any()) } answers { frameListener = firstArg() }
            every { player.stop() } answers { stops++; state = Player.STATE_IDLE }
            every { player.setMediaItem(any<MediaItem>()) } answers { mediaItems++ }
            every { player.prepare() } answers { prepares++; state = Player.STATE_BUFFERING }
        }
        fun audioOff() = C.TRACK_TYPE_AUDIO in params.disabledTrackTypes
        /** The tile reaches READY with a 1080p picture (optionally with smaller HLS variants on offer). */
        fun ready(variants: List<Int> = emptyList()) {
            state = Player.STATE_READY
            format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(1920).setHeight(1080).build()
            if (variants.isNotEmpty()) {
                val formats = variants.mapIndexed { i, h ->
                    Format.Builder().setId("v$i").setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(h * 16 / 9).setHeight(h).build()
                }
                tracks = Tracks(listOf(Tracks.Group(TrackGroup(*formats.toTypedArray()), true, IntArray(formats.size) { C.FORMAT_HANDLED }, BooleanArray(formats.size) { it == 0 })))
            }
            listeners.toList().forEach { it.onPlaybackStateChanged(Player.STATE_READY) }
        }
        fun buffering() {
            state = Player.STATE_BUFFERING
            listeners.toList().forEach { it.onPlaybackStateChanged(Player.STATE_BUFFERING) }
        }
        /** One poll's worth of real playback: the clock moves and frames are drawn. */
        fun advance(frames: Int = 30) {
            pos += TileHealthMonitor.POLL_MS
            repeat(frames) { frameListener?.onVideoFrameAboutToBeRendered(0, 0, format ?: Format.Builder().build(), null) }
            counters.queuedInputBufferCount += frames
            counters.renderedOutputBufferCount += frames
        }
        /** One poll of a frozen picture: the clock moves (muted tile), nothing is drawn or dropped. */
        fun frozen() { pos += TileHealthMonitor.POLL_MS }
        /** One poll of an overloaded tile: every frame the decoder produces is dropped. */
        fun dropping() { pos += TileHealthMonitor.POLL_MS; counters.droppedBufferCount += 50; counters.queuedInputBufferCount += 50 }
    }

    private val fakes = mutableMapOf<Long, Fake>()
    private val loads = mutableListOf<Pair<Long, String>>()
    private var shown: (Long) -> Boolean = { true }
    private var gate: CompletableDeferred<Unit>? = null

    private fun state(withGate: Boolean = false) = MultiscreenState(
        newPlayer = { channel, _, _, _, _ -> Fake().also { fakes[channel.id] = it }.player },
        scope = scope,
        mediaItemFor = { url, _ -> loads += (url.substringAfterLast('/').substringBefore('.').toLong() to url); mockk(relaxed = true) },
        isShown = { shown(it) },
        now = { scope.testScheduler.currentTime },
        startGate = if (withGate) ({ gate?.await() }) else null,
    )

    private val ms = state()
    private fun add(id: Long, st: MultiscreenState = ms) = st.getOrCreatePlayer(ch(id), source, SurroundMode.AUTO, true)
    private fun f(id: Long) = fakes.getValue(id)

    /** One poll: [each] moves every tile first. */
    private fun tick(each: (Long, Fake) -> Unit = { _, x -> x.advance() }) {
        fakes.forEach { (id, x) -> each(id, x) }
        scope.advanceTimeBy(poll)
        scope.runCurrent()
    }

    private fun fourPlaying(variants: List<Int> = emptyList()) {
        listOf(1L, 2L, 3L, 4L).forEach { add(it) }
        ms.applyAudioFocus(1)
        fakes.values.forEach { it.ready(variants) }
        repeat(3) { tick() }
    }

    private fun interactionsOf(x: Fake) = Triple(x.stops, x.mediaItems, x.prepares)

    // ---- detection and bounded recovery ----

    @Test fun `healthy tiles are never touched, however long they play`() {
        fourPlaying()
        val before = fakes.mapValues { interactionsOf(it.value) }
        repeat(400) { tick() } // over 16 minutes
        assertEquals(before, fakes.mapValues { interactionsOf(it.value) })
        assertTrue(listOf(1L, 2L, 3L, 4L).all { ms.failureOf(it) == null && ms.statusOf(it) == null })
    }

    @Test fun `a silently frozen tile is restarted on a new decoder, and only that tile`() {
        fourPlaying()
        val before = fakes.mapValues { interactionsOf(it.value) }
        repeat(3) { tick { id, x -> if (id == 3L) x.frozen() else x.advance() } }
        scope.runCurrent()
        val after = fakes.mapValues { interactionsOf(it.value) }
        assertEquals("stopped (decoder released) and reloaded at once", Triple(before.getValue(3).first + 1, before.getValue(3).second + 1, before.getValue(3).third + 1), after.getValue(3))
        listOf(1L, 2L, 4L).forEach { assertEquals("healthy tile $it untouched", before.getValue(it), after.getValue(it)) }
        assertEquals("one tile, one player: nothing rebuilt", 4, fakes.size)
    }

    @Test fun `a picture that keeps freezing - restart, then 3 reloads at 2, 4, 8 s, then a clear capacity failure`() {
        fourPlaying()
        val x = f(3)
        val reloadTimes = mutableListOf<Long>()
        var lastItems = x.mediaItems
        repeat(200) {
            tick { id, y ->
                if (id != 3L) y.advance()
                else if (y.state == Player.STATE_BUFFERING) y.ready() // every reload comes back... frozen
                else y.frozen()
            }
            if (x.mediaItems != lastItems) { reloadTimes += scope.testScheduler.currentTime; lastItems = x.mediaItems }
        }
        assertEquals("restart + 3 reloads, not one per freeze", 4, reloadTimes.size)
        assertEquals(MultiscreenTileRecovery.Failure.CAPACITY, ms.failureOf(3))
        assertNull(ms.statusOf(3))
        listOf(1L, 2L, 4L).forEach { assertNull(ms.failureOf(it)) }
        // OK retries: the ladder starts again.
        val items = x.mediaItems
        ms.retry(3); scope.runCurrent()
        assertEquals(items + 1, x.mediaItems)
        assertNull(ms.failureOf(3))
    }

    @Test fun `a stalled buffer after playing is reloaded with back-off, then fails as a network failure`() {
        fourPlaying()
        val x = f(2)
        x.buffering()
        var t = 0
        while (ms.failureOf(2) == null && t++ < 200) tick { id, y -> if (id != 2L) y.advance() else if (y.state != Player.STATE_BUFFERING) y.ready() }
        // Each reload stays buffering: the start timeout, then the budget, then a network failure (not capacity).
        assertEquals(MultiscreenTileRecovery.Failure.NETWORK, ms.failureOf(2))
    }

    @Test fun `a minute of drawing frames refills the budget, a minute READY without frames does not`() {
        val r = MultiscreenTileRecovery("http://x.invalid/1.ts", customUserAgent = false, now = { 0L })
        r.onHealth(TileHealthMonitor.Verdict.PICTURE_FROZEN) // restart
        repeat(3) { assertTrue(r.onHealth(TileHealthMonitor.Verdict.PICTURE_FROZEN) is MultiscreenTileRecovery.Step.Reload) }
        // A minute of READY that drew nothing:
        var at = 0L
        repeat(30) { at += poll; r.noteHealth(at, drawing = false) }
        assertEquals(MultiscreenTileRecovery.Step.Fail(MultiscreenTileRecovery.Failure.CAPACITY), r.onHealth(TileHealthMonitor.Verdict.PICTURE_FROZEN))
        // A minute of real frames:
        r.manualRetry()
        r.onHealth(TileHealthMonitor.Verdict.PICTURE_FROZEN)
        repeat(3) { r.onHealth(TileHealthMonitor.Verdict.PICTURE_FROZEN) }
        repeat(26) { at += poll; r.noteHealth(at, drawing = true) }
        val step = r.onHealth(TileHealthMonitor.Verdict.PICTURE_FROZEN)
        assertTrue("forgiven: a restart again", step is MultiscreenTileRecovery.Step.Reload && step.restart && step.delayMs == 0L)
    }

    @Test fun `several frozen tiles never restart together - one at a time, with a cool-down`() {
        fourPlaying()
        ms.applyAudioFocus(3) // the audible tile is not the first one added, so order of addition cannot pass for priority
        val restartsAt = mutableMapOf<Long, MutableList<Long>>()
        val items = fakes.mapValues { it.value.mediaItems }.toMutableMap()
        repeat(30) {
            tick { _, y -> if (y.state == Player.STATE_BUFFERING) y.ready() else y.frozen() } // every tile frozen
            fakes.forEach { (id, y) ->
                if (y.mediaItems != items[id]) { restartsAt.getOrPut(id) { mutableListOf() } += scope.testScheduler.currentTime; items[id] = y.mediaItems }
            }
        }
        val all = restartsAt.values.flatten().sorted()
        assertTrue("several tiles recovered over time", restartsAt.size >= 2)
        all.zipWithNext().forEach { (a, b) -> assertTrue("never two recoveries within the cool-down ($a, $b)", b - a >= MultiscreenState.HEALTH_COOLDOWN_MS) }
        assertEquals("the audible tile is recovered first", 3L,restartsAt.entries.minByOrNull { it.value.first() }?.key)
        // A tile that keeps failing keeps its turn only for the window (plus its last waiting reload and the cool-down):
        // it can never keep the others waiting longer.
        val firsts = restartsAt.values.map { it.first() }.sorted()
        val bound = MultiscreenState.RECOVERY_WINDOW_MS + 8_000L + MultiscreenState.HEALTH_COOLDOWN_MS + poll
        assertTrue("turn handed on in time: $firsts", firsts.zipWithNext().all { (a, b) -> b - a <= bound })
    }

    @Test fun `removed, replaced, parked, backgrounded, no longer allowed or failed tiles are never recovered`() {
        fourPlaying()
        val removed = f(1); ms.release(1)
        ms.setActive(setOf(2L, 3L)) // 4 parked behind fullscreen
        shown = { it != 3L }        // 3 no longer allowed
        val before = fakes.mapValues { interactionsOf(it.value) }
        repeat(20) { tick { _, y -> y.frozen() } }
        assertEquals("released", before.getValue(1), interactionsOf(removed))
        assertEquals("not allowed", before.getValue(3), interactionsOf(f(3)))
        assertEquals("parked", before.getValue(4), interactionsOf(f(4)))
        assertTrue("2 is the only one recovered", interactionsOf(f(2)) != before.getValue(2))
        listOf(3L, 4L).forEach {
            assertNull("no Reconnecting chip on $it", ms.statusOf(it))
            assertNull("no recovery budget spent on $it", ms.failureOf(it))
        }

        // Backgrounded: every tile parked; nothing happens however long.
        ms.setActive(emptySet())
        val bg = fakes.mapValues { interactionsOf(it.value) }
        repeat(40) { tick { _, y -> y.frozen() } }
        assertEquals(bg, fakes.mapValues { interactionsOf(it.value) })
    }

    @Test fun `a pending health reload never touches a tile that left meanwhile`() {
        fourPlaying()
        // A stalled buffer: the first step is a reload in 2 s, still waiting right after the poll that decided it.
        f(2).buffering()
        var t = 0
        while (ms.statusOf(2) != MultiscreenState.TileStatus.RECONNECTING && t++ < 10) tick { id, y -> if (id != 2L) y.advance() }
        assertEquals(MultiscreenState.TileStatus.RECONNECTING, ms.statusOf(2))
        val old = f(2)
        val items = old.mediaItems
        ms.release(2) // removed (or replaced) while the reload waits
        repeat(10) { tick() }
        assertEquals(items, old.mediaItems)
        assertNull(ms.statusOf(2))
    }

    @Test fun `a restart keeps the tile's audibility, mute and track choices`() {
        fourPlaying()
        ms.toggleMute(4)
        val audibleParams = f(1).params
        val mutedParams = f(4).params
        repeat(3) { tick { id, y -> if (id == 1L || id == 4L) y.frozen() else y.advance() } }
        repeat(4) { tick { id, y -> if ((id == 1L || id == 4L) && y.state == Player.STATE_BUFFERING) y.ready() else y.advance() } }
        assertTrue(f(1).stops > 0)
        assertFalse("the audible tile still speaks", f(1).audioOff())
        assertEquals(1f, f(1).volume)
        assertEquals(audibleParams, f(1).params)
        assertTrue("the muted tile stays muted", f(4).audioOff())
        assertEquals(mutedParams.disabledTrackTypes, f(4).params.disabledTrackTypes)
        listOf(2L, 3L).forEach { assertTrue(f(it).audioOff()) }
    }

    // ---- indicators ----

    @Test fun `status - buffering while loading, reconnecting while a recovery waits, nothing once playing`() {
        add(7)
        assertNull(ms.statusOf(7))
        f(7).buffering()
        assertEquals(MultiscreenState.TileStatus.BUFFERING, ms.statusOf(7))
        f(7).ready()
        assertNull(ms.statusOf(7))
        f(7).listeners.toList().forEach { it.onPlayerError(androidx.media3.common.PlaybackException("x", null, androidx.media3.common.PlaybackException.ERROR_CODE_TIMEOUT)) }
        assertEquals(MultiscreenState.TileStatus.RECONNECTING, ms.statusOf(7))
        f(7).buffering()
        assertEquals("a recovery stays 'reconnecting' until it plays", MultiscreenState.TileStatus.RECONNECTING, ms.statusOf(7))
        scope.advanceTimeBy(3_000); scope.runCurrent()
        f(7).ready()
        assertNull(ms.statusOf(7))
    }

    // ---- 6B-2: start, layout ----

    @Test fun `a new tile's decoder starts only after the layout gate, one tile at a time`() {
        gate = CompletableDeferred()
        val gated = state(withGate = true)
        add(1, gated); add(2, gated)
        scope.runCurrent()
        assertEquals("nothing started before the grid was laid out", 0, loads.size)
        gate!!.complete(Unit)
        scope.runCurrent()
        assertEquals(listOf(1L), loads.map { it.first })
        scope.advanceTimeBy(MultiscreenState.START_STAGGER_MS); scope.runCurrent()
        assertEquals(listOf(1L, 2L), loads.map { it.first })
    }

    @Test fun `a tile parked before it started starts when it comes back, and a removed one never starts`() {
        gate = CompletableDeferred()
        val gated = state(withGate = true)
        add(1, gated); add(2, gated)
        gated.setActive(setOf(2L)) // 1 parked behind fullscreen before it started
        gated.release(2)
        gate!!.complete(Unit)
        scope.advanceTimeBy(5_000); scope.runCurrent()
        assertTrue(loads.isEmpty())
        gated.setActive(setOf(1L))
        assertEquals(listOf(1L), loads.map { it.first })
    }

    @Test fun `a layout change gives every tile a grace period - a resize is never taken for a freeze`() {
        fourPlaying()
        ms.onLayout(null, mapOf(1L to 540, 2L to 540, 3L to 540, 4L to 540))
        val before = fakes.mapValues { interactionsOf(it.value) }
        // Every tile stalls for 7.5 s right after the resize (the onn's 3 -> 4 burst), then plays again.
        repeat(3) { tick { _, y -> y.frozen() } }
        repeat(5) { tick() }
        assertEquals(before, fakes.mapValues { interactionsOf(it.value) })
    }

    // ---- 6B-2: quality ----

    @Test fun `nothing is capped on a healthy grid, whatever the stream offers`() {
        fourPlaying(variants = listOf(1080, 720, 540))
        ms.onLayout(null, mapOf(1L to 540, 2L to 540, 3L to 540, 4L to 540))
        repeat(100) { tick() }
        assertTrue(listOf(1L, 2L, 3L, 4L).all { ms.capOf(it) == null })
        assertTrue(fakes.values.all { it.params.maxVideoHeight == Int.MAX_VALUE })
    }

    @Test fun `an overloaded tile with smaller versions is lowered, not restarted - fullscreen lifts it, the grid brings it back`() {
        fourPlaying(variants = listOf(1080, 720, 540))
        ms.onLayout(null, mapOf(1L to 540, 2L to 540, 3L to 540, 4L to 540))
        repeat(4) { tick() } // past the grace
        val stops = f(3).stops
        repeat(10) { tick { id, y -> if (id == 3L) y.dropping() else y.advance() } }
        assertEquals(540, ms.capOf(3))
        assertEquals(540, f(3).params.maxVideoHeight)
        assertEquals("lowered, not restarted", stops, f(3).stops)
        listOf(1L, 2L, 4L).forEach { assertNull(ms.capOf(it)) }

        ms.onLayout(3L, mapOf(1L to 540, 2L to 540, 3L to 540, 4L to 540))
        assertNull("fullscreen: unrestricted", ms.capOf(3))
        assertEquals(Int.MAX_VALUE, f(3).params.maxVideoHeight)
        ms.onLayout(null, mapOf(1L to 540, 2L to 540, 3L to 540, 4L to 540))
        assertEquals(540, ms.capOf(3))
    }

    @Test fun `a single-version stream is never capped - an overload goes to recovery instead`() {
        fourPlaying()
        ms.onLayout(null, mapOf(1L to 540, 2L to 540, 3L to 540, 4L to 540))
        repeat(4) { tick() }
        val stops = f(3).stops
        repeat(12) { tick { id, y -> if (id == 3L) y.dropping() else y.advance() } }
        assertNull(ms.capOf(3))
        assertTrue(f(3).stops > stops)
    }

    @Test fun `a capped tile gets its quality back after ten healthy minutes`() {
        fourPlaying(variants = listOf(1080, 720, 540))
        ms.onLayout(null, mapOf(1L to 540, 2L to 540, 3L to 540, 4L to 540))
        repeat(4) { tick() }
        repeat(10) { tick { id, y -> if (id == 3L) y.dropping() else y.advance() } }
        assertEquals(540, ms.capOf(3))
        repeat((TileQuality.QUALITY_RELIEF_MS / poll).toInt() + 2) { tick() }
        assertNull(ms.capOf(3))
    }

    @Test fun `critical memory lowers background tiles only, pauses nothing, and is lifted after two quiet minutes`() {
        fourPlaying(variants = listOf(1080, 720, 540))
        ms.onLayout(null, mapOf(1L to 540, 2L to 540, 3L to 540, 4L to 540))
        val before = fakes.mapValues { interactionsOf(it.value) }
        @Suppress("DEPRECATION")
        ms.onMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertTrue("a moderate warning changes nothing", listOf(1L, 2L, 3L, 4L).all { ms.capOf(it) == null })
        // Home / background levels are higher numbers than critical but are not memory trouble in the grid.
        listOf(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND).forEach { ms.onMemoryPressure(it) }
        assertTrue("hiding the app changes nothing", listOf(1L, 2L, 3L, 4L).all { ms.capOf(it) == null })
        @Suppress("DEPRECATION")
        ms.onMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertNull("the audible tile keeps its quality", ms.capOf(1))
        listOf(2L, 3L, 4L).forEach { assertEquals(540, ms.capOf(it)) }
        assertEquals("nothing stopped, paused or reloaded", before, fakes.mapValues { interactionsOf(it.value) })
        assertTrue(fakes.values.all { it.pwr })
        repeat((TileQuality.MEMORY_RELIEF_MS / poll).toInt() + 1) { tick() }
        assertTrue("reversible", listOf(1L, 2L, 3L, 4L).all { ms.capOf(it) == null })
    }

    // ---- resources ----

    @Test fun `releasing every tile stops the health checks and frees each player and its frame hook`() {
        fourPlaying()
        ms.releaseAll()
        repeat(10) { tick { _, y -> y.frozen() } }
        fakes.values.forEach { verify(exactly = 1) { it.player.release() } }
        fakes.values.forEach { verify { it.player.clearVideoFrameMetadataListener(any()) } }
        fakes.values.forEach { verify(exactly = 0) { it.player.stop() } }
        assertTrue(ms.players.isEmpty())
    }
}
