package tv.own.owntv.core.diagnostics

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.work.WorkInfo
import androidx.work.WorkManager
import coil3.SingletonImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.sync.work.CatalogSyncScheduler
import tv.own.owntv.core.sync.work.EpgSyncScheduler
import tv.own.owntv.player.PlaybackFact
import tv.own.owntv.player.PlaybackHealth

/** Critical memory warnings Android gave this app, with their times. In memory only. */
object MemoryWarnings {
    const val WINDOW_MS = 30L * 60_000
    private val times = ArrayDeque<Long>()

    @Suppress("DEPRECATION") // the RUNNING_* levels are still what pre-14 TV devices deliver
    fun onTrimMemory(level: Int, now: Long = android.os.SystemClock.elapsedRealtime()) {
        // Only while the app is on screen: being trimmed in the background is normal and says nothing.
        if (level != ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) return
        synchronized(times) {
            times.addLast(now)
            while (times.size > 50) times.removeFirst()
        }
    }

    fun recent(now: Long = android.os.SystemClock.elapsedRealtime()): Int = synchronized(times) { times.count { now - it <= WINDOW_MS } }

    internal fun clear() = synchronized(times) { times.clear() }
}

/** The customer's last speed test, kept for the smart check for a while. In memory only. */
object LastSpeedTest {
    const val VALID_MS = 30L * 60_000
    private var at = 0L
    private var result: SpeedTestResult? = null

    @Synchronized fun set(r: SpeedTestResult, now: Long = android.os.SystemClock.elapsedRealtime()) {
        result = r
        at = now
    }

    @Synchronized fun get(now: Long = android.os.SystemClock.elapsedRealtime()): SpeedTestResult? = result?.takeIf { now - at <= VALID_MS }
}

/** The smart check's own measurements on Android. Read-only: nothing is started, changed or sent. */
class AndroidDeviceCheckSource(
    private val context: Context,
    private val activeSources: suspend () -> List<SourceEntity>,
    private val epgSources: EpgSourceStore,
    private val health: PlaybackHealth,
) : DeviceCheckSource {

    override suspend fun memory(): MemoryFact? {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val m = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        if (m.totalMem <= 0) return null
        return MemoryFact(m.availMem, m.totalMem, low = m.lowMemory, recentWarnings = MemoryWarnings.recent())
    }

    override suspend fun imageCache(): CacheFact? = withContext(Dispatchers.IO) {
        SingletonImageLoader.get(context).diskCache?.let { CacheFact(it.size, it.maxSize) }
    }

    /**
     * Android 10+ reports the signal of the network in use without any permission. Older versions need another
     * permission, which the app does not ask for: there the check says the device does not report it.
     */
    override suspend fun wifiDbm(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        // SIGNAL_STRENGTH_UNSPECIFIED is Int.MIN_VALUE; anything outside the physical range is not a measurement.
        return caps.signalStrength.takeIf { it in -120..-1 }
    }

    override suspend fun playlistSync(): SyncOutcome? = worst(activeSources().map { CatalogSyncScheduler.workName(it.id) })

    override suspend fun guideSync(): SyncOutcome? = worst(epgSources.getAll().map { EpgSyncScheduler.workName(it.id) })

    override suspend fun playback(): PlaybackFact? = health.read()

    override fun speed(): SpeedTestResult? = LastSpeedTest.get()

    private suspend fun worst(names: List<String>): SyncOutcome? {
        val states = names.mapNotNull { name ->
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(name).first().lastOrNull()?.let(::outcomeOf)
        }
        return worstOf(states)
    }

    companion object {
        fun worstOf(states: List<SyncOutcome>): SyncOutcome? = when {
            SyncOutcome.RUNNING in states -> SyncOutcome.RUNNING
            SyncOutcome.FAILED in states -> SyncOutcome.FAILED
            SyncOutcome.SUCCEEDED in states -> SyncOutcome.SUCCEEDED
            else -> null
        }

        /** A cancelled refresh (replaced by a newer one, or stopped by the customer) is not a failure. */
        private fun outcomeOf(info: WorkInfo): SyncOutcome? = when (info.state) {
            WorkInfo.State.SUCCEEDED -> SyncOutcome.SUCCEEDED
            WorkInfo.State.FAILED -> SyncOutcome.FAILED
            WorkInfo.State.CANCELLED -> null
            else -> SyncOutcome.RUNNING
        }
    }
}
