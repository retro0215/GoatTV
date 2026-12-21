package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** WP-B (OwnTV 5.2.3 audit): live recovery timeout and 458 retry, mpv audio layouts, MPEG-2/4 hardware decoding. */
class PlayerPhase1WpBTest {

    private val player: String by lazy {
        (File("src/main/java/tv/own/owntv/player/OwnTVPlayer.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/player/OwnTVPlayer.kt")).readText()
    }

    // ---- audio layouts (MpvAudioChannels) ----

    @Test fun `a 5_1 output stops at 5_1`() = assertEquals("stereo,5.1", MpvAudioChannels.listFor(setOf(2, 6)))

    @Test fun `a 7_1 receiver gets both`() = assertEquals("stereo,5.1,7.1", MpvAudioChannels.listFor(setOf(1, 2, 6, 8)))

    @Test fun `a stereo output gets stereo`() = assertEquals("stereo", MpvAudioChannels.listFor(setOf(1, 2)))

    @Test fun `an output that reports nothing keeps auto-safe, as before`() =
        assertEquals(MpvAudioChannels.UNKNOWN, MpvAudioChannels.listFor(emptySet()))

    @Test fun `before Android 13 a TV with no HDMI output plays its own stereo speakers`() {
        assertEquals(setOf(2), MpvAudioChannels.withoutRouting(null))
        assertEquals(setOf(2, 6), MpvAudioChannels.withoutRouting(setOf(2, 6)))
        assertEquals("an HDMI output reporting no counts keeps auto-safe", MpvAudioChannels.UNKNOWN,
            MpvAudioChannels.listFor(MpvAudioChannels.withoutRouting(emptySet())))
    }

    @Test fun `Stereo only and the stereo recovery still force stereo, and mpv never bitstreams`() {
        assertTrue(player.contains("MpvAudioChannels.listFor(MpvAudioChannels.outputPcmChannelCounts(context)) else \"stereo\""))
        assertFalse(player.contains("setOptionString(\"audio-spdif\""))
        assertFalse(player.contains("setPropertyString(\"audio-spdif\""))
    }

    // ---- live recovery ----

    @Test fun `live raw TS retries 5xx and 458 at most three times and keeps reconnect at EOF`() {
        val ts = OwnTVPlayer.streamLavfOptionsFor("http://panel/live/7.ts", live = true, hls = false)
        assertTrue(ts.startsWith(OwnTVPlayer.STREAM_RECONNECT_OPTIONS))
        assertTrue(ts.contains("reconnect_at_eof=1"))
        assertTrue(ts.contains("reconnect_on_http_error=[5xx,458]"))
        assertTrue(ts.contains("reconnect_max_retries=3"))
    }

    @Test fun `HLS, films and catch-up keep the old options - no 458 retry, no EOF reconnect`() {
        for (o in listOf(
            OwnTVPlayer.streamLavfOptionsFor("http://panel/live/7.m3u8", live = true, hls = true),
            OwnTVPlayer.streamLavfOptionsFor("http://panel/movie/7.mkv", live = false, hls = false),
            OwnTVPlayer.streamLavfOptionsFor("http://panel/timeshift/7.ts", live = false, hls = false),
        )) assertEquals(OwnTVPlayer.STREAM_RECONNECT_OPTIONS, o)
    }

    @Test fun `a dead live connection is given up in 10 s, films keep their own timeouts`() {
        assertEquals(10, OwnTVPlayer.LIVE_NETWORK_TIMEOUT_SECS)
        assertTrue(OwnTVPlayer.LIVE_NETWORK_TIMEOUT_SECS * 1000L <= OwnTVPlayer.LIVE_OPEN_TIMEOUT_MS)
        assertEquals(60, OwnTVPlayer.MPV_NETWORK_TIMEOUT_SECS)
        assertTrue(player.contains("(if (isLiveContent) LIVE_NETWORK_TIMEOUT_SECS else VOD_OPEN_NETWORK_TIMEOUT_SECS).toString()"))
    }

    @Test fun `TLS verification is never weakened`() {
        assertTrue(player.contains("setOptionString(\"tls-verify\", \"yes\")"))
        assertFalse(player.contains("\"tls-verify\", \"no\""))
    }

    // ---- MPEG-2 / MPEG-4 hardware decoding ----

    @Test fun `hwdec-codecs is mpv's default list plus MPEG-2 and MPEG-4 part 2`() {
        val codecs = OwnTVPlayer.HWDEC_CODECS.split(',')
        assertTrue(codecs.containsAll(listOf("h264", "vc1", "hevc", "vp8", "vp9", "av1", "prores", "prores_raw", "ffv1", "dpx", "apv")))
        assertTrue("mpeg2video" in codecs && "mpeg4" in codecs)
        assertEquals(codecs.size, codecs.toSet().size)
        assertTrue(player.contains("setOptionString(\"hwdec-codecs\", HWDEC_CODECS)"))
    }
}
