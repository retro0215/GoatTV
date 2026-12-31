package tv.own.owntv.core.startup

import android.os.SystemClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.Koin

/**
 * ANR-001: builds the singleton graph behind the first screen (the shell and the profile gate) off the main thread,
 * while the startup window is already drawn and focused.
 *
 * Before this, the first composition resolved `ShellViewModel` on the main thread, and with it OkHttp (certificate
 * parsing, KeyStore, TrustManagerFactory, SSLContext), the source repository, the sync managers with their parsers, the
 * EPG stores and more: seconds of main-thread work on a low-end TV before any window could take input.
 *
 * Only plain singletons are resolved here. Every one was checked for main-thread affinity (no Looper, Handler, main
 * dispatcher use, lifecycle observer or receiver registration in its construction). Playback engines need the main
 * looper and are never resolved here; ViewModels stay with `koinViewModel()` on the main thread.
 *
 * Koin creates a single under a lock, so a main-thread `get` that arrives while a target is being built waits for the
 * same instance: no duplicates, and never more main-thread work than without this.
 *
 * [ready] becomes true after the last target, after a failure (a failed constructor has released its lock, so the
 * first screen retries it on the main thread as before), or on cancellation. Past [ceilingMs] the slow start is
 * reported but the startup window stays: a constructor still running on the worker holds Koin's lock for its
 * definition, and handing the first screen over then would make the main thread wait on that same lock, which is the
 * ANR this replaces. The window keeps drawing and taking input meanwhile. The recovery decision is made before this
 * runs and nothing here can change it; no profile or catalog content is read.
 */
class StartupWarmup(
    private val targets: List<Target>,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ceilingMs: Long = CEILING_MS,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    class Target(val name: String, val resolve: () -> Any?)

    data class Report(val resolved: Int, val failed: List<String>, val elapsedMs: Long, val timedOut: Boolean)

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** No warm-up for this start (a recovery screen is the destination): anything waiting for [ready] goes ahead. */
    fun markReady() { _ready.value = true; StartupGate.warmupFinished() }

    /**
     * Resolves every target once, in order, on [dispatcher]. Call once per Activity instance.
     *
     * The resolution runs as its own job. Past the ceiling [onSlow] is called once and the wait continues: the job is
     * never abandoned while a constructor may still hold a lock the main thread would need.
     */
    suspend fun run(onSlow: () -> Unit = {}): Report {
        val start = nowMs()
        val resolved = java.util.concurrent.atomic.AtomicInteger()
        val failed = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            val job = CoroutineScope(dispatcher + SupervisorJob()).async {
                for (t in targets) {
                    ensureActive()
                    if (runCatching { t.resolve() }.isSuccess) resolved.incrementAndGet() else failed += t.name
                }
            }
            val finished = withTimeoutOrNull(ceilingMs) { job.await(); true }
            if (finished == null) {
                onSlow()
                runCatching { job.await() } // the window stays responsive; the main thread never waits on the worker's lock
            }
            return Report(resolved.get(), failed.toList(), nowMs() - start, timedOut = finished == null)
        } finally {
            _ready.value = true
            StartupGate.warmupFinished() // PERF-STARTUP-WORKER: workers held for the warm-up go ahead
        }
    }

    companion object {
        /** After this long the warm-up is logged as slow; the startup window (with its spinner) keeps waiting for it. */
        const val CEILING_MS = 10_000L

        /**
         * The constructor dependencies of `ShellViewModel` and `ProfilesViewModel` (and so, transitively, the graph they
         * pull in). The order puts the costly network and repository graph first.
         */
        /** A target named after its class (a log label, never shown to anyone). */
        private inline fun <reified T : Any> Koin.target(): Target = Target(T::class.java.simpleName) { get<T>() }

        fun shellGraph(koin: Koin): List<Target> = listOf(
            koin.target<tv.own.owntv.features.settings.data.SettingsRepository>(),
            koin.target<tv.own.owntv.core.repository.SourceRepository>(),
            koin.target<tv.own.owntv.core.sync.ImportFinalizer>(),
            koin.target<tv.own.owntv.core.launcher.LauncherIntegrationRepository>(),
            koin.target<tv.own.owntv.core.epg.EpgMigration>(),
            koin.target<tv.own.owntv.core.epg.EpgSourceStore>(),
            koin.target<tv.own.owntv.core.sync.work.EpgAutoRefreshCheck>(),
            koin.target<tv.own.owntv.core.sync.work.CatalogSyncScheduler>(),
            koin.target<tv.own.owntv.core.sync.work.EpgSyncScheduler>(),
            koin.target<tv.own.owntv.core.weather.WeatherRepository>(),
            koin.target<tv.own.owntv.core.network.ConnectivityObserver>(),
            koin.target<tv.own.owntv.core.database.dao.ProfileDao>(),
            koin.target<tv.own.owntv.core.database.dao.SourceDao>(),
            koin.target<tv.own.owntv.core.database.dao.EpgDao>(),
            koin.target<tv.own.owntv.core.database.dao.ChannelDao>(),
            koin.target<tv.own.owntv.core.database.dao.MovieDao>(),
            koin.target<tv.own.owntv.core.database.dao.SeriesDao>(),
            koin.target<tv.own.owntv.core.subtitles.OpenSubtitlesAccountManager>(),
            koin.target<tv.own.owntv.core.util.PinAttemptLimiter>(),
            koin.target<tv.own.owntv.core.content.ProfileManagementGuard>(),
            koin.target<tv.own.owntv.core.download.DownloadFileCleanup>(),
            koin.target<tv.own.owntv.core.profiles.ProfileTransitions>(),
            koin.target<tv.own.owntv.core.player.SeriesAudioPrefsStore>(),
        )
    }
}
