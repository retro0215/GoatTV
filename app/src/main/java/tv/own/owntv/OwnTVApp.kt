package tv.own.owntv

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowRgb565
import coil3.request.crossfade
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.logger.Level
import tv.own.owntv.di.appModule
import tv.own.owntv.di.databaseModule
import tv.own.owntv.di.dataModule
import tv.own.owntv.di.playerModule
import tv.own.owntv.core.notifications.PushNotifications

class OwnTVApp : Application(), SingletonImageLoader.Factory, androidx.work.Configuration.Provider {

    companion object {
        /** Upper bound for the image disk cache — the value it was fixed at before ST6. */
        private const val MAX_IMAGE_CACHE_BYTES = 250L * 1024 * 1024

        /** Lower bound: below this the cache thrashes and stops saving any downloads. */
        private const val MIN_IMAGE_CACHE_BYTES = 32L * 1024 * 1024
    }

    /** Application-lifetime scope for small fire-and-forget IO that must not touch the launch path. */
    private val appScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder()
            .setWorkerFactory(tv.own.owntv.core.sync.work.KoinWorkerFactory())
            .build()

    /**
     * Wrap the Application base with the selected locale and apply it to the process locale
     * defaults BEFORE the rest of the process starts. The selected tag is read synchronously from
     * the SharedPreferences-backed LocaleStore (DataStore is async and cannot be read here).
     *
     * Application wrapping is retained on a verified platform ground (see docs/internationalization.md
     * 0b): Android's ConfigurationController resets Locale.getDefault() to the device locale on every
     * system configuration change unless the Application context carries our locale. Koin singletons
     * and Workers no longer resolve strings here under v2, but java.text / java.time / String.format /
     * every Locale.getDefault() reader still depend on it.
     */
    override fun attachBaseContext(base: Context) {
        val tag = tv.own.owntv.core.i18n.LocaleStore.from(base).readBlocking()
        tv.own.owntv.core.i18n.AppLocale.applyGlobally(tag)
        super.attachBaseContext(tv.own.owntv.core.i18n.AppLocale.wrap(base, tag))
    }

    /**
     * Re-apply the selected locale after the framework's process-level reset. "System default" (`""`)
     * resolves the *new* device locale list, so a device-locale change while following system applies on
     * the next callback rather than freezing the startup locale.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val tag = tv.own.owntv.core.i18n.LocaleStore.from(this).readBlocking()
        tv.own.owntv.core.i18n.AppLocale.applyGlobally(tag)
    }

    override fun onCreate() {
        Perf.begin() // zero-point for the OwnTVPerf startup timeline (adb logcat -s OwnTVPerf)
        super.onCreate()
        // DATA-001: before anything can open the database (Koin, WorkManager, start-up jobs): a damaged database
        // or an interrupted repair keeps it closed in this process, so nothing recreates it empty.
        runCatching {
            tv.own.owntv.core.database.recovery.DatabaseRecoveryGate.initAtProcessStart(
                tv.own.owntv.core.database.recovery.DatabaseRecoveryState.forDatabase(getDatabasePath(tv.own.owntv.core.database.OwnTVDatabase.NAME)),
            )
        }
        // Media3 logs playback errors with their cause chain; route it through the credential redactor.
        tv.own.owntv.core.diagnostics.RedactingMedia3Logger.install()
        // If a redaction rule can't compile on this device's regex engine, diagnostics are withheld (never raw).
        tv.own.owntv.core.diagnostics.SensitiveText.unavailableRule?.let {
            // Raw Log on purpose: SafeLog would withhold this very line when the rules don't compile.
            android.util.Log.e("SensitiveText", "redaction rule $it does not compile here; diagnostic text is withheld")
        }
        // 4.6.6: diagnostics older builds stored (on customer devices too) can hold a CDN session token the old rules
        // missed. Re-redact them once, on a low-priority background thread a few seconds after start.
        tv.own.owntv.core.diagnostics.StoredDiagnosticsSanitizer.startOnce(this)
        // F2 (OwnTV 5.2.3 audit): on Android 7.x the API-26 libmpv may not load. Try it once now, off the main thread, so
        // the first tune is already routed to ExoPlayer there instead of crashing. Newer Android loads mpv lazily as before.
        if (android.os.Build.VERSION.SDK_INT < 26) {
            Thread({ tv.own.owntv.player.MpvRuntime.probeEarlyIfOldAndroid(android.os.Build.VERSION.SDK_INT) }, "mpv-probe").start()
        }

        // Pushwoosh initialization (flavor-isolated via source sets). Never in the isolated test APK,
        // which does not even carry the Pushwoosh/Firebase libraries.
        if (!tv.own.owntv.core.isolation.IsolatedTestBuild.active) PushNotifications.init(this)

        startKoin {
            androidLogger(if (BuildConfig.DEBUG) Level.ERROR else Level.NONE)
            androidContext(this@OwnTVApp)
            modules(appModule, databaseModule, dataModule, playerModule)
        }
        Perf.stamp("koin-started")
        // Detailed playback logging follows the setting for the WHOLE process. It used to be observed by
        // the live preview engine, which is a lazy singleton — so nothing wrote to the diagnostics log
        // until the user happened to open Live TV, and a fault during startup, a VOD open or an EPG sync
        // produced an empty report from a user who had deliberately turned logging on.
        appScope.launch {
            val settings = GlobalContext.get().get<tv.own.owntv.features.settings.data.SettingsRepository>()
            settings.detailedDiagnostics.collect { on ->
                tv.own.owntv.player.LiveDiagnosticsLog.enabled =
                    on || BuildConfig.DEBUG || BuildConfig.DIAGNOSTIC_BUILD
            }
        }
        // WP-D: keep the per-profile "Save watch history" switches where every History writer checks them.
        appScope.launch {
            GlobalContext.get().get<tv.own.owntv.features.settings.data.SettingsRepository>().historyDisabledProfiles
                .collect { tv.own.owntv.core.history.WatchHistoryPolicy.historyOff = it }
        }
        // Phase 10N: the safety net for a profile id that changed without being announced.
        appScope.launch {
            val koin = GlobalContext.get()
            koin.get<tv.own.owntv.core.profiles.ProfileTransitions>()
                .watch(koin.get<tv.own.owntv.features.settings.data.SettingsRepository>().activeProfileId, appScope)
        }
        // Hourly background check that refreshes a due TV guide even when the app is never restarted. Unique
        // work: re-registering on every launch never adds a second schedule.
        appScope.launch {
            runCatching { GlobalContext.get().get<tv.own.owntv.core.sync.work.EpgSyncScheduler>().schedulePeriodicCheck() }
        }
        // Phase 4: daily storage maintenance (expired guide rows, orphaned download files, database space). Unique
        // work: re-registering on every launch never adds a second schedule.
        appScope.launch {
            runCatching { tv.own.owntv.core.storage.StorageMaintenance.schedule(this@OwnTVApp) }
        }
        // STORAGE-006: an update APK that is now installed (the app just restarted into that version), or an
        // interrupted download, is removed at start; a pending newer one stays.
        appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { GlobalContext.get().get<tv.own.owntv.core.update.UpdateManager>().cleanUpDownloadedUpdates() }
            // UPD-004: installer sessions a killed process left behind (process start only).
            runCatching { GlobalContext.get().get<tv.own.owntv.core.update.UpdateManager>().abandonStaleInstallSessions() }
        }
        // Derived movie/series title fields (alternate-version discovery): fill rows that never had them and
        // re-parse after a rule change. Unique work, waits for any catalogue sync; nearly always a no-op.
        appScope.launch {
            runCatching { GlobalContext.get().get<tv.own.owntv.core.sync.work.CatalogSyncScheduler>().enqueueTitleBackfill() }
        }
        // Seed the one persisted playback quirk (panels whose catch-up archive needs a software
        // decoder) off the main thread. One small DataStore read, fire-and-forget: nothing on the
        // launch path waits for it, and the value is only consulted when an archive is opened.
        appScope.launch {
            val store = GlobalContext.get().get<tv.own.owntv.core.player.ArchiveDecodeStore>()
            val known = runCatching { store.hosts() }.getOrDefault(emptySet())
            tv.own.owntv.player.LiveStreamQuirks.installArchivePersistence(known) { host ->
                appScope.launch { runCatching { store.remember(host) } }
            }
        }
        // NOTE: cold start does ZERO heavy DB work. Index + ANALYZE maintenance is piggy-backed onto the
        // operation that actually changes the data — ImportFinalizer.finalize() for normal re-syncs, the
        // deferred content-index worker after a fresh import, the EpgRepository refresh after every EPG
        // sync, and the v5 migration on upgrade — never onto app launch.
        // A previous build ran `ANALYZE movies`/`ANALYZE series` (a full scan of 170k+50k rows) here at EVERY
        // cold start. On a low-end TV box's eMMC + CPU that saturated storage and the single DB connection at
        // the precise moment the Movies/Series grids need their first read — which is exactly why the grids
        // took seconds to appear. It was also redundant: content only ever changes via a sync, and every sync
        // already re-runs ANALYZE in finalize(), so the launch-time re-analyze was pure recurring tax. With it
        // off the launch path, the grids' first indexed query returns in well under a second.
    }

    /**
     * App-wide Coil loader that fetches images through the app's OkHttpClient — so posters/logos get
     * the same player-style User-Agent and connection pooling our IPTV requests use (some panels reject
     * default UAs). Crossfade smooths the grid as images stream in. The memory cache is capped well
     * below Coil's default ~25% — on a 4K TV every megabyte belongs to the video pipeline, not to
     * channel-logo bitmaps.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        // The shared client deliberately disables connection retries so catalog/EPG sync owns its retry
        // policy. That setting is harmful for CDN images, though: hosts such as image.tmdb.org publish
        // both IPv6 and IPv4, and some Android TV boxes resolve IPv6 first even when their IPv6 route is
        // unusable. OkHttp then needs retryOnConnectionFailure to try the next resolved address (the TV's
        // browser already does this fallback). Derive one long-lived client so Coil keeps the app-wide
        // proxy, DNS, UA, TLS and connection-pool configuration while regaining alternate-route fallback.
        val imageHttpClient = GlobalContext.get().get<OkHttpClient>()
            .newBuilder()
            .retryOnConnectionFailure(true)
            .build()
        return ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { imageHttpClient })) }
            .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.10).build() }
            // Explicit bounded disk cache: posters/logos survive across sessions instead of
            // re-downloading, capped so a 220k-item catalog can't eat the box's storage.
            .diskCache {
                coil3.disk.DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizeBytes(imageDiskCacheBytes())
                    .build()
            }
            // Opaque poster art doesn't need an alpha channel; RGB_565 halves bitmap memory
            // under the deliberately small memory cap.
            .allowRgb565(true)
            .crossfade(true)
            .build()
    }

    /**
     * ST6 — size the poster/logo disk cache against the storage the box actually has: 5% of free
     * space, capped at the previous fixed 250 MB and floored at 32 MB (below that the cache stops
     * being worth having). A 220k-item catalog *will* reach whatever cap it is given, so on a nearly
     * full 8 GB box the fixed number was competing with downloads and app updates for the last
     * gigabyte. One `statfs` call at Application construction, never re-evaluated at runtime — the
     * launch path stays free of directory walks.
     */
    private fun imageDiskCacheBytes(): Long {
        val free = runCatching { cacheDir.usableSpace }.getOrDefault(0L).coerceAtLeast(0L)
        return minOf(MAX_IMAGE_CACHE_BYTES, (free * 0.05).toLong()).coerceAtLeast(MIN_IMAGE_CACHE_BYTES)
    }

    /**
     * Memory-pressure airbag: when the OS warns we're a kill candidate, drop the image cache and
     * shrink the player's stream cache live instead of waiting for the low-memory killer.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // TRIM_MEMORY_RUNNING_LOW is deprecated on API 34+ but still the only signal on TV devices
        // running older Android, so keep honouring it.
        @Suppress("DEPRECATION")
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
            runCatching { GlobalContext.getOrNull()?.getOrNull<tv.own.owntv.player.OwnTVPlayer>()?.onTrimMemory() }
        }
        tv.own.owntv.core.diagnostics.MemoryWarnings.onTrimMemory(level)
        // The off-screen Guide window, only at critical / background levels (see GuideMemoryPressure).
        tv.own.owntv.features.epg.GuideMemoryPressure.onTrimMemory(level)
        // Phase 10O Stage 6B-2: an open Multiscreen lowers its background tiles' quality on a critical warning.
        runCatching { tv.own.owntv.features.multiscreen.MultiscreenMemoryPressure.onTrimMemory(level) }
    }
}
