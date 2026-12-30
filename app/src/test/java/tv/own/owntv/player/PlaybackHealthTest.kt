package tv.own.owntv.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackHealthTest {
    private var t = 1_000L
    private val h = PlaybackHealth(now = { t })

    private fun on(item: String = "a", holder: String = "live", media: Boolean = true, playing: Boolean = true, buffering: Boolean = false, failed: Boolean = false, reason: PlayerFailureReason? = null) =
        h.state(holder, item, live = true, hasMedia = media, playing = playing, buffering = buffering, failed = failed, reason = reason)

    @Test fun nothingPlayedIsNull() = assertNull(h.snapshot())

    @Test
    fun theFirstLoadingIsNotARebuffer_laterOnesAre() {
        on(playing = false, buffering = true)
        t += 2_000; on()
        assertEquals(0, h.snapshot()!!.totalRebuffers)
        repeat(3) { t += 10_000; on(playing = false, buffering = true); t += 1_000; on() }
        val f = h.snapshot()!!
        assertEquals(3, f.totalRebuffers)
        assertEquals("only the time really playing", 30_000L, f.playedMs)
    }

    @Test
    fun aRepeatedBufferingStateCountsOnce() {
        on(); t += 9_000
        repeat(5) { on(playing = false, buffering = true) }
        assertEquals(1, h.snapshot()!!.totalRebuffers)
    }

    @Test
    fun loadingAfterASeekIsNotARebuffer() {
        on(holder = "player"); t += 60_000
        h.seeking("player"); on(holder = "player", playing = false, buffering = true)
        t += 1_000; on(holder = "player")
        assertEquals(0, h.snapshot()!!.totalRebuffers)
        t += PlaybackHealth.SEEK_GRACE_MS; on(holder = "player", playing = false, buffering = true)
        assertEquals(1, h.snapshot()!!.totalRebuffers)
    }

    @Test
    fun oldEventsLeaveTheRecentCount_notTheTotal() {
        on(); h.reconnect("live"); t += 5_000; on(playing = false, buffering = true); on()
        t += PlaybackHealth.RECENT_MS + 1
        val f = h.snapshot()!!
        assertEquals(0, f.recentReconnects); assertEquals(1, f.totalReconnects)
        assertEquals(0, f.recentRebuffers); assertEquals(1, f.totalRebuffers)
    }

    @Test
    fun anotherChannelStartsOver_andAnotherEnginesReconnectIsNotCounted() {
        on("a"); h.reconnect("live"); h.reconnect("player")
        assertEquals(1, h.snapshot()!!.totalReconnects)
        on("b")
        assertEquals(0, h.snapshot()!!.totalReconnects)
        assertEquals(0L, h.snapshot()!!.playedMs)
    }

    @Test
    fun aLoadedButIdleEngineNeverReplacesWhatIsWatched() {
        on("channel", holder = "live"); t += 5_000
        on("film", holder = "player", playing = false)
        assertTrue(h.snapshot()!!.playing)
        assertEquals(5_000L, h.snapshot()!!.playedMs)
        on("film", holder = "player")
        assertEquals("a new viewing", 0L, h.snapshot()!!.playedMs)
        on("channel", holder = "live", media = false)
        assertNull("the engine that stopped was not the one being watched", h.snapshot()!!.endedAgoMs)
    }

    @Test
    fun afterClosingThePlayerTheLastViewingIsKept_untilAProfileChange() {
        on(); t += 20_000; on(media = false); t += 7_000
        val f = h.snapshot()!!
        assertEquals(7_000L, f.endedAgoMs); assertEquals(20_000L, f.playedMs); assertFalse(f.playing)
        h.forget(); assertNull(h.snapshot())
    }

    @Test
    fun aFailureEndsWithHealthyPlayback() {
        on(playing = false, failed = true, reason = PlayerFailureReason.HTTP_403)
        assertEquals(PlayerFailureReason.HTTP_403, h.snapshot()!!.failure)
        on()
        assertFalse(h.snapshot()!!.failed); assertNull(h.snapshot()!!.failure)
    }

    @Test
    fun droppedFramesAddUpAcrossDecoders_andTheAddressIsNeverKept() = runBlocking {
        val dispatcher = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        fun <T> flow(v: T) = kotlinx.coroutines.flow.MutableStateFlow(v)
        var drops = 40L
        val rows = { listOf(
            StreamInfoRow(StreamInfoLabel.SOURCE, StreamInfoValue.Source("http://host/user/pass")),
            StreamInfoRow(StreamInfoLabel.VIDEO, StreamInfoValue.Video("HEVC", 3840, 2160, 60.0)),
            StreamInfoRow(StreamInfoLabel.BUFFER, StreamInfoValue.Buffer(4_000, drops)),
        ) }
        val job = h.attach(dispatcher, "live", flow(true), flow(false), flow(null), flow(null), flow(true), flow("x"), { true }) { PlaybackReadout.of(rows(), 2) }
        assertEquals(40L, h.read()!!.droppedFrames)
        drops = 90; assertEquals(90L, h.read()!!.droppedFrames)
        drops = 10; assertEquals("a new decoder counts from zero", 100L, h.read()!!.droppedFrames)
        drops = 15; val f = h.read()!!
        assertEquals(105L, f.droppedFrames)
        assertFalse(f.toString().contains("host"))
        assertEquals(2, f.readout!!.audioTracks)
        job.cancel()
    }

    @Test
    fun theSameItemOpenedAgainIsANewViewingOfTheSameItem() {
        on("a"); val first = h.snapshot()!!
        on("a", media = false); on("a"); val again = h.snapshot()!!
        assertEquals(first.item, again.item); assertTrue(again.viewing != first.viewing)
        on("a", holder = "player"); assertEquals("another engine takes the same item over", first.item, h.snapshot()!!.item)
        on("b", holder = "player"); assertTrue(h.snapshot()!!.item != first.item)
    }

    @Test
    fun mpvStillOpeningAnAddressIsNotPlaying() = runBlocking {
        fun <T> flow(v: T) = kotlinx.coroutines.flow.MutableStateFlow(v)
        val error = flow<PlaybackFailure?>(PlaybackFailure.Channel); val playing = flow(false); val started = flow(false)
        val job = h.attach(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), "player", playing, flow(false), error, flow(null), flow(true), flow("x"), { true }, started) { PlaybackReadout() }
        assertTrue(h.snapshot()!!.failed)
        error.value = null; playing.value = true; t += 8_000 // the retry: "not paused", nothing received
        assertFalse(h.snapshot()!!.playing); assertEquals(0L, h.snapshot()!!.playedMs)
        assertTrue("the failure still stands", h.snapshot()!!.failed)
        started.value = true; t += 3_000
        assertTrue(h.snapshot()!!.playing); assertFalse(h.snapshot()!!.failed); assertEquals(3_000L, h.snapshot()!!.playedMs)
        job.cancel()
    }

    @Test
    fun aFilmSeenAgainAfterSomethingElseIsTheSameFilm_unknownItemsNeverAre() {
        on("a"); val a = h.snapshot()!!.item
        on("news"); on("a"); assertEquals(a, h.snapshot()!!.item)
        fun unknown() { h.state("live", null, true, true, true, false, false, null) }
        unknown(); val first = h.snapshot()!!.item
        on(media = false); unknown(); assertTrue(h.snapshot()!!.item != first)
    }

    @Test
    fun itemsWithoutAKeyAreToldApartByWhatDescribesThem() {
        val show = MediaMeta(title = "CNN", rewindStartMs = 1_000)
        assertTrue(PlaybackHealth.itemOf(show) != PlaybackHealth.itemOf(show.copy(rewindStartMs = 2_000)))
        assertTrue(PlaybackHealth.itemOf(MediaMeta(title = "Show", episodeNumber = 1)) != PlaybackHealth.itemOf(MediaMeta(title = "Show", episodeNumber = 2)))
        assertEquals("a changing programme title does not matter with a key", PlaybackHealth.itemOf(MediaMeta(title = "CNN", subtitle = "News", contentKey = "k")), PlaybackHealth.itemOf(MediaMeta(title = "CNN", subtitle = "Sport", contentKey = "k")))
        assertNull(PlaybackHealth.itemOf(MediaMeta()))
    }

    @Test
    fun withoutAVideoNoDecoderIsNamed() {
        val decoder = StreamInfoRow(StreamInfoLabel.DECODER, StreamInfoValue.Decoder(DecoderKind.SOFTWARE))
        assertNull(PlaybackReadout.of(listOf(decoder), 0).decoder)
        assertEquals(DecoderKind.SOFTWARE, PlaybackReadout.of(listOf(decoder, StreamInfoRow(StreamInfoLabel.VIDEO, StreamInfoValue.Video("H264", 1920, 1080))), 1).decoder!!.kind)
    }

    @Test
    fun calmIsWhatPlayedSinceTheLastStop() {
        on(); t += 60_000; on(buffering = true); on(); t += 20_000
        assertEquals(20_000L, h.snapshot()!!.calmMs)
        h.reconnect("live"); t += 5_000
        assertEquals(5_000L, h.snapshot()!!.calmMs)
    }
}
