package tv.own.owntv.core.diagnostics

import tv.own.owntv.player.PlaybackFact

/**
 * Smart Device Diagnostics (Ask AI expansion, Phase 3): one reading of this device, made when the customer asks for it.
 * It stays on the device: nothing here is sent to the assistant or anyone else. Every measurement either has a value or
 * says why it has none ([WhyNot]); a missing one is never guessed and never leads to a recommendation.
 */
sealed interface Measured<out T> {
    data class Value<T>(val value: T) : Measured<T>
    data class Unavailable(val why: WhyNot) : Measured<Nothing>
}

val <T> Measured<T>.orNull: T? get() = (this as? Measured.Value<T>)?.value

enum class WhyNot {
    /** Nothing has been played since the app started. */
    NOTHING_PLAYED,
    /** This device (or its Android version) or the player does not report it. */
    NOT_REPORTED,
    /** Only a Wi-Fi connection has it. */
    NOT_ON_WIFI,
    /** The customer has not run it (the speed test). */
    NOT_RUN,
    /** It was tried and did not answer in time or failed. */
    CHECK_FAILED,
}

/** [low]: Android itself says memory is short. [recentWarnings]: critical memory warnings to the app in the last 30 minutes. */
data class MemoryFact(val availableBytes: Long, val totalBytes: Long, val low: Boolean, val recentWarnings: Int)

data class CacheFact(val usedBytes: Long, val maxBytes: Long)

/** How the last refresh of the playlists ended, as far as Android still remembers it. */
enum class SyncOutcome { RUNNING, SUCCEEDED, FAILED }

data class DeviceCheck(
    val app: AppFact,
    val device: Measured<DeviceFact>,
    val memory: Measured<MemoryFact>,
    val imageCache: Measured<CacheFact>,
    val internet: Measured<InternetFact>,
    /** Signal strength in dBm (−30 excellent … −90 unusable). */
    val wifiDbm: Measured<Int>,
    val speed: Measured<SpeedTestResult>,
    val service: Measured<ServiceFact>,
    val playlist: Measured<PlaylistFact>,
    val playlistSync: Measured<SyncOutcome>,
    val guide: Measured<EpgFact>,
    val guideSync: Measured<SyncOutcome>,
    val player: Measured<PlayerFact>,
    val playback: Measured<PlaybackFact>,
)

/** What a check found, most important first. Each one follows from values that were measured, never from a missing one. */
enum class CheckFinding {
    NO_INTERNET,
    ACCOUNT_REJECTED,
    SERVICE_UNREACHABLE,
    NO_PLAYLIST,
    PLAYBACK_REFUSED,
    PLAYBACK_AUDIO_FAILED,
    PLAYBACK_VIDEO_FAILED,
    PLAYBACK_FAILED,
    WIFI_WEAK,
    CONNECTION_SLOW,
    /** Loading stops or reconnects, and the connection itself measured fine. */
    UNSTABLE_STREAM,
    /** Loading stops or reconnects, and not enough of the connection was measured to say why. */
    UNSTABLE_CAUSE_UNKNOWN,
    PICTURE_DROPS,
    MEMORY_LOW,
    STORAGE_LOW,
    PLAYLIST_EMPTY,
    PLAYLIST_REFRESH_FAILED,
    GUIDE_MISSING,
    GUIDE_EMPTY,
    GUIDE_REFRESH_FAILED,
    GUIDE_OLD,
}

object DeviceCheckRules {
    /** At or below this the picture commonly stops to load; Android draws one bar or none. */
    const val WEAK_WIFI_DBM = -75
    const val FAIR_WIFI_DBM = -67
    const val UNSTABLE_REBUFFERS = 3
    const val UNSTABLE_RECONNECTS = 2
    const val MIN_DROPPED = 100L
    /** Share of the frames that should have been shown. */
    const val DROPPED_SHARE = 0.05
    /** A viewing that ended longer ago than this says nothing about now. */
    const val PLAYBACK_STILL_RELEVANT_MS = 30L * 60_000

    private val REFUSED = setOf(
        tv.own.owntv.player.PlayerFailureReason.HTTP_401, tv.own.owntv.player.PlayerFailureReason.HTTP_403,
        tv.own.owntv.player.PlayerFailureReason.HTTP_509, tv.own.owntv.player.PlayerFailureReason.PORTAL_AUTH,
        tv.own.owntv.player.PlayerFailureReason.ONE_SESSION_PROVIDER,
    )
    private val VIDEO = setOf(
        tv.own.owntv.player.PlayerFailureReason.DECODER_BUSY, tv.own.owntv.player.PlayerFailureReason.DECODER_TRANSIENT,
        tv.own.owntv.player.PlayerFailureReason.UNSUPPORTED_VIDEO, tv.own.owntv.player.PlayerFailureReason.DECODER_MEMORY,
        tv.own.owntv.player.PlayerFailureReason.FORMAT,
    )

    fun findings(c: DeviceCheck): List<CheckFinding> = buildList {
        val net = c.internet.orNull
        if (net?.reachable == false) add(CheckFinding.NO_INTERNET)
        when (c.service.orNull) {
            is ServiceFact.Rejected -> add(CheckFinding.ACCOUNT_REJECTED)
            // Without internet the service cannot answer either: that is the same problem, not a second one.
            is ServiceFact.Unreachable -> if (net?.reachable == true) add(CheckFinding.SERVICE_UNREACHABLE)
            ServiceFact.NoSource -> add(CheckFinding.NO_PLAYLIST)
            else -> Unit
        }
        val wifiWeak = c.wifiDbm.orNull?.let { it <= WEAK_WIFI_DBM } == true
        val slow = c.speed.orNull?.rating == SpeedRating.POOR ||
            net?.latencyMs?.let { it > DiagnosticEvaluator.SLOW_LATENCY_MS } == true
        val p = c.playback.orNull?.takeIf { (it.endedAgoMs ?: 0L) <= PLAYBACK_STILL_RELEVANT_MS }
        if (p?.failed == true) {
            add(
                when (p.failure) {
                    in REFUSED -> CheckFinding.PLAYBACK_REFUSED
                    tv.own.owntv.player.PlayerFailureReason.AUDIO -> CheckFinding.PLAYBACK_AUDIO_FAILED
                    in VIDEO -> CheckFinding.PLAYBACK_VIDEO_FAILED
                    else -> CheckFinding.PLAYBACK_FAILED
                },
            )
        }
        if (wifiWeak) add(CheckFinding.WIFI_WEAK)
        if (slow) add(CheckFinding.CONNECTION_SLOW)
        if (p != null && unstable(p) && net?.reachable != false && !wifiWeak && !slow) {
            add(if (connectionMeasuredFine(c)) CheckFinding.UNSTABLE_STREAM else CheckFinding.UNSTABLE_CAUSE_UNKNOWN)
        }
        if (p != null && dropsPicture(p)) add(CheckFinding.PICTURE_DROPS)
        c.memory.orNull?.let { if (it.low || it.recentWarnings > 0) add(CheckFinding.MEMORY_LOW) }
        c.device.orNull?.let { if (DiagnosticEvaluator.isLowStorage(it)) add(CheckFinding.STORAGE_LOW) }
        val list = c.playlist.orNull
        if (list?.hasSource == true) {
            if (list.total == 0) add(CheckFinding.PLAYLIST_EMPTY)
            else if (c.playlistSync.orNull == SyncOutcome.FAILED) add(CheckFinding.PLAYLIST_REFRESH_FAILED)
            val g = c.guide.orNull
            if (g != null && c.guideSync.orNull != SyncOutcome.RUNNING) {
                when {
                    g.sourceCount == 0 -> if (list.liveEnabled) add(CheckFinding.GUIDE_MISSING)
                    g.programmes == 0 -> add(CheckFinding.GUIDE_EMPTY)
                    g.lastSyncFailed -> add(CheckFinding.GUIDE_REFRESH_FAILED)
                    DiagnosticEvaluator.isEpgStale(g) -> add(CheckFinding.GUIDE_OLD)
                }
            }
        }
    }

    fun unstable(p: PlaybackFact): Boolean =
        p.recentRebuffers >= UNSTABLE_REBUFFERS || p.recentReconnects >= UNSTABLE_RECONNECTS

    /** More than one frame in twenty, over a viewing long enough to tell. Needs the stream's frame rate. */
    fun dropsPicture(p: PlaybackFact): Boolean {
        val dropped = p.droppedFrames ?: return false
        val fps = p.readout?.video?.fps?.takeIf { it > 0 } ?: return false
        val expected = fps * p.playedMs / 1000.0
        return dropped >= MIN_DROPPED && expected > 0 && dropped / expected >= DROPPED_SHARE
    }

    /** Internet answers quickly, a speed test was run and was not poor, and Wi-Fi (if that is the connection) is strong enough. */
    private fun connectionMeasuredFine(c: DeviceCheck): Boolean {
        val net = c.internet.orNull ?: return false
        val wifiOk = when (net.transport) {
            NetworkTransport.WIFI -> c.wifiDbm.orNull?.let { it > WEAK_WIFI_DBM } ?: false
            NetworkTransport.ETHERNET -> true
            else -> false
        }
        return net.reachable && net.latencyMs != null && wifiOk && c.speed.orNull != null
    }
}
