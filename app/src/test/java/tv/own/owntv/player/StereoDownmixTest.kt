package tv.own.owntv.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.ToInt16PcmAudioProcessor
import com.google.common.collect.ImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * AUDIO-006: "Stereo only" (and the one-tap stereo recovery) built a PCM-only sink, which stopped passthrough but
 * still let a 5.1 track leave the app as six-channel PCM. [StereoDownmixAudioProcessor] makes the output true 2.0.
 *
 * These tests check the OUTPUT CONFIGURATION and the sample maths on the JVM. What the HDMI link carries and what
 * a TV/AVR shows can only be confirmed on a device (dumpsys media.audio_flinger, the receiver's input display).
 */
class StereoDownmixTest {

    private val rate = 48_000
    private fun format(channels: Int, encoding: Int = C.ENCODING_PCM_16BIT) = AudioProcessor.AudioFormat(rate, channels, encoding)

    /** Run [frames] (each one sample per channel) through a freshly configured processor; returns (L, R) pairs. */
    private fun downmix(channels: Int, vararg frames: ShortArray): List<Pair<Int, Int>> {
        val p = StereoDownmixAudioProcessor()
        val out = p.configure(format(channels))
        assertEquals(2, out.channelCount)
        p.flush()
        val input = ByteBuffer.allocateDirect(frames.size * channels * 2).order(ByteOrder.nativeOrder())
        frames.forEach { f -> assertEquals(channels, f.size); f.forEach { input.putShort(it) } }
        input.flip()
        p.queueInput(input)
        assertFalse("all input consumed", input.hasRemaining())
        val o = p.output
        return List(o.remaining() / 4) { o.short.toInt() to o.short.toInt() }
    }

    private fun frame(vararg s: Int) = ShortArray(s.size) { s[it].toShort() }

    // ---- Channel mapping: L stays L, R stays R, the centre reaches both ----

    @Test fun `5_1 front left stays left and front right stays right`() {
        val (fl, fr) = downmix(6, frame(10_000, 0, 0, 0, 0, 0), frame(0, 10_000, 0, 0, 0, 0))
        assertEquals(10_000 to 0, fl)
        assertEquals(0 to 10_000, fr)
    }

    @Test fun `5_1 centre (dialogue) reaches both sides at minus 3 dB, never dropped`() {
        val (l, r) = downmix(6, frame(0, 0, 10_000, 0, 0, 0)).single()
        assertEquals(7_071, l)
        assertEquals(7_071, r)
    }

    @Test fun `5_1 LFE at minus 6 dB to both and each surround to its own side`() {
        val out = downmix(
            6,
            frame(0, 0, 0, 10_000, 0, 0),
            frame(0, 0, 0, 0, 10_000, 0),
            frame(0, 0, 0, 0, 0, 10_000),
        )
        assertEquals(5_000 to 5_000, out[0])
        assertEquals(7_071 to 0, out[1])
        assertEquals(0 to 7_071, out[2])
    }

    @Test fun `5_0, quad, 3_0 and 7_1 keep the same rules`() {
        assertEquals(7_071 to 7_071, downmix(5, frame(0, 0, 10_000, 0, 0)).single()) // FL FR FC BL BR
        assertEquals(0 to 7_071, downmix(4, frame(0, 0, 0, 10_000)).single()) // FL FR BL BR
        assertEquals(7_071 to 7_071, downmix(3, frame(0, 0, 10_000)).single()) // FL FR FC
        val seven = downmix(8, frame(0, 0, 10_000, 0, 0, 0, 0, 0), frame(0, 0, 0, 0, 0, 0, 10_000, 0), frame(0, 0, 0, 0, 0, 0, 0, 10_000))
        assertEquals(7_071 to 7_071, seven[0])
        assertEquals("side left", 7_071 to 0, seven[1])
        assertEquals("side right", 0 to 7_071, seven[2])
    }

    @Test fun `every input channel contributes - nothing is discarded`() {
        for (n in listOf(3, 4, 5, 6, 8)) {
            val m = StereoDownmix.matrixFor(n)!!
            for (c in 0 until n) {
                assertTrue("channel $c of $n reaches the output", m.getMixingCoefficient(c, 0) + m.getMixingCoefficient(c, 1) > 0f)
            }
        }
    }

    // ---- No clipping wrap ----

    @Test fun `a full-scale multichannel peak saturates instead of wrapping`() {
        val (l, r) = downmix(6, frame(32_767, 32_767, 32_767, 32_767, 32_767, 32_767)).single()
        assertEquals(32_767, l)
        assertEquals(32_767, r)
        val (nl, nr) = downmix(6, frame(-32_768, -32_768, -32_768, -32_768, -32_768, -32_768)).single()
        assertEquals(-32_768, nl)
        assertEquals(-32_768, nr)
        assertEquals(Short.MAX_VALUE, StereoDownmix.saturate(1e9f))
        assertEquals(Short.MIN_VALUE, StereoDownmix.saturate(-1e9f))
    }

    @Test fun `ordinary levels are unchanged by the limiter`() {
        val (l, r) = downmix(6, frame(1_000, -2_000, 0, 0, 0, 0)).single()
        assertEquals(1_000, l)
        assertEquals(-2_000, r)
    }

    // ---- Never fails a stream ----

    @Test fun `mono and stereo pass untouched - the processor stays inactive`() {
        for (n in 1..2) {
            val p = StereoDownmixAudioProcessor()
            assertEquals(AudioProcessor.AudioFormat.NOT_SET, p.configure(format(n)))
            assertFalse(p.isActive)
        }
    }

    @Test fun `non-16-bit input is left alone, never an error`() {
        assertFalse(StereoDownmixAudioProcessor().apply { configure(format(6, C.ENCODING_PCM_FLOAT)) }.isActive)
        assertNull(StereoDownmix.matrixFor(2))
        assertNull(StereoDownmix.matrixFor(StereoDownmix.MAX_CHANNELS + 1))
    }

    // ---- Phase 3C: uncommon layouts never leave Stereo only as multichannel ----

    @Test fun `every channel count Media3 can open is downmixed to 2_0`() {
        for (n in 3..StereoDownmix.MAX_CHANNELS) {
            val p = StereoDownmixAudioProcessor()
            assertEquals("$n channels", 2, p.configure(format(n)).channelCount)
            assertTrue(p.isActive)
        }
    }

    @Test fun `6_1 back centre reaches both sides like the centre`() {
        assertEquals(7_071 to 7_071, downmix(7, frame(0, 0, 0, 0, 0, 0, 10_000)).single())
        assertEquals(10_000 to 0, downmix(7, frame(10_000, 0, 0, 0, 0, 0, 0)).single())
    }

    @Test fun `5_1_4 and 7_1_4 heights go to their own side, fronts stay put`() {
        val five = downmix(10, frame(0, 0, 0, 0, 0, 0, 10_000, 0, 0, 0), frame(0, 0, 0, 0, 0, 0, 0, 0, 0, 10_000), frame(0, 10_000, 0, 0, 0, 0, 0, 0, 0, 0))
        assertEquals("top front left", 7_071 to 0, five[0])
        assertEquals("top back right", 0 to 7_071, five[1])
        assertEquals(0 to 10_000, five[2])
        val seven = downmix(12, frame(0, 0, 10_000, 0, 0, 0, 0, 0, 0, 0, 0, 0), frame(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 10_000, 0))
        assertEquals(7_071 to 7_071, seven[0])
        assertEquals("top back left", 7_071 to 0, seven[1])
        assertTrue(StereoDownmix.hasLayout(7) && StereoDownmix.hasLayout(10) && StereoDownmix.hasLayout(12))
    }

    @Test fun `a count with no defined layout is folded equally - nothing dropped, nothing guessed`() {
        assertFalse(StereoDownmix.hasLayout(9))
        val (l, r) = downmix(9, frame(9_000, 0, 0, 0, 0, 0, 0, 0, 0)).single()
        assertEquals(3_000 to 3_000, l to r) // 1/sqrt(9)
        val m = StereoDownmix.matrixFor(16)!!
        assertEquals(m.getMixingCoefficient(15, 0), m.getMixingCoefficient(15, 1))
    }

    @Test fun `in the sink's 16-bit pipeline a 5_1 input leaves as 2_0`() {
        // The order DefaultAudioSink uses with float output off: ToInt16, then the custom processors.
        val pipeline = AudioProcessingPipeline(ImmutableList.of(ToInt16PcmAudioProcessor(), StereoDownmixAudioProcessor()))
        val out = pipeline.configure(format(6))
        assertEquals(2, out.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, out.encoding)
        assertEquals(rate, out.sampleRate)
        // A 24-bit 5.1 decode is converted to 16-bit first and downmixed as well.
        assertEquals(2, AudioProcessingPipeline(ImmutableList.of(ToInt16PcmAudioProcessor(), StereoDownmixAudioProcessor())).configure(format(6, C.ENCODING_PCM_24BIT)).channelCount)
    }

    @Test fun `Media3 1_11 default stereo tables are output-row ordered - why the app writes its own`() {
        // If this starts failing after a Media3 upgrade, Media3 fixed its table: the app's matrices stay correct
        // either way, this only documents why [StereoDownmix] does not use createForConstantPower.
        val media3 = ChannelMixingMatrix.createForConstantPower(6, 2)
        assertNotEquals("Media3 sends front right to the left output", 0f, media3.getMixingCoefficient(1, 0))
        val ours = StereoDownmix.matrixFor(6)!!
        assertEquals(0f, ours.getMixingCoefficient(0, 1))
        assertEquals(0f, ours.getMixingCoefficient(1, 0))
    }

    // ---- Where the stereo output applies, and where it does not ----

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf { it.exists() } ?: File("app/src/main/java/tv/own/owntv/$name"))
            .readText().replace("\r\n", "\n")

    @Test fun `the stereo sink downmixes and keeps the 16-bit path - Auto and Surround sink unchanged`() {
        val policy = source("player/AudioOutputPolicy.kt")
        val stereo = policy.substringAfter("AudioSinkKind.STEREO_PCM -> DefaultAudioSink.Builder()").substringBefore(".build()")
        assertTrue(stereo.contains(".setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)"))
        assertTrue(stereo.contains(".setAudioProcessors(arrayOf(StereoDownmixAudioProcessor()))"))
        assertTrue("float output bypasses custom processors", stereo.contains(".setEnableFloatOutput(false)"))
        val dynamic = policy.substringAfter("AudioSinkKind.DYNAMIC_FILTERED -> PassthroughFilteringAudioSink(").substringBefore("onCapabilitiesChanged")
        assertFalse("Auto/Surround: no downmix", dynamic.contains("StereoDownmix"))
        assertTrue("Auto/Surround keep the float setting", dynamic.contains(".setEnableFloatOutput(enableFloatOutput)"))
        assertEquals(AudioSinkKind.STEREO_PCM, AudioSinkKind.of(true))
        assertEquals(AudioSinkKind.DYNAMIC_FILTERED, AudioSinkKind.of(false))
    }

    @Test fun `Stereo only reaches the stereo sink on Live, Movies and Series and Multiscreen - Auto and Surround do not`() {
        assertTrue(source("player/LivePreviewEngine.kt").contains("forceStereo = stereoRecovery.forceStereo(surroundMode)"))
        assertTrue(source("player/ExoSubtitleEngine.kt").contains("forceStereo = !AudioOutputPolicy.allowsMultichannel(surroundMode)"))
        assertTrue(source("features/multiscreen/MultiscreenScreen.kt").contains("forceStereo = !AudioOutputPolicy.allowsMultichannel(surroundMode)"))
        assertFalse(AudioOutputPolicy.allowsMultichannel(SurroundMode.STEREO))
        assertTrue(AudioOutputPolicy.allowsMultichannel(SurroundMode.AUTO))
        assertTrue(AudioOutputPolicy.allowsMultichannel(SurroundMode.SURROUND))
    }

    @Test fun `the one-tap stereo recovery uses the same downmixed sink`() {
        val recovery = StereoRecoverySession()
        assertFalse(recovery.forceStereo(SurroundMode.AUTO))
        // Same object the Live engine builds with: forceStereo true = STEREO_PCM = the downmix.
        assertTrue(recovery.begin())
        recovery.finish(success = true)
        assertTrue(recovery.forceStereo(SurroundMode.AUTO))
        assertTrue(recovery.forceStereo(SurroundMode.SURROUND))
        assertEquals(AudioSinkKind.STEREO_PCM, AudioSinkKind.of(recovery.forceStereo(SurroundMode.SURROUND)))
    }

    @Test fun `mpv keeps its own true downmix for Stereo only`() {
        // Phase 10H: through effectiveSurround() (the setting, or Stereo only while a stereo recovery is in force).
        val p = source("player/OwnTVPlayer.kt")
        assertTrue(p.contains("if (AudioOutputPolicy.allowsMultichannel(effectiveSurround())) MpvAudioChannels.listFor(MpvAudioChannels.outputPcmChannelCounts(context)) else \"stereo\""))
        assertTrue(p.contains("if (stereoRecovery.forceStereo(surroundMode)) SurroundMode.STEREO else surroundMode"))
    }
}
