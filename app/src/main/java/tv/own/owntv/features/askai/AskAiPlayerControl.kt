package tv.own.owntv.features.askai

import tv.own.owntv.player.PlaybackEngine

/**
 * The live TV hooks the in-player Ask AI may use, exactly those the remote has at that moment (the shell passes null
 * where the HUD has no CH+/− or digit entry, e.g. a film, a catch-up position or a channel opened outside Live TV).
 */
class AskAiChannelHooks(
    /** The remote's CH+ (+1) / CH− (−1): the same list, order, favorites and category as the remote. */
    val zap: ((Int) -> Unit)?,
    /** The remote's digits: the same hidden-channel and category rules. True when a channel was tuned. */
    val tuneByNumber: (suspend (Int) -> Boolean)?,
)

/**
 * Runs a checked Ask AI action on what is playing (Phase 3). It only calls what the HUD and the media session already
 * call, so the player's lifecycle, engine and stream are never touched: pause/play act only when the state differs (a
 * repeated "pause" never resumes), seeking is skipped on live streams, tracks are chosen by language among the tracks
 * the stream has, and channels move through the remote's own CH+/− and digit paths.
 *
 * Returns false when the action does not apply to what is playing; the answer then says so.
 */
class AskAiPlayerControl(
    private val engine: () -> PlaybackEngine?,
    private val channels: () -> AskAiChannelHooks,
    /** The HUD's own Retry for a channel whose link could not be had; null when that is not the problem. */
    private val retryTune: () -> (() -> Unit)? = { null },
    private val health: () -> tv.own.owntv.player.PlaybackFact? = { tv.own.owntv.player.PlaybackHealth.instance?.snapshot() },
) : tv.own.owntv.core.diagnostics.FixPlayer {
    override val audioTrackCount: Int get() = engine()?.audioTracks()?.size ?: 0

    /** The HUD's Retry button. */
    override fun retryPlayback(): Boolean {
        retryTune()?.let { it(); return true }
        (engine() ?: return false).retry()
        return true
    }

    /** The next audio track of this video, as picked in the HUD; a video its sound had stopped is started again. */
    override fun otherAudioTrack(): Boolean {
        val e = engine() ?: return false
        val tracks = e.audioTracks()
        if (tracks.size < 2) return false
        val at = tracks.indexOfFirst { it.selected }
        e.selectAudio(tracks[(at + 1) % tracks.size].mpvId)
        if (e.error.value != null) e.retry()
        return true
    }

    /** Failed, or really playing: mpv calls itself "playing" while it is still opening the address, so [health] decides. */
    override fun settled(): Boolean = engine()?.let {
        it.error.value != null || (it.isPlaying.value && !it.buffering.value && health()?.let { h -> h.playing && !h.buffering } != false)
    } ?: true

    /** Whether a player is there to ask (false: nothing playing yet). */
    fun hasPlayer(): Boolean = engine() != null

    suspend fun run(a: AskAiAction): Boolean {
        val e = engine() ?: return false
        return when (a.kind) {
            AskAiActionKind.PAUSE -> { if (e.isPlaying.value) e.togglePlayPause(); true }
            AskAiActionKind.PLAY -> { if (!e.isPlaying.value) e.togglePlayPause(); true }
            AskAiActionKind.SEEK_RELATIVE -> vod(e) { it.seekBy((a.seconds ?: return false) * 1000L) }
            AskAiActionKind.SEEK_TO -> vod(e) { it.seekBy((a.position ?: return false) * 1000L - it.position.value) }
            AskAiActionKind.RESTART -> vod(e) { it.seekBy(-it.position.value) }
            AskAiActionKind.NEXT_EPISODE -> if (e.nav.value.hasNext) { e.next(); true } else false
            AskAiActionKind.PREVIOUS_EPISODE -> if (e.nav.value.hasPrev) { e.previous(); true } else false
            AskAiActionKind.SET_AUDIO_LANGUAGE -> {
                val track = trackFor(e.audioTracks(), a.language) ?: return false
                if (!track.selected) e.selectAudio(track.mpvId)
                true
            }
            AskAiActionKind.SET_SUBTITLES -> {
                if (a.language == AskAiActionCheck.OFF) { e.disableSubtitles(); return true }
                val track = trackFor(e.textTracks(), a.language) ?: return false
                if (!track.selected) e.selectSubtitle(track.mpvId)
                true
            }
            AskAiActionKind.VOLUME -> {
                val muted = e.volume.value == 0
                when (a.volume) {
                    AskAiVolume.UP -> e.adjustVolumeByUser(VOLUME_STEP)
                    AskAiVolume.DOWN -> e.adjustVolumeByUser(-VOLUME_STEP)
                    AskAiVolume.MUTE -> if (!muted) e.toggleMute()
                    AskAiVolume.UNMUTE -> if (muted) e.toggleMute()
                    null -> return false
                }
                true
            }
            AskAiActionKind.CHANNEL_UP -> channels().zap?.let { it(+1); true } ?: false
            AskAiActionKind.CHANNEL_DOWN -> channels().zap?.let { it(-1); true } ?: false
            AskAiActionKind.TUNE_CHANNEL -> {
                val n = a.number ?: return false
                channels().tuneByNumber?.invoke(n) ?: false
            }
            else -> false
        }
    }

    private inline fun vod(e: PlaybackEngine, block: (PlaybackEngine) -> Unit): Boolean {
        if (e.isLiveContent) return false
        block(e)
        return true
    }

    // Language codes in either ISO spelling ("fre" or "fra"), or a code or name in the label ("AC3-GER", "Español").
    private fun trackFor(tracks: List<tv.own.owntv.player.TrackOption>, language: String?): tv.own.owntv.player.TrackOption? =
        AskAiTrackLanguage.find(tracks, language)

    /**
     * The tracks to let the customer choose from when [a] asked for a language the stream does not name on some tracks
     * ("Subtitle 2", "FORCED"): every track of that kind, never a guess. Empty when a picker would not help.
     */
    fun tracksToPick(a: AskAiAction): List<tv.own.owntv.player.TrackOption> {
        val e = engine() ?: return emptyList()
        return when (a.kind) {
            AskAiActionKind.SET_AUDIO_LANGUAGE -> AskAiTrackLanguage.toPick(e.audioTracks(), a.language)
            AskAiActionKind.SET_SUBTITLES -> if (a.language == AskAiActionCheck.OFF) emptyList() else AskAiTrackLanguage.toPick(e.textTracks(), a.language)
            else -> emptyList()
        }
    }

    /** Plays the track the customer picked from [tracksToPick]. */
    fun selectTrack(kind: AskAiActionKind, track: tv.own.owntv.player.TrackOption): Boolean {
        val e = engine() ?: return false
        if (track.selected) return true
        when (kind) {
            AskAiActionKind.SET_AUDIO_LANGUAGE -> e.selectAudio(track.mpvId)
            AskAiActionKind.SET_SUBTITLES -> e.selectSubtitle(track.mpvId)
            else -> return false
        }
        return true
    }

    companion object {
        /** One "louder" = the HUD volume dialog's step. */
        const val VOLUME_STEP = 10
    }
}
