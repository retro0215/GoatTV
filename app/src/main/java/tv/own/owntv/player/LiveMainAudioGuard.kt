package tv.own.owntv.player

import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi

/**
 * AUDIO-010: Live TV and Multiscreen started on whatever audio track Media3 scored highest. With a preferred
 * language Media3 matches the language only; inside it, a commentary or audio-description track flagged as the
 * stream's default (or listed first, or simply having more channels) won, so a channel could open on the
 * commentary while the main mix sat one entry below. Movies and Series already had a guard for this
 * ([MainAudioGuard]); live playback had none.
 *
 * This is that same guard, reused, with the live rules around it:
 *  - it acts only when the engine's own pick is IDENTIFIED as commentary or audio description (label, or Media3
 *    role flags) — never on channel count or bitrate, so a stereo track is not "commentary" and a 5.1 track is
 *    not "main" by shape alone, and a track with no usable metadata is left alone;
 *  - it moves only to a playable, normal track in the customer's preferred language (or the pick's own
 *    language when none is set; untagged tracks are acceptable): an only track, or an only track in that
 *    language, is kept;
 *  - the system "Audio description" accessibility setting (Android 13+) keeps an audio-description pick —
 *    commentary is still moved;
 *  - it decides once per player per channel, never after the customer picked a track for that channel, and its
 *    own move is not recorded as the customer's pick.
 */
@UnstableApi
object LiveMainAudio {

    /** The engine's audio tracks in the ordinal order the HUD ids use (group by group, track by track). */
    fun infos(tracks: Tracks): List<VodAudioTrackInfo> {
        val out = ArrayList<VodAudioTrackInfo>()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                out += vodAudioTrackInfo(out.size, group.getTrackFormat(i), group.isTrackSupported(i), group.isTrackSelected(i))
            }
        }
        return out
    }

    /**
     * The guard's decision for live playback. [audioDescriptionRequested] = the customer asked the system for
     * audio description: an audio-description pick is theirs to keep, so nothing moves.
     */
    fun decide(
        tracks: List<VodAudioTrackInfo>,
        preferredLanguage: String?,
        audioDescriptionRequested: Boolean,
    ): GuardDecision {
        val decision = MainAudioGuard.decide(tracks, preferredLanguage?.takeIf { it.isNotBlank() })
        if (audioDescriptionRequested && decision.reason == GuardReason.AUDIO_DESCRIPTION_TO_MAIN) {
            return GuardDecision(decision.from, null, GuardReason.KEPT_FOR_ACCESSIBILITY)
        }
        return decision
    }

    /** The override selecting audio track number [ordinal] (as counted by [infos]); null when it is gone. */
    fun overrideFor(tracks: Tracks, ordinal: Int): TrackSelectionOverride? {
        var n = 0
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            if (ordinal < n + group.length) return TrackSelectionOverride(group.mediaTrackGroup, listOf(ordinal - n))
            n += group.length
        }
        return null
    }

    /** The audio tracks of [tracks] as carry candidates, numbered like [infos] (engine id = the HUD ordinal). */
    fun candidates(tracks: Tracks): List<AudioCandidate> {
        val out = ArrayList<AudioCandidate>()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                val f = group.getTrackFormat(i)
                out += AudioCandidate(
                    index = out.size,
                    engineId = out.size,
                    language = f.language,
                    codec = f.sampleMimeType?.substringAfter('/'),
                    channels = f.channelCount.takeIf { it != androidx.media3.common.Format.NO_VALUE },
                    title = f.label,
                    selected = group.isTrackSelected(i),
                )
            }
        }
        return out
    }

    /** The system accessibility "Audio description" preference (API 33+); false where it does not exist. */
    fun audioDescriptionRequested(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && runCatching {
            context.getSystemService(AccessibilityManager::class.java)?.isAudioDescriptionRequested == true
        }.getOrDefault(false)
}

/**
 * When the Live engine's guard may look at a track report, and the customer's own pick for the channel. One
 * instance per engine.
 *
 * A customer pick holds for the channel it was made on — including retries, restores and rebuilds of that
 * channel — and a new channel starts clean. The guard decides once per tune: a reconnect on the same player
 * keeps the override it set, and a rebuilt player (which starts from Media3's default again) is a new tune.
 *
 * A rebuilt player (stereo recovery, a setting change, an audio-output recovery, a decoder rescue) also starts
 * without the customer's override, so the pick is kept as engine-independent metadata ([AudioChoice]) and
 * re-found once per tune in the new player's list (until it is listed) — only on an unambiguous [AudioTrackMatcher] match, never
 * on another channel.
 */
@UnstableApi
class LiveAudioGuardSession(private val enabled: Boolean) {
    private var channel: String? = null
    private var manualPick = false
    private var decided = false
    private var restoreChecked = false

    /** The customer's pick on the current channel (metadata only), when the brand flag is on. */
    var manualChoice: AudioChoice? = null
        private set

    /** A tune of [channelKey] is starting (a new channel, or a reopen/rebuild of the same one). */
    fun onTune(channelKey: String) {
        if (channelKey != channel) {
            channel = channelKey
            manualPick = false
            manualChoice = null
        }
        decided = false
        restoreChecked = false
    }

    /** The customer chose an audio track for the current channel; [choice] describes it when known. */
    fun onManualPick(choice: AudioChoice? = null) {
        manualPick = true
        if (enabled && choice != null) manualChoice = choice
        restoreChecked = true // the pick is the current selection: nothing to restore on this tune
    }

    val mayGuard: Boolean get() = enabled && !manualPick && !decided

    /** The guard has reached a decision for this tune (whatever it was). */
    fun markDecided() {
        decided = true
    }

    /**
     * Where the customer's pick is in [candidates] (the new player's list), or null to leave the selection
     * alone. Answers at most once per tune, and only once tracks exist.
     */
    fun restoreTarget(candidates: List<AudioCandidate>): AudioCandidate? {
        val choice = manualChoice ?: return null
        if (restoreChecked || candidates.isEmpty()) return null
        val result = AudioTrackMatcher.match(choice, candidates)
        // A track not (yet) in the list is looked for again in the next report; a found or ambiguous one is final.
        if (result.outcome != CarryOutcome.MISSING) restoreChecked = true
        return result.target?.takeIf { result.outcome == CarryOutcome.MATCHED && !it.selected }
    }
}

/**
 * Multiscreen tile: the same guard on a tile's own player. A tile has no audio track menu, so every audio
 * choice on it is automatic; it decides once per player, when the tile first has audio selected (an unfocused
 * tile's audio is disabled, so the decision waits for focus). Parking and resuming a tile keeps the override.
 */
@UnstableApi
class TileMainAudioGuard(
    private val player: Player,
    private val preferredLanguage: () -> String?,
    private val audioDescriptionRequested: () -> Boolean,
    private val onDecision: (GuardDecision) -> Unit = {},
) : Player.Listener {
    var decided = false
        private set

    override fun onTracksChanged(tracks: Tracks) {
        if (decided) return
        val decision = LiveMainAudio.decide(LiveMainAudio.infos(tracks), preferredLanguage(), audioDescriptionRequested())
        if (decision.reason == GuardReason.NO_SELECTION) return
        decided = true
        val target = decision.to?.let { LiveMainAudio.overrideFor(tracks, it) }
        if (target != null) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setOverrideForType(target).build()
        }
        onDecision(if (decision.switches && target == null) decision.copy(to = null, reason = GuardReason.NO_SUITABLE_ALTERNATIVE) else decision)
    }
}
