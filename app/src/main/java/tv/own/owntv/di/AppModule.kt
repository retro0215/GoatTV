package tv.own.owntv.di

import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import tv.own.owntv.core.companion.CompanionController
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.features.customize.CustomizeItemsViewModel
import tv.own.owntv.features.customize.CustomizeViewModel
import tv.own.owntv.features.downloads.DownloadsViewModel
import tv.own.owntv.features.epg.EpgViewModel
import tv.own.owntv.features.home.HomeViewModel
import tv.own.owntv.features.live.LiveViewModel
import tv.own.owntv.features.multiscreen.MultiscreenViewModel
import tv.own.owntv.features.movies.MovieViewModel
import tv.own.owntv.features.profiles.ProfileGateSessionViewModel
import tv.own.owntv.features.profiles.ProfilesViewModel
import tv.own.owntv.features.search.SearchViewModel
import tv.own.owntv.features.favorites.FavoritesViewModel
import tv.own.owntv.features.series.SeriesViewModel
import tv.own.owntv.features.sports.SportsViewModel
import tv.own.owntv.features.sports.live.SportsEventsViewModel
import tv.own.owntv.features.settings.BackupViewModel
import tv.own.owntv.features.settings.DeleteSubtitlesViewModel
import tv.own.owntv.core.diagnostics.DiagnosticFixes
import tv.own.owntv.features.settings.DiagnosticCenterViewModel
import tv.own.owntv.features.settings.EpgSourcesViewModel
import tv.own.owntv.features.settings.HomeSettingsViewModel
import tv.own.owntv.features.settings.LanguageSettingsViewModel
import tv.own.owntv.features.settings.OpenSubtitlesViewModel
import tv.own.owntv.features.settings.SettingsViewModel
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.features.tutorials.VideoTutorialsViewModel
import tv.own.owntv.features.setup.SetupViewModel
import tv.own.owntv.features.shell.ShellViewModel
import tv.own.owntv.features.subtitles.SubtitleSearchViewModel

/**
 * Root Koin module. Each feature will contribute its own bindings as the app grows;
 * for now this wires settings persistence and the shell view model.
 *
 * ViewModels are bound with `viewModelOf(::X)` constructor references, never positional `get()`
 * lists: with 15-23 parameters, a positional list only has to *count* right, so inserting or
 * reordering two same-typed parameters would silently swap two dependencies at runtime with no
 * compile error and no Koin error. A constructor reference binds by the declared constructor, so
 * reordering is safe and a missing binding fails immediately, naming the type.
 */
val appModule = module {
    // The single locale authority (SharedPreferences-backed; see LocaleStore). Registered first so the
    // SettingsRepository binding below resolves it. The same instance observes the in-process StateFlow
    // for the picker and the named non-Compose renderers.
    single { LocaleStore.from(androidContext()) }
    // Profile changes (Phase 10N): SettingsRepository announces them, everything that plays or lists content listens.
    single { tv.own.owntv.core.profiles.ProfileTransitions() }
    single { SettingsRepository(androidContext(), get(), get()) }
    // Remote (companion) add-source LAN server — one shared instance for Setup + Settings.
    single { CompanionController(androidContext(), get()) }

    viewModelOf(::ShellViewModel)
    viewModelOf(::HomeViewModel)
    viewModelOf(::SetupViewModel)
    viewModelOf(::MultiscreenViewModel)
    // 23 constructor parameters since PLAY-KEEPAWAKE-001 (the keep-awake owner, told about fallback handoffs): past
    // the highest arity Koin's `*Of` DSL generates (22), so explicit and by name, like Movies, Series and Settings.
    viewModel {
        LiveViewModel(
            appContext = androidContext(), channelDao = get(), categoryDao = get(), favoriteDao = get(), historyDao = get(),
            profileDao = get(), sourceDao = get(), settings = get(), xtreamClient = get(), customize = get(),
            launcherIntegrationRepository = get(), epgDao = get(), epgSourceStore = get(), player = get(),
            previewEngine = get(), forceMpvStore = get(), contentOrderDao = get(), customCategoryDao = get(),
            streamUrlResolver = get(), epgRepository = get(), externalPlayerLauncher = get(), transitions = get(),
            keepAwake = get(),
        )
    }
    // 23 and 24 constructor parameters since Phase 10N, so both are explicit; see SettingsViewModel below.
    viewModel {
        MovieViewModel(
            movieDao = get(), categoryDao = get(), favoriteDao = get(), historyDao = get(), progressDao = get(),
            profileDao = get(), sourceDao = get(), settings = get(), customize = get(), player = get(),
            downloadManager = get(), launcherIntegrationRepository = get(), contentOrderDao = get(),
            customCategoryDao = get(), metadata = get(), movieRepository = get(), externalPlayerLauncher = get(),
            streamUrlResolver = get(), subtitleController = get(), versionRepository = get(), deviceVideo = get(),
            searchPaging = get(), transitions = get(),
        )
    }
    viewModel {
        SeriesViewModel(
            seriesDao = get(), categoryDao = get(), favoriteDao = get(), historyDao = get(), progressDao = get(),
            profileDao = get(), sourceDao = get(), seriesRepository = get(), settings = get(), customize = get(),
            player = get(), downloadManager = get(), launcherIntegrationRepository = get(), contentOrderDao = get(),
            customCategoryDao = get(), seriesSortOrderDao = get(), metadata = get(), externalPlayerLauncher = get(),
            streamUrlResolver = get(), subtitleController = get(), versionRepository = get(), deviceVideo = get(),
            searchPaging = get(), transitions = get(),
        )
    }
    viewModelOf(::SportsViewModel)
    viewModelOf(::SportsEventsViewModel)
    viewModelOf(::SearchViewModel)
    // Ask AI. GoatTV Test: the simulation or a staging service. Customer apps: the production service, closed until it
    // allows this customer (AskAiAccess). Cards come only from this device's catalog (RoomAskAiCatalog).
    // One voice setting for the Ask AI screen and Ask AI over the player: a change in one is seen by the other.
    single<tv.own.owntv.features.askai.AskAiProfileStore> { tv.own.owntv.features.askai.PrefsAskAiProfileStore(androidContext()) }
    single<tv.own.owntv.features.askai.AskAiVoiceStore> { tv.own.owntv.features.askai.PrefsAskAiVoiceStore(androidContext()) }
    // One speaker for the app: the device voice engine is created the first time Ask AI opens with spoken replies on
    // (never at app start) and then stays warm, so replies start in a fraction of a second.
    single<tv.own.owntv.features.askai.AskAiSpeaker> { tv.own.owntv.features.askai.AskAiVoicePlayer(androidContext()) }
    single {
        val xtream = get<tv.own.owntv.core.parser.XtreamClient>()
        tv.own.owntv.features.askai.RoomAskAiSubscriptionReader(
            settings = get(), profileDao = get(), sourceDao = get(),
            accountCheck = { source -> xtream.fetchAccountDetails(source) },
        )
    }
    single { tv.own.owntv.features.askai.AskAiRemoteDeps(androidContext(), get(), get<tv.own.owntv.features.askai.RoomAskAiSubscriptionReader>()::readWithSource) }
    // Whether this customer sees Ask AI (customer apps: only while the service allows them).
    single {
        val settings = get<tv.own.owntv.features.settings.data.SettingsRepository>()
        tv.own.owntv.features.askai.AskAiAccess(
            always = tv.own.owntv.BuildConfig.ASK_AI,
            engine = { tv.own.owntv.features.askai.AskAiEngines.customerClient(get()) },
            subscription = kotlinx.coroutines.flow.combine(
                settings.activeProfileId, settings.defaultSourceId, get<tv.own.owntv.core.database.dao.SourceDao>().observeAll(),
            ) { profile, source, all -> Triple(profile, source, all.map { listOf(it.id, it.url, it.username, it.mac) }) }, // an edited playlist is another account
        ).also { tv.own.owntv.features.askai.AskAiAccess.current = it }
    }
    singleOf(::DiagnosticFixes)
    single<tv.own.owntv.core.diagnostics.DeviceCheckSource> {
        tv.own.owntv.core.diagnostics.AndroidDeviceCheckSource(androidContext(), get<tv.own.owntv.core.diagnostics.AndroidDiagnosticProbes>()::activeSources, get(), get())
    }
    single<tv.own.owntv.core.diagnostics.DeviceFixActions> { tv.own.owntv.core.diagnostics.AskAiDeviceFixes(get(), get(), get()) }
    single { tv.own.owntv.core.diagnostics.FixLog().also { get<tv.own.owntv.core.profiles.ProfileTransitions>().onChange(null, clear = it::forget) } }
    // Smart Device Diagnostics: the Diagnostic Center's probes plus what only this check measures. Read-only, local.
    single {
        tv.own.owntv.core.diagnostics.DeviceCheckRunner(
            app = tv.own.owntv.core.diagnostics.AppFact(
                brandName = androidContext().getString(tv.own.owntv.R.string.app_name),
                versionName = tv.own.owntv.BuildConfig.VERSION_NAME,
                versionCode = tv.own.owntv.BuildConfig.VERSION_CODE.toLong(),
            ),
            probes = get<tv.own.owntv.core.diagnostics.AndroidDiagnosticProbes>(),
            source = get(),
        )
    }
    viewModel {
        val catalog = tv.own.owntv.features.askai.RoomAskAiCatalog(
            settings = get(), profileDao = get(), sourceDao = get(), categoryDao = get(), movieDao = get(),
            seriesDao = get(), channelDao = get(), customize = get(),
            profiles = get(),
            recommendDao = get(),
        )
        val subscription = get<tv.own.owntv.features.askai.RoomAskAiSubscriptionReader>()
        val connectivity = get<tv.own.owntv.core.network.ConnectivityObserver>()
        val session = tv.own.owntv.features.askai.AskAiSession(
                tv.own.owntv.features.askai.AskAiEngines.current(deps = get()),
                catalog,
                subscription,
                deviceFacts = {
                    tv.own.owntv.features.askai.AskAiDeviceFacts(
                        appVersion = tv.own.owntv.BuildConfig.VERSION_NAME.substringBefore('-'),
                        androidSdk = android.os.Build.VERSION.SDK_INT,
                        network = connectivity.networkKind(),
                    )
                },
            )
        tv.own.owntv.features.askai.AskAiViewModel(
            session = session,
            catalog = catalog,
            isOnline = connectivity::isOnlineNow,
            activeProfileId = get<tv.own.owntv.features.settings.data.SettingsRepository>().activeProfileId,
            voiceStore = get<tv.own.owntv.features.askai.AskAiVoiceStore>(),
            capabilities = session::capabilities,
            activeSource = get<tv.own.owntv.features.settings.data.SettingsRepository>().defaultSourceId,
            deviceCheck = get<tv.own.owntv.core.diagnostics.DeviceCheckRunner>()::run,
            fixes = get(),
            fixLog = get(),
            announcements = tv.own.owntv.features.askai.PrefsAskAiAnnouncementStore.get(androidContext()),
        )
    }
    viewModelOf(::FavoritesViewModel)
    viewModelOf(::ProfilesViewModel)
    // Activity-scoped session state for the profile gate (configuration-only retention, no saved
    // state — see ProfileGateSessionViewModel).
    viewModelOf(::ProfileGateSessionViewModel)
    // 24 constructor parameters — past the highest arity Koin's `*Of` DSL generates, so this one
    // binding stays explicit. Named arguments give it the same guarantee viewModelOf gives the rest:
    // reordering the constructor is safe, and adding a parameter is a compile error here, not a
    // silently mis-wired dependency at runtime.
    viewModel {
        SettingsViewModel(
            profileDao = get(),
            sourceDao = get(),
            sourceRepository = get(),
            settings = get(),
            connectivity = get(),
            epgDao = get(),
            importFinalizer = get(),
            channelDao = get(),
            categoryDao = get(),
            customizationStore = get(),
            movieDao = get(),
            seriesDao = get(),
            historyDao = get(),
            progressDao = get(),
            epgRepository = get(),
            epgSourceStore = get(),
            launcherIntegrationRepository = get(),
            catalogSyncScheduler = get(),
            okHttpClient = get(),
            metadataProvider = get(),
            metadataRepository = get(),
            metadataBudget = get(),
            stalkerAuth = get(),
            stalkerClient = get(),
            xtreamClient = get(),
            companion = get(),
            vodEngineStore = get(),
            playbackPrefs = get(),
            guideCleanup = get(),
            seriesAudio = get(),
            userData = get(),
        )
    }
    viewModelOf(::HomeSettingsViewModel)
    viewModelOf(::LanguageSettingsViewModel)
    viewModelOf(::OpenSubtitlesViewModel)
    viewModelOf(::DeleteSubtitlesViewModel)
    viewModelOf(::VideoTutorialsViewModel)
    viewModelOf(::SubtitleSearchViewModel)
    viewModelOf(::DownloadsViewModel)
    viewModelOf(::EpgViewModel)
    viewModelOf(::CustomizeViewModel)
    viewModelOf(::CustomizeItemsViewModel)
    viewModelOf(::BackupViewModel)
    viewModelOf(::EpgSourcesViewModel)
    viewModelOf(::DiagnosticCenterViewModel)
}
