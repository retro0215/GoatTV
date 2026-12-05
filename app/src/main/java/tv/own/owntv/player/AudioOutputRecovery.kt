package tv.own.owntv.player

import android.media.AudioTrack
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink

/**
 * AUDIO-002: one AudioTrack "dead object" write error used to leave Live TV on PCM-only for the rest of the
 * session.
 *
 * The failure sequence (Media3 1.11.0, AudioTrackAudioOutput / AudioTrackAudioOutputProvider):
 *  1. An HDMI or audio-HAL blip (TV input switched away, AVR power-cycled, audio server restart) makes
 *     AudioTrack.write return ERROR_DEAD_OBJECT (or the native -32).
 *  2. Media3 treats that as recoverable and, for a sink built with a Context (the Auto/Surround sink), replaces
 *     the output's capabilities with the PCM-only defaults until "the next differing capability event".
 *  3. The renderer re-checks its formats: AC-3/E-AC-3 on a box without a Dolby decoder and DTS on most boxes
 *     become unsupported, so the audio track is dropped and the picture plays on in silence. Boxes that can
 *     decode Dolby keep sound but lose passthrough.
 *  4. Live keeps ONE player across tunes, so every later channel inherits the PCM-only capabilities (and the
 *     ladder hands Dolby channels to mpv as "no decodable audio") until an HDMI event that happens to differ
 *     from the defaults restores them — the "an HDMI port switch fixes it" report.
 *
 * A new player registers a new capability receiver, which reads the real HDMI capabilities, so a rebuild is
 * what undoes step 2. This decides when:
 *  - only after the error that causes step 2 (a dead-object write error) on the Auto/Surround sink — the
 *    "Stereo only" / stereo-recovery sink has fixed PCM capabilities and nothing to restore;
 *  - at the next tune, always (no extra connection: the tune opens the stream anyway);
 *  - on the channel that is playing, only when the player itself reports that the audio was lost (audio tracks
 *    exist, none can be selected, and audio is not disabled on purpose by a muted preview or audio suspension),
 *    at most once per channel and [MAX_IMMEDIATE_REBUILDS] times per session — never in a loop. It cannot and
 *    does not try to detect silence on the TV side while the player reports a healthy output.
 *
 * It never writes the saved Surround setting. Not thread-safe: the Live engine uses it on the main thread.
 */
@UnstableApi
class AudioOutputRecovery(private val enabled: Boolean) {

    /** The current player's capabilities were forced to PCM-only by a dead-object write error. */
    var capabilitiesReset: Boolean = false
        private set

    private var channel: String? = null
    private var immediateUsedOnChannel = false
    private var immediateRebuilds = 0

    /** A sink error from the current player. [stereoSink]: it was built on the fixed stereo PCM sink. */
    fun onSinkError(error: Throwable, stereoSink: Boolean): Boolean {
        if (!enabled || stereoSink || !isDeadObject(error)) return false
        capabilitiesReset = true
        return true
    }

    /** A tune of [channelKey] starts (a new channel or a reopen of the same one). */
    fun onTune(channelKey: String) {
        if (channelKey != channel) {
            channel = channelKey
            immediateUsedOnChannel = false
        }
    }

    /** A new player was built: its capability receiver reads the real output again. */
    fun onPlayerBuilt() {
        capabilitiesReset = false
    }

    /** Why the player must be replaced before the next tune, or null. */
    fun staleReason(): String? = if (enabled && capabilitiesReset) REASON else null

    /**
     * Rebuild the playing channel now? [audioLost]: audio tracks exist but none is selected while audio is not
     * deliberately disabled. Consumes the attempt when it answers yes.
     */
    fun shouldRebuildNow(audioLost: Boolean): Boolean {
        if (!enabled || !capabilitiesReset || !audioLost) return false
        if (immediateUsedOnChannel || immediateRebuilds >= MAX_IMMEDIATE_REBUILDS) return false
        immediateUsedOnChannel = true
        immediateRebuilds++
        return true
    }

    /** The playback session ended (Live left) or the Surround setting changed. */
    fun clear() {
        capabilitiesReset = false
        channel = null
        immediateUsedOnChannel = false
        immediateRebuilds = 0
    }

    companion object {
        const val REASON = "audio_capabilities_reset"
        const val MAX_IMMEDIATE_REBUILDS = 3

        /** Media3's own test for the error that makes it drop to PCM-only capabilities. */
        private const val ERROR_NATIVE_DEAD_OBJECT = -32

        fun isDeadObject(error: Throwable): Boolean {
            val code = (error as? AudioSink.WriteException)?.errorCode ?: return false
            return code == AudioTrack.ERROR_DEAD_OBJECT || code == ERROR_NATIVE_DEAD_OBJECT
        }
    }
}
