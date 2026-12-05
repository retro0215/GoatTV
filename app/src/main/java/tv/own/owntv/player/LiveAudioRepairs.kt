package tv.own.owntv.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest

/**
 * AUDIO-009: what a Live audio-track switch must do so the TV's decoder survives it.
 *
 * A bitstreamed (Dolby / DTS) track re-selected in place leaves some TV decoders producing broken sound or silence
 * while the sink reports nothing wrong; tearing the output down once and opening it fresh is what a tune does and
 * what works. Live re-primed only when the stream was seekable (a seek on an unseekable live stream is a full
 * reconnect) and judged "passthrough" from the decoder name or input MIME type, which misses E-AC-3 JOC and DTS-HD.
 *
 * Now, as on VOD, the decision comes from the AudioTrack the sink actually opened ([outputPassthrough]; the old guess
 * only while nothing is open yet), and an unseekable stream re-opens the audio output by switching the audio renderer
 * off and on again: a fresh AudioTrack at the live edge, no reconnect, video untouched.
 */
object LiveAudioRePrime {
    enum class Action { SELECT, SELECT_AND_SEEK, SELECT_AND_REOPEN_AUDIO }

    fun decide(
        alreadySelected: Boolean,
        legacyPassthrough: Boolean,
        outputPassthrough: Boolean?,
        seekable: Boolean,
        /** False while the audio track type is switched off on purpose (muted preview, Multiscreen suspension). */
        audioEnabled: Boolean,
    ): Action {
        if (alreadySelected || !audioEnabled) return Action.SELECT // nothing playing to re-prime, or no change
        val passthrough = outputPassthrough ?: legacyPassthrough
        if (!passthrough) return Action.SELECT // decoded in the app: the plain override is already correct
        return if (seekable) Action.SELECT_AND_SEEK else Action.SELECT_AND_REOPEN_AUDIO
    }
}

/**
 * AUDIO-003: the audio of a playing Live channel can become undecodable after it started (the TV or soundbar changed
 * the formats it accepts: an EDID flap, a soundbar switched off, the AUDIO-002 PCM-only fallback). The track list's
 * support flags change with it, but only the first 300 ms after the start were ever checked, so the channel kept
 * playing silent video until the customer changed channel.
 */
object AudioDecodabilityWatch {
    /** How long "no decodable audio" must hold before acting (a capability change settles in well under this). */
    const val DEBOUNCE_MS = 2_000L

    /**
     * Returns once [undecodable] has been true for [debounceMs] without interruption. A brief flap (true, then false
     * again within the window) is ignored; never returns while the audio stays decodable.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun awaitPersistentlyUndecodable(undecodable: Flow<Boolean>, debounceMs: Long = DEBOUNCE_MS) {
        undecodable.distinctUntilChanged()
            .transformLatest { bad -> if (bad) { delay(debounceMs); emit(Unit) } }
            .first()
    }
}
