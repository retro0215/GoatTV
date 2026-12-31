package tv.own.owntv.features.multiscreen

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.features.multiscreen.MultiscreenTileRecovery.Failure
import tv.own.owntv.features.multiscreen.MultiscreenTileRecovery.Step
import tv.own.owntv.player.LiveReconnectBudget

/**
 * BUG-020 / BUG-021: a failed tile recovers by itself where Live TV would, bounded, and reports a clear failure when
 * it cannot. Phase 10F review: the budget is forgiven only after a minute of healthy playback (a stream that connects
 * and drops at once cannot loop forever), and a 403 is never presented as the connection limit. BUG-019: the
 * connection count per playlist. Pure; synthetic addresses and a fake clock.
 */
class MultiscreenTileRecoveryTest {

    private val ts = "http://provider.example.invalid/live/u/p/101.ts"
    private val m3u8 = "http://provider.example.invalid/live/u/p/101.m3u8"
    private val badHttp = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
    private var clock = 1_000_000L
    private fun recovery(customUa: Boolean = false, fallbackUa: Boolean = false, hls: Boolean = false) =
        MultiscreenTileRecovery(ts, customUa, fallbackUa, hls, now = { clock })

    private fun reload(step: Step) = step as Step.Reload
    private val drop = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED

    @Test fun `network drops reload from the edge after 2, 4 and 8 s, then report`() {
        val r = recovery()
        assertEquals(listOf(2_000L, 4_000L, 8_000L), (1..3).map { reload(r.onError(drop, null)).delayMs })
        assertEquals(Step.Fail(Failure.NETWORK), r.onError(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW, null))
        assertEquals("a server error is temporary", 2_000L, reload(recovery().onError(badHttp, 502)).delayMs)
    }

    @Test fun `a stream that connects and drops at once is reloaded at most 3 times - never forever`() {
        val r = recovery()
        var reloads = 0
        var last: Step = reload(r.onError(drop, null)).also { reloads++ }
        repeat(50) {
            if (last !is Step.Reload) return@repeat
            clock += 3_000 // plays for a few seconds, then drops again
            r.onPlaying()
            clock += 2_000
            last = r.onError(drop, null)
            if (last is Step.Reload) reloads++
        }
        assertEquals(MultiscreenTileRecovery.MAX_TRANSIENT_RETRIES, reloads)
        assertEquals(Step.Fail(Failure.NETWORK), last)
    }

    @Test fun `after a minute of healthy playback a later drop gets the full budget again`() {
        val r = recovery()
        repeat(3) { r.onError(drop, null); clock += 10_000; r.onPlaying() }
        clock += LiveReconnectBudget.HEALTHY_MS
        assertEquals("forgiven: first back-off again", 2_000L, reload(r.onError(drop, null)).delayMs)
    }

    @Test fun `the account's session limit - one wait, then connection limit reached (never a raw error)`() {
        val r = recovery()
        assertEquals(MultiscreenTileRecovery.SESSION_RELEASE_MS, reload(r.onError(badHttp, 458)).delayMs)
        assertEquals(Step.Fail(Failure.CONNECTION_LIMIT), r.onError(badHttp, 458))
        val r2 = recovery()
        r2.onError(badHttp, 509)
        assertEquals(Step.Fail(Failure.CONNECTION_LIMIT), r2.onError(badHttp, 509))
        val r3 = recovery()
        r3.onError(badHttp, 458); r3.onPlaying(); clock += 5_000
        assertEquals("a brief play does not buy another wait", Step.Fail(Failure.CONNECTION_LIMIT), r3.onError(badHttp, 458))
    }

    @Test fun `a 403 is never called the connection limit - fallback identity once, then the channel`() {
        val r = recovery()
        val step = reload(r.onError(badHttp, 403))
        assertTrue(step.fallbackUserAgent)
        assertEquals(ts, step.url)
        assertEquals(Step.Fail(Failure.CHANNEL), r.onError(badHttp, 403))
        assertEquals("a configured identity is never replaced", Step.Fail(Failure.CHANNEL), recovery(customUa = true).onError(badHttp, 403))
    }

    @Test fun `a ts answered with a playlist plays as HLS, then the other form, each once`() {
        val r = recovery()
        val hls = reload(r.onError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, null))
        assertEquals(ts, hls.url); assertTrue(hls.asHls)
        assertEquals(m3u8, reload(r.onError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, null)).url)
        assertEquals(Step.Fail(Failure.CHANNEL), r.onError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, null))
        assertEquals("a 404 tries the sibling form", m3u8, reload(recovery().onError(badHttp, 404)).url)
    }

    @Test fun `a refusal never invents another address`() {
        assertEquals(ts, reload(recovery(customUa = true).onError(badHttp, 429)).url)
    }

    // ---- WP-C (OwnTV 5.2.3 audit): decoder exhausted vs broken ----

    @Test fun `a decoder the device has no instance left for is reported as capacity at once`() {
        val r = recovery()
        assertEquals(Step.Fail(Failure.CAPACITY), r.onError(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, null, decoderExhausted = true))
    }

    @Test fun `any other decoder failure gets one restart on a fresh decoder, then is reported`() {
        val r = recovery()
        val first = reload(r.onError(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, null))
        assertTrue("a fresh decoder", first.restart)
        assertEquals(0L, first.delayMs)
        assertEquals(Step.Fail(Failure.DECODER), r.onError(PlaybackException.ERROR_CODE_DECODING_FAILED, null))
        assertTrue("Retry gives the restart back", reload(r.manualRetry()).url == ts)
        assertTrue(reload(r.onError(PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED, null)).restart)
    }

    @Test fun `exhaustion is read from the vendor phrases, only on init or query failures`() {
        val init = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        for (text in listOf("Failed to init: No more instances", "INSUFFICIENT_RESOURCE", "android.media.MediaCodec.error_0 Error 0xfffffff4", "codec reclaimed by resource manager")) {
            assertTrue(text, MultiscreenTileRecovery.isDecoderExhausted(init, listOf("x", text)))
        }
        assertTrue(!MultiscreenTileRecovery.isDecoderExhausted(init, listOf("configure failed")))
        assertTrue(!MultiscreenTileRecovery.isDecoderExhausted(init, emptyList()))
        assertTrue(!MultiscreenTileRecovery.isDecoderExhausted(PlaybackException.ERROR_CODE_DECODING_FAILED, listOf("no more instances")))
        assertTrue(MultiscreenTileRecovery.isDecoderExhausted(PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED, listOf("No more instances")))
    }

    @Test fun `OK on a failed tile starts the whole ladder again from the channel's own address`() {
        val r = recovery()
        r.onError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, null)
        r.onError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, null)
        repeat(4) { r.onError(PlaybackException.ERROR_CODE_TIMEOUT, null) }
        assertEquals(Step.Reload(ts, false, false, 0), r.manualRetry())
        assertEquals("the budget is full again", 2_000L, reload(r.onError(PlaybackException.ERROR_CODE_TIMEOUT, null)).delayMs)
    }

    @Test fun `Live TV's lessons carry over - a blocked default identity and an HLS-redirecting panel start right`() {
        val r = recovery(fallbackUa = true, hls = true)
        assertTrue(r.fallbackUserAgent && r.asHls)
        assertTrue("and never over a configured User-Agent", !recovery(customUa = true, fallbackUa = true).fallbackUserAgent)
    }

    // ---- BUG-019 ----

    private fun ch(id: Long, source: Long) = ChannelEntity(id = id, sourceId = source, name = "C$id", streamUrl = "u$id")

    @Test fun `connection limit - counted per playlist, replace frees its own slot, unknown limit never blocks`() {
        val tiles = listOf(ch(1, 1), ch(2, 1), ch(3, 2))
        val limits = mapOf(1L to 2, 2L to 1, 3L to 0)
        val limit = { id: Long -> limits[id] ?: 0 }
        assertTrue(MultiscreenConnections.wouldExceed(tiles, ch(4, 1), null, limit))
        assertTrue(!MultiscreenConnections.wouldExceed(tiles, ch(4, 1), tiles[0], limit))
        assertTrue(MultiscreenConnections.wouldExceed(tiles, ch(5, 2), null, limit))
        assertTrue("0 = unknown", !MultiscreenConnections.wouldExceed(tiles, ch(6, 3), null, limit))
        assertTrue("already on screen opens nothing", !MultiscreenConnections.wouldExceed(tiles, ch(1, 1), null, limit))
    }
}
