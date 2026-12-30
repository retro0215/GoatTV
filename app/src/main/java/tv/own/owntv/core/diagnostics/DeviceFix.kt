package tv.own.owntv.core.diagnostics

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
        return FixPlan(offers, contactSupport = findings.isNotEmpty() && (spent || failed || findings.any { it in FOR_SUPPORT }))
    }

    /** The finding [fix] is offered for (the most important one it belongs to). */
    fun findingFor(fix: DeviceFix, findings: List<CheckFinding>, live: Boolean?, log: FixLog): CheckFinding? =
        findings.firstOrNull { fix in stepsFor(it, live) && !log.tried(fix, it) }

    /**
     * Compares the new measurements with the problem. [sinceMs]: time since the fix. A problem that is gone only counts
     * as fixed when what shows it was measured this time.
     */
    fun verdict(fix: DeviceFix, finding: CheckFinding, after: DeviceCheck, sinceMs: Long): FixVerdict {
        val still = finding in DeviceCheckRules.findings(after)
        val p = after.playback.orNull
        // The other player is used from the next film or episode on: what played before the change says nothing about it.
        if (fix == DeviceFix.SWITCH_PLAYER && (p == null || p.live || p.startedAgoMs > sinceMs)) return FixVerdict.TOO_EARLY
        return when (finding) {
            CheckFinding.PLAYBACK_REFUSED, CheckFinding.PLAYBACK_AUDIO_FAILED, CheckFinding.PLAYBACK_VIDEO_FAILED, CheckFinding.PLAYBACK_FAILED -> when {
                p == null -> FixVerdict.CANNOT_TELL
                p.failed -> FixVerdict.NOT_FIXED // the same failure, or another one in its place
                p.playing && !p.buffering -> FixVerdict.FIXED
                else -> FixVerdict.TOO_EARLY
            }
            // Counted over the last ten minutes: only a new stretch of watching says something. The cause may be named
            // differently by now; the stops themselves are what counts.
            CheckFinding.UNSTABLE_STREAM, CheckFinding.UNSTABLE_CAUSE_UNKNOWN -> when {
                p == null -> FixVerdict.CANNOT_TELL
                sinceMs < WATCH_MS || p.playedMs < MIN_PLAYED_MS -> FixVerdict.TOO_EARLY
                else -> if (DeviceCheckRules.unstable(p)) FixVerdict.NOT_FIXED else FixVerdict.FIXED
            }
            CheckFinding.PICTURE_DROPS -> when {
                p == null -> FixVerdict.CANNOT_TELL
                p.playedMs < MIN_PLAYED_MS -> FixVerdict.TOO_EARLY
                still -> FixVerdict.NOT_FIXED
                // no count or no frame rate from this player: not proof that the picture is fine
                p.droppedFrames == null || p.readout?.video?.fps == null -> FixVerdict.CANNOT_TELL
                else -> FixVerdict.FIXED
            }
            CheckFinding.MEMORY_LOW -> when (val m = after.memory.orNull) {
                null -> FixVerdict.CANNOT_TELL
                else -> if (!still) FixVerdict.FIXED else if (m.low) FixVerdict.NOT_FIXED else FixVerdict.TOO_EARLY // Android's earlier warnings still count
            }
            CheckFinding.STORAGE_LOW -> known(after.device, still)
            CheckFinding.PLAYLIST_EMPTY, CheckFinding.PLAYLIST_REFRESH_FAILED, CheckFinding.NO_PLAYLIST ->
                if (after.playlistSync.orNull == SyncOutcome.RUNNING) FixVerdict.STILL_RUNNING else known(after.playlist, still)
            CheckFinding.GUIDE_MISSING, CheckFinding.GUIDE_EMPTY, CheckFinding.GUIDE_REFRESH_FAILED, CheckFinding.GUIDE_OLD -> when {
                after.guideSync.orNull == SyncOutcome.RUNNING -> FixVerdict.STILL_RUNNING
                after.guide.orNull == null -> FixVerdict.CANNOT_TELL
                // e.g. "old" became "the refresh failed": still a guide problem
                DeviceCheckRules.findings(after).any { it in GUIDE } -> FixVerdict.NOT_FIXED
                else -> FixVerdict.FIXED
            }
            CheckFinding.NO_INTERNET, CheckFinding.WIFI_WEAK, CheckFinding.CONNECTION_SLOW,
            CheckFinding.ACCOUNT_REJECTED, CheckFinding.SERVICE_UNREACHABLE -> FixVerdict.CANNOT_TELL // no step is offered for these
        }
    }

    private fun known(m: Measured<*>, still: Boolean): FixVerdict = when {
        m is Measured.Unavailable -> FixVerdict.CANNOT_TELL
        still -> FixVerdict.NOT_FIXED
        else -> FixVerdict.FIXED
    }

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
    private data class Try(val fix: DeviceFix, val finding: CheckFinding, val at: Long, var verdict: FixVerdict? = null)

    private val tries = mutableListOf<Try>()

    @Synchronized fun started(fix: DeviceFix, finding: CheckFinding) { trim(); tries += Try(fix, finding, now()) }

    /** The step did not run (refused, nothing to do): it does not count as a try. */
    @Synchronized fun notDone(fix: DeviceFix, finding: CheckFinding) { tries.removeAll { it.fix == fix && it.finding == finding && it.verdict == null } }

    @Synchronized fun judged(r: FixReport) { tries.lastOrNull { it.fix == r.fix && it.finding == r.finding }?.verdict = r.verdict }

    /** A step whose result was not known yet, to be judged by the next check: the step, its problem and its age. */
    @Synchronized fun pending(): Triple<DeviceFix, CheckFinding, Long>? {
        trim()
        return tries.lastOrNull { it.verdict == null || it.verdict in OPEN }?.let { Triple(it.fix, it.finding, now() - it.at) }
    }

    @Synchronized fun tried(fix: DeviceFix, finding: CheckFinding): Boolean { trim(); return tries.any { it.fix == fix && it.finding == finding } }

    @Synchronized fun failed(finding: CheckFinding): Boolean { trim(); return tries.any { it.finding == finding && it.verdict == FixVerdict.NOT_FIXED } }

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
    suspend fun apply(fix: DeviceFix): FixStart
    /** A refresh this started (or found running) has ended. */
    suspend fun ended(fix: DeviceFix): Boolean
}
