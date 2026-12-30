package tv.own.owntv.core.diagnostics

import tv.own.owntv.player.PlaybackFact

/**
 * One-click troubleshooting (Ask AI expansion, Phase 4): the closed list of things the device check may offer to do.
 * Each one is an action the app already has (the Diagnostic Center's, the player's or a Settings page). The assistant
 * never adds, words or starts one, and none of them clears app data, resets anything, or touches favorites, history,
 * progress, logins or parental controls.
 *
 * [confirm]: asks first, because it interrupts what is playing or changes a setting or track.
 */
enum class DeviceFix(val confirm: Boolean = false, val needsPlayer: Boolean = false, val opensSettings: Boolean = false) {
    RETRY_PLAYBACK(confirm = true, needsPlayer = true),
    OTHER_AUDIO_TRACK(confirm = true, needsPlayer = true),
    /** The Movies & Series player, as in Settings; the other one stays as the automatic fallback. */
    SWITCH_PLAYER(confirm = true),
    REFRESH_PLAYLIST,
    REFRESH_GUIDE,
    /** Posters and logos only. */
    CLEAR_IMAGES,
    OPEN_PLAYLISTS(opensSettings = true),
    OPEN_GUIDES(opensSettings = true),
    OPEN_PLAYER_SETTINGS(opensSettings = true),
}

/** How a fix started. */
enum class FixStart { DONE, STARTED, ALREADY_RUNNING, NOTHING_TO_DO, NOT_ALLOWED }

/** What the new measurements say about the problem the fix was for. Only [FIXED] claims an improvement. */
enum class FixVerdict {
    FIXED, NOT_FIXED,
    /** It needs some watching before a new measurement can say anything. */
    TOO_EARLY,
    STILL_RUNNING,
    /** What would show it could not be measured this time. */
    CANNOT_TELL,
    NOT_DONE,
}

data class FixReport(val fix: DeviceFix, val finding: CheckFinding, val verdict: FixVerdict)

/** What the check found, what may be offered for it now, and whether support should take over. */
data class FixPlan(val offers: List<DeviceFix>, val contactSupport: Boolean)

object DeviceFixRules {
    const val MAX_OFFERS = 3

    /** Nothing on this device can solve these: they go to support at once. */
    private val FOR_SUPPORT = setOf(CheckFinding.ACCOUNT_REJECTED, CheckFinding.SERVICE_UNREACHABLE, CheckFinding.PLAYBACK_REFUSED)

    /** The steps for one finding, best first. [live]: what was watched last was live TV (null = nothing was). */
    fun stepsFor(f: CheckFinding, live: Boolean?): List<DeviceFix> = when (f) {
        CheckFinding.NO_INTERNET, CheckFinding.WIFI_WEAK, CheckFinding.CONNECTION_SLOW,
        CheckFinding.ACCOUNT_REJECTED, CheckFinding.SERVICE_UNREACHABLE -> emptyList()
        CheckFinding.NO_PLAYLIST -> listOf(DeviceFix.OPEN_PLAYLISTS)
        CheckFinding.PLAYBACK_REFUSED -> listOf(DeviceFix.RETRY_PLAYBACK)
        CheckFinding.PLAYBACK_AUDIO_FAILED -> listOf(DeviceFix.OTHER_AUDIO_TRACK, DeviceFix.RETRY_PLAYBACK) + otherPlayer(live)
        CheckFinding.PLAYBACK_VIDEO_FAILED -> otherPlayer(live) + DeviceFix.RETRY_PLAYBACK
        CheckFinding.PLAYBACK_FAILED -> listOf(DeviceFix.RETRY_PLAYBACK) + otherPlayer(live)
        CheckFinding.UNSTABLE_STREAM, CheckFinding.UNSTABLE_CAUSE_UNKNOWN -> listOf(DeviceFix.RETRY_PLAYBACK)
        CheckFinding.PICTURE_DROPS -> otherPlayer(live)
        CheckFinding.MEMORY_LOW, CheckFinding.STORAGE_LOW -> listOf(DeviceFix.CLEAR_IMAGES)
        CheckFinding.PLAYLIST_EMPTY, CheckFinding.PLAYLIST_REFRESH_FAILED -> listOf(DeviceFix.REFRESH_PLAYLIST)
        CheckFinding.GUIDE_MISSING -> listOf(DeviceFix.OPEN_GUIDES)
        CheckFinding.GUIDE_EMPTY, CheckFinding.GUIDE_REFRESH_FAILED, CheckFinding.GUIDE_OLD -> listOf(DeviceFix.REFRESH_GUIDE)
    }

    /** The one-click switch is the Movies & Series player only; live TV has its own choice in Settings. */
    private fun otherPlayer(live: Boolean?): List<DeviceFix> = when (live) {
        false -> listOf(DeviceFix.SWITCH_PLAYER)
        true -> listOf(DeviceFix.OPEN_PLAYER_SETTINGS)
        null -> emptyList()
    }

    /**
     * What to offer now. A step already tried for this problem is not offered again, and after [FixLog.MAX_TRIES] steps
     * none are: the customer is sent to support instead of round in circles.
     */
    fun plan(findings: List<CheckFinding>, check: DeviceCheck, log: FixLog, fixesOn: Boolean, player: Boolean, audioTracks: Int, screen: Boolean): FixPlan {
        val live = check.playback.orNull?.live
        val spent = log.spent()
        val offers = if (!fixesOn || spent) emptyList() else findings
            .flatMap { f -> stepsFor(f, live).filterNot { log.tried(it, f) } }
            .distinct()
            .filter { (player || !it.needsPlayer) && (screen || !it.opensSettings) && (it != DeviceFix.OTHER_AUDIO_TRACK || audioTracks > 1) }
            .take(MAX_OFFERS)
        val failed = findings.any { f -> log.failed(f) && offers.none { it in stepsFor(f, live) } }
        // Nothing to offer is no dead end: support takes over, unless a step for it is still showing its effect.
        val stuck = offers.isEmpty() && findings.none { log.waiting(it) }
        return FixPlan(offers, contactSupport = findings.isNotEmpty() && (spent || failed || stuck || findings.any { it in FOR_SUPPORT }))
    }

    /** The finding [fix] is offered for (the most important one it belongs to). */
    fun findingFor(fix: DeviceFix, findings: List<CheckFinding>, live: Boolean?, log: FixLog): CheckFinding? =
        findings.firstOrNull { fix in stepsFor(it, live) && !log.tried(fix, it) }

    /**
     * Compares the new measurements with the problem. [sinceMs]: time since the fix; [before]: the playback the fix was
     * for, as it was when the fix started. Fixed only when what proves it was measured this time, on the same film or
     * channel and after the fix; a finding that is merely missing proves nothing.
     */
    fun verdict(fix: DeviceFix, finding: CheckFinding, after: DeviceCheck, sinceMs: Long, before: PlaybackFact?): FixVerdict {
        val findings = DeviceCheckRules.findings(after)
        return when (finding) {
            CheckFinding.PLAYBACK_REFUSED, CheckFinding.PLAYBACK_AUDIO_FAILED, CheckFinding.PLAYBACK_VIDEO_FAILED, CheckFinding.PLAYBACK_FAILED,
            CheckFinding.UNSTABLE_STREAM, CheckFinding.UNSTABLE_CAUSE_UNKNOWN, CheckFinding.PICTURE_DROPS ->
                playbackVerdict(fix, finding, after.playback.orNull, sinceMs, before)
            CheckFinding.MEMORY_LOW -> when (val m = after.memory.orNull) {
                null -> FixVerdict.CANNOT_TELL
                else -> if (finding !in findings) FixVerdict.FIXED else if (m.low) FixVerdict.NOT_FIXED else FixVerdict.TOO_EARLY // Android's earlier warnings still count
            }
            CheckFinding.STORAGE_LOW -> when {
                after.device.orNull == null -> FixVerdict.CANNOT_TELL
                finding in findings -> FixVerdict.NOT_FIXED
                else -> FixVerdict.FIXED
            }
            CheckFinding.PLAYLIST_EMPTY, CheckFinding.PLAYLIST_REFRESH_FAILED, CheckFinding.NO_PLAYLIST -> {
                val list = after.playlist.orNull
                when {
                    after.playlistSync.orNull == SyncOutcome.RUNNING -> FixVerdict.STILL_RUNNING
                    // e.g. "the refresh failed" became "it is empty": still a playlist problem
                    findings.any { it in PLAYLIST } -> FixVerdict.NOT_FIXED
                    list == null -> FixVerdict.CANNOT_TELL
                    !list.hasSource -> FixVerdict.NOT_FIXED
                    // only a refresh that ended well shows that refreshing works again
                    finding == CheckFinding.PLAYLIST_REFRESH_FAILED && after.playlistSync.orNull != SyncOutcome.SUCCEEDED -> FixVerdict.CANNOT_TELL
                    else -> FixVerdict.FIXED
                }
            }
            CheckFinding.GUIDE_MISSING, CheckFinding.GUIDE_EMPTY, CheckFinding.GUIDE_REFRESH_FAILED, CheckFinding.GUIDE_OLD -> when {
                after.guideSync.orNull == SyncOutcome.RUNNING -> FixVerdict.STILL_RUNNING
                // e.g. "old" became "the refresh failed": still a guide problem
                findings.any { it in GUIDE } -> FixVerdict.NOT_FIXED
                // the guide is judged together with the playlist: without either there was nothing to find
                after.playlist.orNull?.hasSource != true || (after.guide.orNull?.sourceCount ?: 0) == 0 -> FixVerdict.CANNOT_TELL
                else -> FixVerdict.FIXED
            }
            CheckFinding.NO_INTERNET, CheckFinding.WIFI_WEAK, CheckFinding.CONNECTION_SLOW,
            CheckFinding.ACCOUNT_REJECTED, CheckFinding.SERVICE_UNREACHABLE -> FixVerdict.CANNOT_TELL // no step is offered for these
        }
    }

    private fun playbackVerdict(fix: DeviceFix, finding: CheckFinding, p: PlaybackFact?, sinceMs: Long, before: PlaybackFact?): FixVerdict {
        val switched = fix == DeviceFix.SWITCH_PLAYER
        // The other player is used from the next opening on: what played before the change says nothing about it.
        if (switched && (p == null || p.live || p.startedAgoMs > sinceMs)) return FixVerdict.TOO_EARLY
        if (p == null) return FixVerdict.CANNOT_TELL
        // Another film or channel says nothing about the one that had the problem.
        if (before == null || p.item != before.item) return if (switched) FixVerdict.TOO_EARLY else FixVerdict.CANNOT_TELL
        // What happened before the fix is not counted.
        val sameViewing = p.viewing == before.viewing
        val played = minOf(p.playedMs - if (sameViewing) before.playedMs else 0L, sinceMs)
        val rebuffers = p.totalRebuffers - if (sameViewing) before.totalRebuffers else 0
        val reconnects = p.totalReconnects - if (sameViewing) before.totalReconnects else 0
        return when (finding) {
            // The cause may be named differently by now; the stops themselves are what counts.
            CheckFinding.UNSTABLE_STREAM, CheckFinding.UNSTABLE_CAUSE_UNKNOWN -> when {
                // ten minutes watched without a stop since then: a few early ones no longer count
                sinceMs >= WATCH_MS && minOf(p.calmMs, played) >= WATCH_MS -> FixVerdict.FIXED
                rebuffers >= DeviceCheckRules.UNSTABLE_REBUFFERS || reconnects >= DeviceCheckRules.UNSTABLE_RECONNECTS -> FixVerdict.NOT_FIXED
                // a stop or two in a short time could be the same trouble: that needs the full ten minutes
                sinceMs < WATCH_MS || played < (if (rebuffers + reconnects == 0) MIN_PLAYED_MS else WATCH_MS) -> FixVerdict.TOO_EARLY
                else -> FixVerdict.FIXED
            }
            CheckFinding.PICTURE_DROPS -> when {
                played < MIN_PLAYED_MS -> FixVerdict.TOO_EARLY
                DeviceCheckRules.dropsPicture(p) -> FixVerdict.NOT_FIXED
                // no count or no frame rate from this player: not proof that the picture is fine
                p.droppedFrames == null || p.readout?.video?.fps == null -> FixVerdict.CANNOT_TELL
                else -> FixVerdict.FIXED
            }
            else -> when {
                p.failed -> FixVerdict.NOT_FIXED // the same failure, or another one in its place
                p.playing && !p.buffering -> FixVerdict.FIXED
                else -> FixVerdict.TOO_EARLY
            }
        }
    }

    private val PLAYLIST = setOf(CheckFinding.NO_PLAYLIST, CheckFinding.PLAYLIST_EMPTY, CheckFinding.PLAYLIST_REFRESH_FAILED)
    private val GUIDE = setOf(CheckFinding.GUIDE_MISSING, CheckFinding.GUIDE_EMPTY, CheckFinding.GUIDE_REFRESH_FAILED, CheckFinding.GUIDE_OLD)

    /** Loading stops are counted over this long (PlaybackHealth.RECENT_MS). */
    const val WATCH_MS = tv.own.owntv.player.PlaybackHealth.RECENT_MS
    const val MIN_PLAYED_MS = 3 * 60_000L
}

/**
 * The steps tried in the last hour, in memory only, shared by the Ask AI screen and Ask AI over the player. It keeps
 * a problem from being "fixed" the same way twice and lets a later check judge a step that needed watching first.
 */
class FixLog(private val now: () -> Long = android.os.SystemClock::elapsedRealtime) {
    private data class Try(val fix: DeviceFix, val finding: CheckFinding, val at: Long, val before: PlaybackFact?, var verdict: FixVerdict? = null)

    private val tries = mutableListOf<Try>()

    @Synchronized fun started(fix: DeviceFix, finding: CheckFinding, before: PlaybackFact? = null) { trim(); tries += Try(fix, finding, now(), before) }

    /** The step did not run (refused, nothing to do): it does not count as a try. */
    @Synchronized fun notDone(fix: DeviceFix, finding: CheckFinding) { tries.removeAll { it.fix == fix && it.finding == finding && it.verdict == null } }

    @Synchronized fun judged(r: FixReport) { tries.lastOrNull { it.fix == r.fix && it.finding == r.finding }?.verdict = r.verdict }

    data class Pending(val fix: DeviceFix, val finding: CheckFinding, val sinceMs: Long, val before: PlaybackFact?)

    /** A step whose result was not known yet, to be judged by the next check. */
    @Synchronized fun pending(): Pending? {
        trim()
        return tries.lastOrNull { it.verdict == null || it.verdict in OPEN }?.let { Pending(it.fix, it.finding, now() - it.at, it.before) }
    }

    @Synchronized fun tried(fix: DeviceFix, finding: CheckFinding): Boolean { trim(); return tries.any { it.fix == fix && it.finding == finding } }

    @Synchronized fun failed(finding: CheckFinding): Boolean { trim(); return tries.any { it.finding == finding && it.verdict == FixVerdict.NOT_FIXED } }

    /** A step for it runs, or needs some watching before it can be judged. */
    @Synchronized fun waiting(finding: CheckFinding): Boolean {
        trim()
        return tries.any { it.finding == finding && (it.verdict == null || it.verdict == FixVerdict.TOO_EARLY || it.verdict == FixVerdict.STILL_RUNNING) }
    }

    @Synchronized fun spent(): Boolean { trim(); return tries.size >= MAX_TRIES }

    @Synchronized fun forget() = tries.clear()

    private fun trim() { val t = now(); tries.removeAll { t - it.at > KEEP_MS } }

    companion object {
        const val KEEP_MS = 60 * 60_000L
        const val MAX_TRIES = 4
        private val OPEN = setOf(FixVerdict.TOO_EARLY, FixVerdict.STILL_RUNNING, FixVerdict.CANNOT_TELL)
    }
}

/** What Ask AI may ask of the video on screen (AskAiPlayerControl). */
interface FixPlayer {
    val audioTrackCount: Int
    fun retryPlayback(): Boolean
    fun otherAudioTrack(): Boolean
    /** Playing without an error, or failed: there is something new to measure. */
    fun settled(): Boolean
}

/** Runs the steps that are not the player's. */
interface DeviceFixActions {
    /** The active profile is known and may change things on this TV (never Kids). Asked before every step, the player's too. */
    suspend fun allowed(): Boolean
    suspend fun apply(fix: DeviceFix): FixStart
    /** A refresh this started (or found running) has ended. */
    suspend fun ended(fix: DeviceFix): Boolean
}
