package tv.own.owntv.player

import android.media.AudioTrack
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 3C: AUDIO-002 (a dead-object audio error left Live on PCM-only for the session), AUDIO-005 (the video
 * "Hardware decoding" setting reordered audio decoders), the stereo sink's fallback, and mpv Live track rules.
 *
 * Everything here is player-state and configuration logic. Whether a real HDMI blip produces the dead-object
 * error, and whether the rebuilt player then bitstreams again on a given TV/AVR, needs the device matrix.
 */
class AudioRecoveryPhase3CTest {

    private val ac3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setChannelCount(6).build()
    private fun write(code: Int) = AudioSink.WriteException(code, ac3, true)

    // ---- AUDIO-002: which errors count ----

    @Test fun `only a dead-object write error is the one that forces PCM-only capabilities`() {
        assertTrue(AudioOutputRecovery.isDeadObject(write(AudioTrack.ERROR_DEAD_OBJECT)))
        assertTrue("native -32 on some devices", AudioOutputRecovery.isDeadObject(write(-32)))
        assertFalse(AudioOutputRecovery.isDeadObject(write(AudioTrack.ERROR_INVALID_OPERATION)))
        assertFalse(AudioOutputRecovery.isDeadObject(write(AudioTrack.ERROR_BAD_VALUE)))
        assertFalse(AudioOutputRecovery.isDeadObject(IllegalStateException("x")))
        assertFalse(AudioOutputRecovery.isDeadObject(AudioSink.InitializationException("init failed", 0, ac3, false, null)))
    }

    @Test fun `a dead object on the Auto or Surround sink marks the player stale for the next tune`() {
        val r = AudioOutputRecovery(enabled = true)
        r.onTune("ch1")
        assertNull(r.staleReason())
        assertTrue(r.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = false))
        assertEquals(AudioOutputRecovery.REASON, r.staleReason())
        r.onPlayerBuilt() // the next tune rebuilt it: the new receiver reads the real output
        assertNull(r.staleReason())
        assertFalse(r.capabilitiesReset)
    }

    @Test fun `Stereo only and stereo recovery have fixed PCM capabilities - nothing to restore`() {
        val r = AudioOutputRecovery(enabled = true)
        assertFalse(r.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = true))
        assertNull(r.staleReason())
        assertFalse(r.shouldRebuildNow(audioLost = true))
    }

    @Test fun `other errors and other brands change nothing`() {
        val r = AudioOutputRecovery(enabled = true)
        assertFalse(r.onSinkError(write(AudioTrack.ERROR_INVALID_OPERATION), stereoSink = false))
        assertNull(r.staleReason())
        val off = AudioOutputRecovery(enabled = false)
        assertFalse(off.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = false))
        assertNull(off.staleReason())
        assertFalse(off.shouldRebuildNow(audioLost = true))
    }

    // ---- AUDIO-002: bounded rebuild of the playing channel ----

    @Test fun `the playing channel is rebuilt only when the player reports the audio lost`() {
        val r = AudioOutputRecovery(enabled = true)
        r.onTune("ch1")
        r.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = false)
        assertFalse("sound still decoded (Shield): no reconnect now, passthrough back at the next tune", r.shouldRebuildNow(audioLost = false))
        assertTrue(r.shouldRebuildNow(audioLost = true))
    }

    @Test fun `once per channel - the same error again on that channel never loops`() {
        val r = AudioOutputRecovery(enabled = true)
        r.onTune("ch1")
        r.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = false)
        assertTrue(r.shouldRebuildNow(audioLost = true))
        // The rebuild replays the same channel; it fails the same way.
        r.onTune("ch1"); r.onPlayerBuilt()
        r.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = false)
        assertFalse(r.shouldRebuildNow(audioLost = true))
        assertEquals("still replaced at the next tune", AudioOutputRecovery.REASON, r.staleReason())
    }

    @Test fun `at most three immediate rebuilds per session across channels, reset when Live is left`() {
        val r = AudioOutputRecovery(enabled = true)
        repeat(AudioOutputRecovery.MAX_IMMEDIATE_REBUILDS) { i ->
            r.onTune("ch$i"); r.onPlayerBuilt()
            r.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = false)
            assertTrue(r.shouldRebuildNow(audioLost = true))
        }
        r.onTune("ch9"); r.onPlayerBuilt()
        r.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = false)
        assertFalse(r.shouldRebuildNow(audioLost = true))
        r.clear()
        assertNull("no stale state survives the session", r.staleReason())
        r.onTune("ch9")
        r.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = false)
        assertTrue(r.shouldRebuildNow(audioLost = true))
    }

    @Test fun `the recovery and the video-only decoder order are on for GoatTV only, and act that way in this build`() {
        val goat = tv.own.owntv.BuildConfig.FLAVOR_brand == "goat"
        assertEquals("on for GoatTV, off for the other brands", goat, tv.own.owntv.BuildConfig.AUDIO_OUTPUT_RECOVERY)
        assertEquals("on for GoatTV, off for the other brands", goat, tv.own.owntv.BuildConfig.VIDEO_ONLY_DECODER_ORDER)

        // The real features with this brand's own settings (the tests above choose them).
        val recovery = AudioOutputRecovery(tv.own.owntv.BuildConfig.AUDIO_OUTPUT_RECOVERY)
        recovery.onTune("ch1")
        assertEquals(goat, recovery.onSinkError(write(AudioTrack.ERROR_DEAD_OBJECT), stereoSink = false))
        assertEquals(if (goat) AudioOutputRecovery.REASON else null, recovery.staleReason())
        assertEquals(goat, recovery.shouldRebuildNow(audioLost = true))

        val aac = listOf(codec("vendor.aac", MimeTypes.AUDIO_AAC, true), codec("c2.android.aac", MimeTypes.AUDIO_AAC, false))
        assertEquals(
            if (goat) listOf("vendor.aac", "c2.android.aac") else listOf("c2.android.aac", "vendor.aac"),
            DecoderOrder.order(MimeTypes.AUDIO_AAC, aac).map { it.name },
        )
        val avc = listOf(codec("hw.avc", MimeTypes.VIDEO_H264, true), codec("sw.avc", MimeTypes.VIDEO_H264, false))
        assertEquals("video is the same for every brand", listOf("sw.avc", "hw.avc"), DecoderOrder.order(MimeTypes.VIDEO_H264, avc).map { it.name })
    }

    // ---- AUDIO-002: how the Live engine uses it ----

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf { it.exists() } ?: File("app/src/main/java/tv/own/owntv/$name"))
            .readText().replace("\r\n", "\n")

    private val live by lazy { source("player/LivePreviewEngine.kt") }

    @Test fun `the Live engine feeds sink errors, tunes, builds and releases into the recovery`() {
        assertTrue(live.contains("audioRecovery.onSinkError(audioSinkError, stereoSink = builtConfig?.forceStereo == true)"))
        assertTrue(live.contains("val stale = wantedBuild().staleReasons(builtConfig) + listOfNotNull(audioRecovery.staleReason())"))
        assertTrue(live.contains("audioRecovery.onTune(meta.contentKey ?: url)"))
        assertTrue(live.contains("audioRecovery.onPlayerBuilt()"))
        val release = live.substringAfter("    fun release() {").substringBefore("\n    }\n")
        assertTrue(release.contains("audioRecovery.clear()"))
    }

    @Test fun `a muted preview or suspended output never counts as lost audio`() {
        val lost = live.substringAfter("    private fun recoverLostAudio(").substringBefore("\n    }\n")
        assertTrue(lost.contains("hasAudioTrack && !audioTrackDisabled"))
        // Phase 8A (BUG-007): every rebuild now abandons itself when the customer retuned or stopped during the
        // settle delay (tune generation), so the flag that asked for it is gone.
        assertTrue(lost.contains("rebuildForSettingChange()"))
        assertTrue(live.contains("if (tuneGeneration != generation || currentUrl != url) {"))
    }

    @Test fun `the recovery never touches the saved Surround setting`() {
        val recovery = source("player/AudioOutputRecovery.kt")
        assertFalse(recovery.contains("settings."))
        assertFalse(recovery.contains("SurroundMode"))
    }

    // ---- AUDIO-005: decoder order ----

    private fun codec(name: String, mime: String, hardware: Boolean) =
        MediaCodecInfo.newInstance(name, mime, mime, null, hardware, !hardware, hardware, false, false)

    @Test fun `Hardware decoding off puts software video decoders first, hardware kept as backstop`() {
        val list = listOf(codec("hw.avc", MimeTypes.VIDEO_H264, true), codec("sw.avc", MimeTypes.VIDEO_H264, false))
        assertEquals(listOf("sw.avc", "hw.avc"), DecoderOrder.order(MimeTypes.VIDEO_H264, list, videoOnly = true).map { it.name })
    }

    @Test fun `audio decoders keep Media3's normal order`() {
        val aac = listOf(codec("vendor.aac", MimeTypes.AUDIO_AAC, true), codec("c2.android.aac", MimeTypes.AUDIO_AAC, false))
        assertEquals(listOf("vendor.aac", "c2.android.aac"), DecoderOrder.order(MimeTypes.AUDIO_AAC, aac, videoOnly = true).map { it.name })
        val ac3 = listOf(codec("dolby.ac3", MimeTypes.AUDIO_AC3, true), codec("sw.ac3", MimeTypes.AUDIO_AC3, false))
        assertEquals(listOf("dolby.ac3", "sw.ac3"), DecoderOrder.order(MimeTypes.AUDIO_AC3, ac3, videoOnly = true).map { it.name })
    }

    @Test fun `brands without the flag keep the old shared order`() {
        val aac = listOf(codec("vendor.aac", MimeTypes.AUDIO_AAC, true), codec("c2.android.aac", MimeTypes.AUDIO_AAC, false))
        assertEquals(listOf("c2.android.aac", "vendor.aac"), DecoderOrder.order(MimeTypes.AUDIO_AAC, aac, videoOnly = false).map { it.name })
    }

    @Test fun `the renderer factory routes every decoder list through the rule`() {
        val renderers = source("player/ExoRenderers.kt")
        assertTrue(renderers.contains("DecoderOrder.order(mime, MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling))"))
        assertTrue("decoder fallback kept", renderers.contains("setEnableDecoderFallback(true)"))
    }

    // ---- Stereo sink fallback ----

    @Test fun `the stereo fallback stays downmixed PCM and never Media3's passthrough sink`() {
        val policy = source("player/AudioOutputPolicy.kt")
        assertTrue(policy.contains("if (kind == AudioSinkKind.STEREO_PCM) return@getOrElse stereoFallbackSink("))
        val fallback = policy.substringAfter("    private fun stereoFallbackSink(").substringBefore("\n        }\n")
        assertTrue(fallback.contains(".setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)"))
        assertTrue(fallback.contains(".setAudioProcessors(arrayOf(StereoDownmixAudioProcessor()))"))
        assertTrue(fallback.contains(".setEnableFloatOutput(false)"))
        assertTrue(policy.substringAfter("    private fun stereoFallbackSink(").contains("?.let(::PcmOnlyAudioSink)"))
    }

    @Test fun `the last-resort sink refuses every encoded format and offload`() {
        val inner = mockk<AudioSink>(relaxed = true)
        every { inner.getFormatSupport(any()) } returns AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        val sink = PcmOnlyAudioSink(inner)
        val pcm = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT).setChannelCount(2).build()
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(pcm))
        for (mime in listOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_TRUEHD)) {
            val f = Format.Builder().setSampleMimeType(mime).build()
            assertEquals(mime, AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(f))
            assertFalse(sink.supportsFormat(f))
        }
    }

    // ---- mpv Live: per-channel track rules ----

    private fun cand(i: Int, lang: String, title: String?, selected: Boolean = false) =
        AudioCandidate(i, 10 + i, lang, "ac3", 2, title, selected)

    @Test fun `a new live channel on mpv starts from aid auto - the previous channel's pick does not leak`() {
        val s = VodAudioSelectionSession(enabled = true, guardEnabled = true, liveEnabled = true)
        s.newItem(isLive = true)
        assertTrue(s.takeAidReset())
        assertFalse("once per item", s.takeAidReset())
        val old = VodAudioSelectionSession(enabled = true, guardEnabled = true, liveEnabled = false)
        old.newItem(isLive = true)
        assertFalse("flag off: exactly the old live behaviour", old.takeAidReset())
        assertFalse(old.mayGuard("mpv"))
    }

    @Test fun `mpv live - the guard looks once, never after a pick, and the pick stays with its channel`() {
        val s = VodAudioSelectionSession(enabled = true, guardEnabled = true, liveEnabled = true)
        s.newItem(isLive = true)
        assertTrue(s.isLiveItem())
        assertTrue(s.mayGuard("mpv"))
        val list = listOf(cand(0, "en", "Commentary", selected = true), cand(1, "en", null))
        s.userSelected("mpv", list[0], list)
        assertFalse("the customer chose commentary: kept", s.mayGuard("mpv"))
        assertEquals("kept across a retry of the channel", 0, s.currentChoice()?.index)
        s.newItem(isLive = true) // zap
        assertNull("never carried to another channel", s.currentChoice())
        assertTrue(s.mayGuard("mpv"))
        s.markGuarded("mpv")
        assertFalse(s.mayGuard("mpv"))
    }

    @Test fun `VOD keeps its own flags`() {
        val s = VodAudioSelectionSession(enabled = true, guardEnabled = false, liveEnabled = true)
        s.newItem(isLive = false)
        assertFalse(s.mayGuard("mpv"))
        assertTrue(s.takeAidReset())
    }

    @Test fun `OwnTVPlayer wires mpv live behind the live flag, with the accessibility-aware rule`() {
        val p = source("player/OwnTVPlayer.kt")
        assertTrue(p.contains("liveEnabled = tv.own.owntv.BuildConfig.LIVE_MAIN_AUDIO_GUARD"))
        assertTrue(p.contains("if (!isLiveContent || tv.own.owntv.BuildConfig.LIVE_MAIN_AUDIO_GUARD) recordMpvAudioDiagnostics()"))
        assertTrue(p.contains("LiveMainAudio.decide(infos, prefAudioLang, LiveMainAudio.audioDescriptionRequested(context))"))
        // Series audio memory: the reset is still taken before every loadfile, and also applies when a series language is set.
        assertTrue(p.contains("val aidReset = vodAudioSession.takeAidReset()"))
        assertTrue(p.contains("if (aidReset || seriesAudioSession.preference() != null) setPropertyString(\"aid\", \"auto\")"))
    }
}
