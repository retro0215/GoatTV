package tv.own.owntv.player

import tv.own.owntv.features.settings.data.LiveBuffer

/**
 * AUDIO-001: everything a Live TV ExoPlayer ([LivePreviewEngine]) has fixed at construction. The engine keeps one
 * player across tunes, so a player built under other settings must be replaced before the next channel plays.
 *
 * It used to compare only the buffer numbers and the one-tap stereo recovery. "Stereo only" (the audio sink) and
 * "Hardware decoding" (the decoder order) are fixed at construction as well, and the engine rebuilt for them only
 * when a channel was playing at the moment the setting changed — so a change made in Settings while Live TV was
 * stopped (the usual way: Home → Settings → back) never reached Live TV until something else released the player.
 *
 * [forceStereo] is the EFFECTIVE sink choice ("Stereo only" or the session's stereo recovery), so Auto and
 * Surround — which build the same sink — never cost a rebuild.
 */
internal data class LivePlayerBuild(
    val loadControl: LiveBuffer.LoadControlMs,
    /** Audio sink pinned to stereo PCM ("Stereo only", or the session's one-tap stereo recovery). */
    val forceStereo: Boolean,
    /** Software decoders listed first ("Hardware decoding" off). */
    val softwareFirst: Boolean,
    /** The session's one-tap stereo recovery was active. */
    val stereoRecovery: Boolean,
) {
    /**
     * Why a player built as [built] cannot play a tune that needs this build (empty: reuse it). Null [built] = no
     * player yet, nothing to replace.
     */
    fun staleReasons(built: LivePlayerBuild?): List<String> {
        built ?: return emptyList()
        return buildList {
            if (built.loadControl != loadControl) add(REASON_LOAD_CONTROL)
            if (built.forceStereo != forceStereo) add(REASON_AUDIO_OUTPUT)
            if (built.softwareFirst != softwareFirst) add(REASON_DECODER_ORDER)
            if (built.stereoRecovery != stereoRecovery) add(REASON_STEREO_RECOVERY)
        }
    }

    companion object {
        const val REASON_LOAD_CONTROL = "load_control"
        const val REASON_AUDIO_OUTPUT = "audio_output"
        const val REASON_DECODER_ORDER = "decoder_order"
        const val REASON_STEREO_RECOVERY = "stereo_recovery"
    }
}
