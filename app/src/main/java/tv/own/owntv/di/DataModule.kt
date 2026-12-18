package tv.own.owntv.di

import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.backup.UserDataResolver
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.download.DownloadEngine
import tv.own.owntv.core.download.DownloadFailureReasons
import tv.own.owntv.core.download.FileDownloadSpace
import tv.own.owntv.core.download.DownloadManager
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.M3uParser
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.launcher.LauncherLaunchResolver
import tv.own.owntv.core.launcher.LauncherRecommendationPlanner
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.repository.SeriesRepository
import tv.own.owntv.core.repository.SourceRepository
import tv.own.owntv.core.tv.TvHomeRepository
import tv.own.owntv.core.update.UpdateManager
import tv.own.owntv.core.sync.SyncManager
import tv.own.owntv.core.sync.work.CatalogSyncScheduler
import tv.own.owntv.core.sync.work.EpgSyncScheduler
import tv.own.owntv.core.weather.WeatherRepository
import tv.own.owntv.features.sports.live.asSportsApi
import java.util.concurrent.TimeUnit

/** Networking, parsers, sync engine, and repositories (Phase 5). */
val dataModule = module {
    // Live snapshot of the global proxy. Backs OkHttp's ProxySelector/Authenticator AND mpv's http-proxy,
    // so the proxy can be toggled at runtime without rebuilding the singleton OkHttpClient below.
    single { tv.own.owntv.core.network.ProxyConfigHolder(get<tv.own.owntv.features.settings.data.SettingsRepository>().proxyConfig) }
    // Live snapshot of the global custom DNS (plain UDP or DoH). Same pattern as proxy — reads the
    // live DataStore snapshot so DNS can be toggled without rebuilding the OkHttpClient singleton.
    single { tv.own.owntv.core.network.DnsConfigHolder(get<tv.own.owntv.features.settings.data.SettingsRepository>().dnsConfig) }
    single {
        val proxyHolder = get<tv.own.owntv.core.network.ProxyConfigHolder>()
        val dnsHolder = get<tv.own.owntv.core.network.DnsConfigHolder>()
        val trust = tv.own.owntv.core.network.ExtraTrustAnchors(
            androidContext().resources.openRawResource(tv.own.owntv.R.raw.isrg_extra_roots),
        )
        OkHttpClient.Builder()
            // Platform trust plus the Let's Encrypt roots older/current devices lack (upstream
            // OwnTV_Core 0b9f64bb). Clients derived with newBuilder() — streaming/ExoPlayer, Coil,
            // Sports, Diagnostic Center, updates — inherit it. mpv's own TLS is not affected.
            .sslSocketFactory(trust.sslSocketFactory, trust.trustManager)
            .connectTimeout(15, TimeUnit.SECONDS)  // fast fail on dead host
            .readTimeout(20, TimeUnit.SECONDS)    // detect mid-sync disconnect quickly
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)       // let SyncManager handle retries, not OkHttp
            // Global proxy (Approach 1): a ProxySelector/Authenticator that read the live snapshot, so
            // enabling/disabling the proxy takes effect immediately. Proxy off = DIRECT = exact prior
            // behavior. Credentials are never logged.
            .proxySelector(proxyHolder.proxySelector)
            .proxyAuthenticator(proxyHolder.proxyAuthenticator)
            // Global custom DNS: a Dns that reads the live snapshot so the DNS server can be changed
            // at runtime without rebuilding this singleton client. Off = system DNS = exact prior behavior.
            .dns(dnsHolder.dns)
            // Force HTTP/1.1. Several IPTV panels / EPG hosts (and their CDNs) have flaky HTTP/2 stacks
            // that send RST_STREAM(PROTOCOL_ERROR) on large/slow responses — e.g. big EPG XML downloads
            // (#17) — which OkHttp surfaces as "stream was reset: PROTOCOL_ERROR". HTTP/1.1 sidesteps it
            // with no real downside for our mostly-single-stream downloads.
            .protocols(listOf(Protocol.HTTP_1_1))
            // Default a player-style UA for any request that didn't set one (e.g. Coil image loads),
            // since some IPTV panels reject the stock OkHttp UA. Per-source UAs still override this.
            .addInterceptor { chain ->
                val req = chain.request()
                val out = if (req.header("User-Agent").isNullOrBlank()) {
                    req.newBuilder().header("User-Agent", HttpClient.DEFAULT_USER_AGENT).build()
                } else {
                    req
                }
                chain.proceed(out)
            }
            .build()
    }
    // The playback engines' client: same proxy/DNS/UA/protocol configuration as the singleton above,
    // but its own connection pool, so a live stop can evict *stream* sockets without dropping keep-alive
    // for EPG, panel API, metadata and image traffic (F28).
    single { tv.own.owntv.core.network.StreamingHttpClient(get()) }
    single { HttpClient(get()) }
    single { ConnectivityObserver(androidContext()) }
    single { CustomizationStore(androidContext()) }
    single { tv.own.owntv.core.epg.EpgSourceStore(androidContext()) }
    single { tv.own.owntv.core.player.ForceMpvStore(androidContext()) }
    single { tv.own.owntv.core.player.ArchiveDecodeStore(androidContext()) }
    single { tv.own.owntv.features.multiscreen.MultiscreenStore() }
    // Per-item zoom/volume the player remembers (playbackPrefsDao, settings).
    single { tv.own.owntv.core.player.PlaybackPrefsStore(get(), get()) }
    single { tv.own.owntv.core.player.ExternalPlayerLauncher(androidContext()) }
    // Settings → Video Tutorials: public catalog RPC on the shared client + a small per-brand offline cache.
    single { tv.own.owntv.features.tutorials.VideoTutorialsApi(get()) }
    single {
        tv.own.owntv.features.tutorials.VideoTutorialsRepository(
            get<tv.own.owntv.features.tutorials.VideoTutorialsApi>(),
            tv.own.owntv.features.tutorials.SharedPrefsVideoTutorialsCacheStore(androidContext()),
        )
    }
    // store, sourceDao, epgRepository
    single { tv.own.owntv.core.epg.EpgMigration(get(), get(), get()) }
    single { M3uParser() }
    single { XtreamClient(get()) }
    // Stalker portal (plan Phase A/B): protocol client on the shared OkHttpClient + in-memory sessions.
    single { tv.own.owntv.core.stalker.StalkerClient(get()) }
    single { tv.own.owntv.core.stalker.StalkerAuthManager(get()) }
    single { tv.own.owntv.core.stalker.StreamUrlResolver(get(), get()) }
    // TMDB metadata enrichment (plan §4): one provider, three tiers resolved from SettingsRepository.
    // Opaque per-install id sent to the default Worker only, so one abusive install can be capped
    // without blocking the IP address a whole household/carrier NAT shares.
    single { tv.own.owntv.core.metadata.OwnTVClientId(androidContext()) }
    // Per-install allowance for the shared default Worker (40/min, 150/hr, 400/day). Own key and
    // self-hosted server are never metered.
    single { tv.own.owntv.core.metadata.MetadataBudget(androidContext()) }
    single<tv.own.owntv.core.metadata.MetadataProvider> {
        tv.own.owntv.core.metadata.TmdbProvider(get(), get(), get(), get())
    }
    // provider, metadataDao, settings, overrideStore — the on-demand resolve + cache orchestrator (plan §7, §11.2 U5b).
    single { tv.own.owntv.core.metadata.MetadataRepository(get(), get(), get(), get(), get()) }
    // Gates the TMDB Trending download to once every 5–8 days per playlist and holds the shared
    // candidate list; deliberately DataStore, not Room (derived state, no migration, no backup).
    single { tv.own.owntv.core.trending.TrendingScheduleStore(androidContext()) }
    single { tv.own.owntv.core.trending.TrendingRepository(get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    // GoatTV Sports Live (Phase C1): public read-only DigitalOcean Sports API + app-scoped in-memory
    // slate cache (survives navigation; last-known-good kept through failures). Event requests carry the
    // build's ?brand= (GoatTV: goat) so events include matched channels[]; the channel resolver verifies
    // every one against the user's ACTIVE Xtream source before it can be shown or played.
    single { tv.own.owntv.features.sports.live.SportsApiClient(get(), baseUrl = tv.own.owntv.BuildConfig.SPORTS_API_BASE_URL) }
    // Device-side Sports layer (scores / status / schedules for this device's own display): built into all four
    // brands; it runs only while the backend grants this brand the device feed (SportsFeedFlags, fails closed).
    single {
        val client = get<tv.own.owntv.features.sports.live.SportsApiClient>()
        tv.own.owntv.features.sports.live.SportsLiveStore(
            tv.own.owntv.features.sports.live.SportsFeedWiring.api(client.asSportsApi(), get(), androidContext(), client::channelMatch, client::teams),
            fastRefresh = tv.own.owntv.features.sports.live.SportsFeedWiring::fastRefresh,
            onDeviceApplied = tv.own.owntv.features.sports.live.SportsTiming::applied,
            renewWithinMs = tv.own.owntv.features.sports.live.SportsFeedWiring::grantRenewMs,
            // 4.6.6 perf: overlay / pairing / discovery / merge never run on the main thread.
            work = kotlinx.coroutines.Dispatchers.Default,
        )
    }
    // 4.6.7 Sports background initialization: the one driver of Sports loading (the Sports screen while visible, and the
    // first fill in the background from the main screen; it waits while any video plays).
    single {
        tv.own.owntv.features.sports.live.SportsLoader(
            store = get(),
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate),
            isOnline = get<tv.own.owntv.core.network.ConnectivityObserver>().isOnline,
            playbackActive = tv.own.owntv.player.PlaybackActivity::activeNow,
        )
    }
    // Wrong-PIN cooldowns for every PIN lock, kept across restarts (BUG-043).
    single { tv.own.owntv.core.util.PinAttemptLimiter(tv.own.owntv.core.util.SharedPrefsPinAttemptStore(androidContext())) }
    // Who may change profiles (Settings → Profiles, onboarding from the gate, restore) — BUG-046.
    single {
        tv.own.owntv.core.content.ProfileManagementGuard(
            get(), get<tv.own.owntv.features.settings.data.SettingsRepository>().activeProfileId, get(),
        )
    }
    // Live TV's channel rules for the active profile, shared by Sports and Rooms (BUG-025 / ROOMS-008).
    single { tv.own.owntv.core.content.LiveChannelAccessReader(get(), get(), get(), get(), get()) }
    single {
        tv.own.owntv.features.sports.live.SportsChannelResolver(
            tv.own.owntv.features.sports.live.RoomSportsChannelLookup(get(), get(), get(), get()),
        )
    }
    // Game Center preview: real detail from the Sports API (GET /sports/events/{id}/game-center). A
    // factory so a debug build's fixture-mode switch applies the next time Sports opens; release never
    // has fixtures.
    factory {
        tv.own.owntv.features.sports.live.SportsGameCenterConfig.create(
            resolver = get(),
            // GoatTV Test under the device-feed grant adds its own ESPN summary of the opened game (customers: unchanged).
            production = tv.own.owntv.features.sports.live.SportsFeedWiring.gameCenter(
                tv.own.owntv.features.sports.live.GameCenterApiSource(get<tv.own.owntv.features.sports.live.SportsApiClient>()),
                get(),
            ),
        )
    }
    // Per-content TMDB name overrides (plan §11.2 U5b): DataStore side-store, no Room schema change.
    single { tv.own.owntv.core.metadata.MetadataOverrideStore(androidContext()) }
    // OpenSubtitles (subtitle plan Phase 1): Worker-proxied REST client + Keystore-sealed
    // per-profile sessions + the sign-in/out orchestrator with one-shot silent re-login.
    single { tv.own.owntv.core.subtitles.OpenSubtitlesClient(get(), get(), get()) }
    single { tv.own.owntv.core.subtitles.OpenSubtitlesAuthStore(androidContext()) }
    single { tv.own.owntv.core.subtitles.OpenSubtitlesAccountManager(get(), get()) }
    // context, client, accountManager, okHttpClient, subtitleDao — search/download/cache orchestration
    single { tv.own.owntv.core.subtitles.SubtitleRepository(androidContext(), get(), get(), get(), get()) }
    // repository, accountManager, settings, player — bridges the playing item to the OpenSubtitles search
    single { tv.own.owntv.core.subtitles.SubtitleController(get(), get(), get(), get()) }
    single { WeatherRepository(get(), get()) }
    single { BulkInsertHelper(get()) }
    single { tv.own.owntv.core.channelcatalog.ChannelCatalogRepository(androidContext(), get(), get(), get()) }
    single {
        tv.own.owntv.core.sync.ImportFinalizer(
            channelDao = get(),
            movieDao = get(),
            seriesDao = get(),
            db = get(),
            bulkInsertHelper = get(),
            metadataDao = get(),
            channelCatalogRepository = get(),
        )
    }
    // context, channelDao, movieDao, seriesDao, profileDao, favoriteDao, historyDao, progressDao,
    // contentOrderDao, customCategoryDao, seriesSortOrderDao, db
    single { UserDataResolver(androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    // sourceDao, syncManager, userDataResolver, channelDao, movieDao, seriesDao, categoryDao, reminderRelinker
    single { SourceRepository(get(), get(), get(), get(), get(), get(), get(), get(), seriesAudio = get()) }
    // Series audio memory: the remembered audio language per profile, playlist and series (its own DataStore file).
    single { tv.own.owntv.core.player.SeriesAudioPrefsStore(androidContext()) }
    single {
        tv.own.owntv.core.sync.work.ReminderRelinker(
            get(), get(), tv.own.owntv.core.sync.work.WorkManagerReminderJobs(androidContext()),
        )
    }
    // BUG-041 / COMPAT-002: what a reminder moment does, for both the WorkManager job and the exact alarm.
    single {
        val notifier = get<tv.own.owntv.core.notification.ReminderNotifier>()
        val reminders = get<tv.own.owntv.core.sync.work.ProgramReminders>()
        tv.own.owntv.core.sync.work.ReminderFiring(
            reminderDao = get(),
            notify = notifier::notify,
            belongsToActiveProfile = reminders::belongsToActiveProfile,
            deliverTune = tv.own.owntv.core.notification.ReminderEventBus::emitAutotune,
        )
    }
    single {
        tv.own.owntv.core.sync.work.ProgramReminders(
            reminderDao = get(),
            channelDao = get(),
            sourceDao = get(),
            relinker = get(),
            jobs = tv.own.owntv.core.sync.work.WorkManagerReminderJobs(androidContext()),
            activeProfileId = get<tv.own.owntv.features.settings.data.SettingsRepository>().activeProfileId,
            channelAccess = get<tv.own.owntv.core.content.LiveChannelAccessReader>().let { reader -> { reader.current() } },
            // BUG-027: the first reminder a profile sets asks for the notification permission (Android 13+).
            onReminderSet = tv.own.owntv.core.notification.NotificationPermissionRequests::requestIfNeeded,
        )
    }
    single {
        SyncManager(
            context = androidContext(),
            sourceDao = get(),
            categoryDao = get(),
            channelDao = get(),
            movieDao = get(),
            seriesDao = get(),
            xtream = get(),
            m3u = get(),
            http = get(),
            bulkInsertHelper = get(),
            stalkerClient = get(),
            stalkerAuth = get(),
            activityTracker = get(),
            customize = get(),
            settings = get(),
            db = get(),
        )
    }
    // App-wide "sync running" signal for the shell status pill (every sync funnels through SyncManager).
    single { tv.own.owntv.core.sync.SyncActivityTracker() }
    // Same idea for EPG: EpgSyncWorker reports started/progress/finished here so the pill also reflects
    // guide/EPG downloads (manual resync from Settings, auto startup refresh, …).
    single { tv.own.owntv.core.sync.EpgActivityTracker() }
    single { tv.own.owntv.core.sync.TrendingActivityTracker() }
    // epgDao, httpClient, xtreamClient, channelDao, customize, settings, context, db, bulkInsertHelper
    single {
        EpgRepository(
            epgDao = get(),
            http = get(),
            xtream = get(),
            channelDao = get(),
            customize = get(),
            settings = get(),
            context = androidContext(),
            db = get(),
            bulkInsertHelper = get(),
        )
    }
    // seriesDao, providerMetadataDao, sourceDao, xtreamClient, userDataResolver, stalkerClient, stalkerAuthManager
    single { SeriesRepository(get(), get(), get(), get(), get(), get(), get()) }
    // Alternate-version discovery (4.6.1 stage 1): movieDao, seriesDao, sourceDao, settings, customize, profileDao
    single { tv.own.owntv.core.catalog.versions.VersionRepository(get(), get(), get(), get(), get(), get()) }
    single { tv.own.owntv.core.catalog.versions.catalogTitleBackfill(get(), get(), get(), get()) }
    single { tv.own.owntv.core.player.DeviceVideoCapabilities(androidContext()) }
    single { tv.own.owntv.core.repository.MovieRepository(get(), get(), get(), get()) }
    // Default sort (Movies & Series): the dated-title reads behind Customize's sort pill.
    single { tv.own.owntv.core.catalog.VodDatedContent(get(), get()) }
    // sourceDao, movieDao, seriesDao, progressDao
    single {
        val settings: tv.own.owntv.features.settings.data.SettingsRepository = get()
        // BUG-036: + the series each profile removed from its history
        LauncherRecommendationPlanner(get(), get(), get(), get(), get(), get(), get(), removedSeries = settings::watchNextRemovedSeries)
    }
    // sourceDao, channelDao, movieDao, seriesDao, progressDao
    single { LauncherLaunchResolver(get(), get(), get(), get(), get(), get(), get(), get()) }
    // context, sourceDao, channelDao, movieDao, seriesDao, progressDao, tvProviderProgramDao, customize, settings, localeStore
    single { TvHomeRepository(androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    // planner, resolver, tvHomeRepository
    single { LauncherIntegrationRepository(get(), get(), get()) }
    // downloadDao, okHttpClient, sourceDao, movieDao, seriesDao, streamUrlResolver
    // (the last four are D-3: Stalker downloads resolve the stored cmd at download-start time)
    single {
        // BUG-044: + the volume's free space and the persisted "not enough storage" reasons
        DownloadEngine(get(), get(), get(), get(), get(), get(), FileDownloadSpace, DownloadFailureReasons.Persistent(androidContext()))
    }
    // context, downloadDao, settings, engine
    single { DownloadManager(androidContext(), get(), get(), get()) }
    // Phase 4: daily storage maintenance (expired guide rows, orphaned downloads, WAL checkpoint, thresholded VACUUM).
    single {
        val repo = get<EpgRepository>()
        val database = get<tv.own.owntv.core.database.OwnTVDatabase>()
        val dbFile = androidContext().getDatabasePath(tv.own.owntv.core.database.OwnTVDatabase.NAME)
        tv.own.owntv.core.storage.StorageMaintenance(
            epg = object : tv.own.owntv.core.storage.StorageMaintenance.Epg {
                override suspend fun <T : Any> whenNoImport(block: suspend () -> T): T? = repo.maintainWhenIdle(block)
                override suspend fun pruneExpired(now: Long): Int = repo.pruneExpired(now)
            },
            downloads = get(),
            database = tv.own.owntv.core.storage.DatabaseMaintenance(tv.own.owntv.core.storage.SupportSql { database.openHelper.writableDatabase }),
            playerOpen = { get<tv.own.owntv.player.PlaybackSession>().isPlayerOpen },
            walFile = { java.io.File(dbFile.path + "-wal") },
            usableBytes = { tv.own.owntv.core.storage.CompactionPolicy.volumeFreeBytes(dbFile.parentFile) },
            state = tv.own.owntv.core.storage.SharedPrefsMaintenanceState(androidContext()),
            guides = { get<tv.own.owntv.core.epg.GuideStorageCleanup>().sweep() },
            retention = { playerOpen -> get<tv.own.owntv.core.storage.DataRetention>().run(playerOpen) },
            updateFiles = { get<UpdateManager>().cleanUpDownloadedUpdates() },
            availableMemory = { tv.own.owntv.core.storage.CompactionPolicy.availableMemoryBytes(androidContext()) },
        )
    }
    // STORAGE-007: retention for the small disposable stores (see DataRetention).
    single {
        val metadataDao = get<tv.own.owntv.core.database.dao.MetadataDao>()
        val providerDao = get<tv.own.owntv.core.database.dao.ProviderMetadataDao>()
        val reminders = get<tv.own.owntv.core.sync.work.ProgramReminders>()
        tv.own.owntv.core.storage.DataRetention(
            stores = object : tv.own.owntv.core.storage.DataRetention.Stores {
                override suspend fun evictMetadataOlderThan(cutoff: Long): Int =
                    metadataDao.evictCacheOlderThan(cutoff) + metadataDao.evictMatchesOlderThan(cutoff)
                override suspend fun evictProviderMetadataOlderThan(cutoff: Long): Int = providerDao.evictOlderThan(cutoff)
                override suspend fun deleteProviderMetadataOfDeletedPlaylists(): Int = providerDao.deleteOfDeletedPlaylists()
                override suspend fun removeRemindersOfDeletedProfiles(): Int = reminders.removeOfDeletedProfiles()
            },
            cacheDir = { androidContext().cacheDir },
        )
    }
    // STORAGE-005: a deleted playlist's own guide (feed entry, rows, cache file) and orphaned guide data.
    single {
        val repo = get<EpgRepository>()
        val store = get<tv.own.owntv.core.epg.EpgSourceStore>()
        val epgSync = get<EpgSyncScheduler>()
        val sourceDao = get<tv.own.owntv.core.database.dao.SourceDao>()
        tv.own.owntv.core.epg.GuideStorageCleanup(
            feeds = object : tv.own.owntv.core.epg.GuideStorageCleanup.Feeds {
                override suspend fun all() = store.getAllOrNull()
                override suspend fun remove(id: Long) = store.remove(id)
                override suspend fun update(source: tv.own.owntv.core.epg.EpgSource) = store.update(source)
            },
            guide = object : tv.own.owntv.core.epg.GuideStorageCleanup.Guide {
                override suspend fun <T : Any> whenNoImport(block: suspend () -> T): T? = repo.maintainWhenIdle(block)
                override suspend fun clear(storeId: Long): Int = repo.clearStoredGuide(storeId)
                override suspend fun storedIds(): Set<Long> = repo.storedGuideIds()
                override fun sweepExpiredCaches(now: Long): Int = repo.sweepExpiredGuideCaches(now)
                override fun cancelRefresh(storeId: Long) = epgSync.cancelSync(storeId)
            },
            playlists = { sourceDao.getAllOnce() },
            guideUrl = repo::guideUrl,
            ledger = tv.own.owntv.core.epg.SharedPrefsGuideLedger(androidContext()),
        )
    }
    // STORAGE-004: download files left by deleted profiles (and the orphan sweep of the app's own folder).
    single {
        tv.own.owntv.core.download.DownloadFileCleanup(
            downloadDao = get(),
            transfers = tv.own.owntv.core.download.EngineTransfers(get()),
            ledger = tv.own.owntv.core.download.SharedPrefsDownloadLedger(androidContext()),
            appRoot = { runCatching { tv.own.owntv.core.storage.StorageAccess.defaultRoot(androidContext()) }.getOrNull() },
        )
    }
    // profileDao, sourceDao, settings, customizationStore, userDataResolver, epgSourceStore,
    // forceMpvStore, vodEngineStore, db, metadataOverrideStore, metadataDao, openSubtitlesAuthStore,
    // backgroundsDir (same folder ingestBackgroundImage writes to — the .own container carries the wallpaper),
    // subtitlesDir (SubtitleRepository's shared cache — the container carries the subtitle files too)
    single {
        BackupManager(
            get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
            java.io.File(androidContext().filesDir, "backgrounds"),
            java.io.File(androidContext().filesDir, "subtitles"),
            get<tv.own.owntv.core.content.ProfileManagementGuard>(),
            seriesAudio = get(),
        )
    }
    // context, okHttpClient — in-app updates from GitHub Releases
    single { UpdateManager(androidContext(), get()) }
    single { CatalogSyncScheduler(androidContext()) }
    single { EpgSyncScheduler(androidContext()) }
    // settings, epgSourceStore, epgDao, epgSyncScheduler — one per process so every trigger shares its spacing.
    single { tv.own.owntv.core.sync.work.EpgAutoRefreshCheck(get(), get(), get(), get()) }
    // Settings → Diagnostic Center: read-only probes over the clients registered above.
    single {
        tv.own.owntv.core.diagnostics.AndroidDiagnosticProbes(
            androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
        )
    }
}
