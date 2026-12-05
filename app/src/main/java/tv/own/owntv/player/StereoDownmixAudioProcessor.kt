package tv.own.owntv.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * AUDIO-006: "Stereo only" (and the one-tap stereo recovery) must send TRUE two-channel PCM.
 *
 * The stereo sink already refused passthrough (PCM-only capabilities), but Media3 asks audio decoders for every
 * channel they have, so a 5.1 AC-3/E-AC-3/AAC track left the app as six-channel PCM and was downmixed — or sent
 * as multichannel LPCM over HDMI — by the platform or the TV. This processor downmixes in the app instead, before
 * the AudioTrack, so the device and the TV only ever see 2.0.
 *
 * The coefficients are Android's own platform ChannelMix values (the ones Media3 copies): centre (dialogue)
 * goes to both sides at −3 dB, the LFE at −6 dB, each surround to its own side at −3 dB; left stays left and
 * right stays right. Nothing is dropped, and the level matches what the platform's own downmix produced
 * before. 7.1 (8 channels) uses the same rule extended to the side pair. Samples are summed in floating point
 * and saturated at the 16-bit limits, so a loud multichannel peak is held at full scale instead of wrapping.
 *
 * The matrices are written out here rather than taken from [ChannelMixingMatrix.createForConstantPower]: in
 * Media3 1.11.0 its 3–6 channel → stereo tables are laid out one row per OUTPUT channel, while the matrix (and
 * Media3's own AudioMixingUtil) reads one row per INPUT channel, so they would send front-right and centre to
 * the wrong sides. Ours are in the input-row order [ChannelMixingMatrix.getMixingCoefficient] expects.
 *
 * It never fails a stream: mono and stereo pass untouched. Phase 3C: every other channel count is downmixed too,
 * so "Stereo only" never leaves the app as multichannel PCM. The layouts Media3 opens (Util.getAudioTrackChannelConfig:
 * 3–8, 10 = 5.1.4, 12 = 7.1.4, in Android's channel-bit order) use the rule above, with the back-centre channel
 * split like the centre and the height channels sent to their own side at −3 dB. A count with no defined layout
 * (9, 11, 13+) is folded equally into both sides at 1/√n — a true 2.0 that drops nothing, without a stereo
 * image, because guessing which channel is "left" would be worse. Anything but 16-bit PCM is left alone (the
 * sink converts to 16-bit before this runs, so in practice that never happens).
 */
@UnstableApi
class StereoDownmixAudioProcessor : BaseAudioProcessor() {

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        StereoDownmix.matrixFor(inputAudioFormat.channelCount) ?: return AudioProcessor.AudioFormat.NOT_SET
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // The active input format (a configure() takes effect at the next flush), never a pending one.
        val channels = inputAudioFormat.channelCount
        val matrix = StereoDownmix.matrixFor(channels) ?: return
        val frames = inputBuffer.remaining() / (channels * BYTES_PER_SAMPLE)
        val out = replaceOutputBuffer(frames * 2 * BYTES_PER_SAMPLE)
        repeat(frames) {
            var left = 0f
            var right = 0f
            for (c in 0 until channels) {
                val sample = inputBuffer.short.toFloat()
                left += sample * matrix.getMixingCoefficient(c, 0)
                right += sample * matrix.getMixingCoefficient(c, 1)
            }
            out.putShort(StereoDownmix.saturate(left))
            out.putShort(StereoDownmix.saturate(right))
        }
        out.flip()
    }

    private companion object {
        const val BYTES_PER_SAMPLE = 2
    }
}

/** The downmix rule, separate so it can be checked without an audio pipeline. */
@UnstableApi
object StereoDownmix {
    private const val MINUS_3_DB = 0.7071f
    private const val MINUS_6_DB = 0.5f

    // One row per INPUT channel, in Android's PCM channel order: (to left, to right).
    private val FL = floatArrayOf(1.0f, 0.0f)
    private val FR = floatArrayOf(0.0f, 1.0f)
    private val FC = floatArrayOf(MINUS_3_DB, MINUS_3_DB)
    private val LFE = floatArrayOf(MINUS_6_DB, MINUS_6_DB)
    private val LEFT_SURROUND = floatArrayOf(MINUS_3_DB, 0.0f)
    private val RIGHT_SURROUND = floatArrayOf(0.0f, MINUS_3_DB)

    private val BACK_CENTER = FC
    private val LEFT_HEIGHT = LEFT_SURROUND
    private val RIGHT_HEIGHT = RIGHT_SURROUND

    /** Highest channel count a stereo downmix is offered for (Media3 opens at most 24). */
    const val MAX_CHANNELS = 24

    /**
     * Input layouts per channel count, in Android's channel-bit order (the order Media3 opens them in):
     * 7 = 5.1 + back centre; 8 = 7.1 FL FR FC LFE BL BR SL SR; 10 = 5.1.4; 12 = 7.1.4 (TFL TFR TBL TBR).
     */
    private val LAYOUTS: Map<Int, List<FloatArray>> = mapOf(
        3 to listOf(FL, FR, FC),
        4 to listOf(FL, FR, LEFT_SURROUND, RIGHT_SURROUND),
        5 to listOf(FL, FR, FC, LEFT_SURROUND, RIGHT_SURROUND),
        6 to listOf(FL, FR, FC, LFE, LEFT_SURROUND, RIGHT_SURROUND),
        7 to listOf(FL, FR, FC, LFE, LEFT_SURROUND, RIGHT_SURROUND, BACK_CENTER),
        8 to listOf(FL, FR, FC, LFE, LEFT_SURROUND, RIGHT_SURROUND, LEFT_SURROUND, RIGHT_SURROUND),
        10 to listOf(FL, FR, FC, LFE, LEFT_SURROUND, RIGHT_SURROUND, LEFT_HEIGHT, RIGHT_HEIGHT, LEFT_HEIGHT, RIGHT_HEIGHT),
        12 to listOf(
            FL, FR, FC, LFE, LEFT_SURROUND, RIGHT_SURROUND, LEFT_SURROUND, RIGHT_SURROUND,
            LEFT_HEIGHT, RIGHT_HEIGHT, LEFT_HEIGHT, RIGHT_HEIGHT,
        ),
    )

    private val matrices: Map<Int, ChannelMixingMatrix> = (3..MAX_CHANNELS).associateWith { n ->
        val rows = LAYOUTS[n]
        if (rows != null) {
            ChannelMixingMatrix(n, 2, rows.flatMap { it.asList() }.toFloatArray())
        } else {
            ChannelMixingMatrix(n, 2, FloatArray(n * 2) { (1.0 / kotlin.math.sqrt(n.toDouble())).toFloat() })
        }
    }

    /** True when [channelCount] has a defined speaker layout (else it is folded equally, see the class doc). */
    fun hasLayout(channelCount: Int): Boolean = channelCount in LAYOUTS

    /** The downmix for [channelCount] input channels, or null when the audio is left as it is (≤ 2, > 24). */
    fun matrixFor(channelCount: Int): ChannelMixingMatrix? = matrices[channelCount]

    /** [value] rounded to a 16-bit sample, held at full scale rather than wrapping. */
    fun saturate(value: Float): Short = value.coerceIn(Short.MIN_VALUE.toFloat(), Short.MAX_VALUE.toFloat()).roundToInt().toShort()
}
