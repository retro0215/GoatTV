package tv.own.owntv.core.diagnostics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import tv.own.owntv.player.PlaybackFact

/** What the smart check reads besides the Diagnostic Center's own probes. Null = this device does not report it. */
interface DeviceCheckSource {
    suspend fun memory(): MemoryFact?
    suspend fun imageCache(): CacheFact?
    suspend fun wifiDbm(): Int?
    suspend fun playlistSync(): SyncOutcome?
    suspend fun guideSync(): SyncOutcome?
    suspend fun playback(): PlaybackFact?
    /** The last speed test the customer ran since the app started; never started from here. */
    fun speed(): SpeedTestResult?
}

/**
 * Runs the smart check: the Diagnostic Center's read-only probes and the measurements of [DeviceCheckSource], each under
 * its own limit so one that hangs is reported as failed and never holds up the rest. The two that use the network
 * (internet, then the service) run one after the other; the local ones run beside them. Changes nothing on the device.
 */
class DeviceCheckRunner(
    private val app: AppFact,
    private val probes: DiagnosticProbes,
    private val source: DeviceCheckSource,
    private val localLimitMs: Long = LOCAL_LIMIT_MS,
    private val internetLimitMs: Long = INTERNET_LIMIT_MS,
    private val serviceLimitMs: Long = SERVICE_LIMIT_MS,
) {
    suspend fun run(): DeviceCheck = coroutineScope {
        val playback = async { read(localLimitMs, WhyNot.NOTHING_PLAYED) { source.playback() } }
        val device = async { read(localLimitMs) { probes.device() } }
        val memory = async { read(localLimitMs) { source.memory() } }
        val cache = async { read(localLimitMs) { source.imageCache() } }
        val playlist = async { read(localLimitMs) { probes.playlist() } }
        val playlistSync = async { read(localLimitMs) { source.playlistSync() } }
        val guide = async { read(localLimitMs) { probes.epg() } }
        val guideSync = async { read(localLimitMs) { source.guideSync() } }
        val player = async { read(localLimitMs) { probes.player() } }
        val internet = read(internetLimitMs) { probes.internet() }
        val wifi = when (internet.orNull?.transport) {
            null, NetworkTransport.WIFI -> read(localLimitMs) { source.wifiDbm() }
            else -> Measured.Unavailable(WhyNot.NOT_ON_WIFI)
        }
        // No internet: the service is not blamed for not answering.
        val service = if (internet.orNull?.reachable == false) Measured.Unavailable(WhyNot.CHECK_FAILED)
        else read(serviceLimitMs) { probes.service() }
        DeviceCheck(
            app = app,
            device = device.await(),
            memory = memory.await(),
            imageCache = cache.await(),
            internet = internet,
            wifiDbm = wifi,
            speed = source.speed()?.let { Measured.Value(it) } ?: Measured.Unavailable(WhyNot.NOT_RUN),
            service = service,
            playlist = playlist.await(),
            playlistSync = playlistSync.await(),
            guide = guide.await(),
            guideSync = guideSync.await(),
            player = player.await(),
            playback = playback.await(),
        )
    }

    private suspend fun <T : Any> read(limitMs: Long, none: WhyNot = WhyNot.NOT_REPORTED, probe: suspend () -> T?): Measured<T> = try {
        withTimeout(limitMs) { probe() }?.let { Measured.Value(it) } ?: Measured.Unavailable(none)
    } catch (e: TimeoutCancellationException) {
        Measured.Unavailable(WhyNot.CHECK_FAILED)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Measured.Unavailable(WhyNot.CHECK_FAILED)
    }

    companion object {
        const val LOCAL_LIMIT_MS = 6_000L
        const val INTERNET_LIMIT_MS = 12_000L
        const val SERVICE_LIMIT_MS = 15_000L
        /** The longest a whole check can take (internet, Wi-Fi, then the service), with a little room. */
        const val TOTAL_LIMIT_MS = INTERNET_LIMIT_MS + LOCAL_LIMIT_MS + SERVICE_LIMIT_MS + 2_000L
    }
}
