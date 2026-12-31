package tv.own.owntv.features.shell

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.weather.WeatherInfo
import tv.own.owntv.core.weather.WeatherRepository
import tv.own.owntv.core.database.dao.resolveExistingProfileId
import tv.own.owntv.core.repository.SourceRepository
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.sync.ImportFinalizer
import tv.own.owntv.core.sync.work.CatalogSyncScheduler
import tv.own.owntv.core.sync.work.EpgSyncScheduler
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.features.settings.data.PlaylistAutoRefresh
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.ui.theme.AccentColor
import tv.own.owntv.ui.theme.FontCustomization
import tv.own.owntv.ui.theme.ThemeMode
import tv.own.owntv.ui.theme.UiFontScale
import tv.own.owntv.ui.theme.UiZoom
import tv.own.owntv.core.diagnostics.SafeLog

/** Top-level navigation destinations rendered in the Layer-1 sidebar. */
enum class MainSection(@param:androidx.annotation.StringRes val labelRes: Int) {
    /** Favorites (Phase A of the Search/Favorites project; GoatTV only while it is validated). */
    FAVORITES(tv.own.owntv.R.string.content_category_favorites),
    SEARCH(tv.own.owntv.R.string.common_nav_search),
    HOME(tv.own.owntv.R.string.common_nav_home),
    LIVE_TV(tv.own.owntv.R.string.common_nav_live_tv),
    MOVIES(tv.own.owntv.R.string.common_nav_movies),
    SERIES(tv.own.owntv.R.string.common_nav_series),
    SPORTS(tv.own.owntv.R.string.common_nav_sports),
    SOCIAL_ROOMS(tv.own.owntv.R.string.common_nav_social_rooms),
    DOWNLOADS(tv.own.owntv.R.string.common_nav_downloads),
    EPG(tv.own.owntv.R.string.common_nav_guide),
    MULTISCREEN(tv.own.owntv.R.string.content_multiscreen),
    SETTINGS(tv.own.owntv.R.string.common_nav_settings), // pinned at the bottom of the nav
    /** Ask AI: full screen, opened from the top bar right after Search; never a rail item (flag [askAiEnabled]). */
    ASK_AI(tv.own.owntv.R.string.ask_ai_name);

    /** Shown as an icon in the left nav rail. Phase 4 moved Search to the top bar, so it's excluded. */
    val isBrowse: Boolean get() = this != SETTINGS && this != SEARCH && this != MULTISCREEN && this != ASK_AI

    companion object {
        /** Brand flag: Favorites in the rail (and, in later phases, the tabbed Search/Favorites screens). */
        val favoritesNavEnabled: Boolean get() = tv.own.owntv.BuildConfig.NAV_FAVORITES_SEARCH_TABS

        /** Ask AI: always in GoatTV Test; in a customer app only while the service allows this customer. */
        val askAiEnabled: Boolean
            get() = tv.own.owntv.BuildConfig.ASK_AI || tv.own.owntv.features.askai.AskAiAccess.current?.open?.value == true

        /** Where the app opens, and where it falls back to — never Favorites, even though it is listed first. */
        val LAUNCH: MainSection get() = HOME

        /** Fixed order of the browse icons in the rail (Settings is pinned separately at the bottom). */
        val browseOrder: List<MainSection> = browseOrderFor(favoritesNavEnabled)

        /** [browseOrder] for a given flag value — Favorites first, directly above Home, when enabled. */
        fun browseOrderFor(favoritesEnabled: Boolean): List<MainSection> = buildList {
            if (favoritesEnabled) add(FAVORITES)
            add(HOME)
            add(LIVE_TV)
            add(MOVIES)
            add(SERIES)
            add(SPORTS)
            add(SOCIAL_ROOMS)
            add(DOWNLOADS)
            add(EPG)
        }

        /** All browse items — the default `visibleSections` value so the rail shows everything until
         *  the first real emission lands (avoids a cold-start flicker to an empty rail). */
        val allBrowse: Set<MainSection> = browseOrder.toSet()

        /**
         * DYNAMIC-mode rule (v4.3.0): which browse icons show given the active playlist's content caps.
         * Home always; Live & Guide when there are channels; Movies/Series when their tables have rows;
         * Downloads when Movies OR Series exist (Live has no download). Settings is always pinned and not
         * part of this set. Shared between ShellViewModel (the rail) and SettingsViewModel (the settings
         * screen's read-only DYNAMIC rows) so both agree on what DYNAMIC mode shows.
         */
        fun dynamicVisible(
            hasLive: Boolean,
            hasMovies: Boolean,
            hasSeries: Boolean,
            favoritesEnabled: Boolean = favoritesNavEnabled,
        ): Set<MainSection> = buildSet {
            // Favorites always shows (even with none saved yet), like Home.
            if (favoritesEnabled) add(FAVORITES)
            add(HOME)
            add(SOCIAL_ROOMS)
            if (hasLive) {
                add(LIVE_TV)
                add(EPG)
                add(SPORTS)
            }
            if (hasMovies) add(MOVIES)
            if (hasSeries) add(SERIES)
            if (hasMovies || hasSeries) add(DOWNLOADS)
        }

        /** What DYNAMIC mode shows with no playlist in scope: Home, and Favorites when enabled. */
        fun alwaysVisible(favoritesEnabled: Boolean = favoritesNavEnabled): Set<MainSection> =
            if (favoritesEnabled) setOf(FAVORITES, HOME) else setOf(HOME)

        /**
         * Where to go when the section being viewed is no longer visible: Home whenever it is visible (it is
         * the launch destination, and Favorites being first in the rail must not change that), else the first
         * visible browse item, else Settings (always pinned).
         */
        fun fallback(visible: Set<MainSection>, order: List<MainSection> = browseOrder): MainSection = when {
            HOME in visible -> HOME
            else -> order.firstOrNull { it in visible } ?: SETTINGS
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ShellViewModel(
    private val settings: SettingsRepository,
    private val sourceRepository: SourceRepository,
    private val profileDao: tv.own.owntv.core.database.dao.ProfileDao,
    connectivity: ConnectivityObserver,
    private val launcherIntegrationRepository: LauncherIntegrationRepository,
    private val epgMigration: tv.own.owntv.core.epg.EpgMigration,
    private val catalogSyncScheduler: CatalogSyncScheduler,
    private val epgSyncScheduler: EpgSyncScheduler,
    private val epgSourceStore: EpgSourceStore,
    private val epgDao: EpgDao,
    private val epgAutoRefreshCheck: tv.own.owntv.core.sync.work.EpgAutoRefreshCheck,
    private val importFinalizer: ImportFinalizer,
    private val weatherRepository: WeatherRepository,
    private val channelDao: tv.own.owntv.core.database.dao.ChannelDao,
    private val movieDao: tv.own.owntv.core.database.dao.MovieDao,
    private val seriesDao: tv.own.owntv.core.database.dao.SeriesDao,
) : ViewModel() {

    companion object {
        private const val TAG = "OwnTVHome"
        /** Minimum gap between resume-triggered staleness checks, to avoid re-running when onStart fires
         *  close to a prior check (rotation, rapid background/foreground). Cold-start checks are NOT
         *  throttled by time — see [coldStartCheckDone]. */
        private const val RESUME_THROTTLE_MS = 60_000L
    }

    /** Cold-start pass runs exactly once per process — STARTUP sources rely on this. Not time-throttled. */
    private var coldStartCheckDone = false
    /** Timestamp (elapsedRealtime) of the last resume-triggered staleness check. */
    private var lastResumeCheckAtElapsed = 0L

    init {
        // One-time: move any existing playlist EPG into the new standalone EPG sources (v2.2.0).
        viewModelScope.launch { runCatching { epgMigration.run() } }
        // One-time: migrate the legacy binary refresh-on-startup set → per-source STARTUP entries.
        viewModelScope.launch { runCatching { settings.migrateLegacyRefreshFlags() } }
        // v4.1.6: one-time safety reset. Later user changes to AFR are never overwritten.
        viewModelScope.launch { runCatching { settings.migrateAutoFrameRate416() } }
        // v4.2.0: one-time safety reset for devices below Android 12, where the app cannot tell a
        // seamless refresh-rate switch from one that blanks the panel. Later user changes are kept.
        viewModelScope.launch { runCatching { settings.migrateAutoFrameRatePre12() } }
        // v4.1.6: reset live latency to Balanced once; later user choices remain untouched.
        viewModelScope.launch { runCatching { settings.migrateLiveLatency416() } }
        viewModelScope.launch {
            settings.activeProfileId
                .distinctUntilChanged()
                .collect { pid ->
                    SafeLog.d(TAG, "activeProfileChanged profile=$pid androidTvHomeEnabled=${settings.androidTvHomeEnabled.first()}")
                    if (pid >= 0 && settings.androidTvHomeEnabled.first()) {
                        runCatching { launcherIntegrationRepository.refreshProfile(pid, allowBrowsableRequest = true) }
                    }
                }
        }
    }

    /** Whether the device currently has internet (drives the offline banner). */
    val isOnline: StateFlow<Boolean> = connectivity.isOnline
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), connectivity.isOnlineNow())

    /**
     * Staleness-based auto-refresh check.
     *
     * - `includeStartup = true` (cold start): runs once per process, refreshes STARTUP sources unconditionally
     *   and interval sources whose data is at least as old as their threshold. Never time-throttled so STARTUP
     *   always fires on a real cold start.
     * - `includeStartup = false` (app resume/foreground): skips STARTUP sources (STARTUP is cold-start only)
     *   and refreshes interval sources whose threshold is exceeded. Throttled to once per [RESUME_THROTTLE_MS]
     *   so a quick background→foreground toggle doesn't re-run the check.
     *
     * Auto-refresh enqueues use [ExistingWorkPolicy.KEEP] so a source already syncing/queued is left alone
     * (no churn). Manual re-synces still use REPLACE (handled at their call sites).
     */
    fun checkAutoRefresh(includeStartup: Boolean) {
        if (includeStartup) {
            if (coldStartCheckDone) return
            coldStartCheckDone = true
        } else {
            val now = SystemClock.elapsedRealtime()
            if (now - lastResumeCheckAtElapsed < RESUME_THROTTLE_MS) return
            lastResumeCheckAtElapsed = now
        }
        viewModelScope.launch {
            val nowMs = System.currentTimeMillis()
            val pid = currentProfileId() ?: return@launch
            // --- Playlist sources ---
            val playlistModes = settings.playlistAutoRefresh.first()
            if (playlistModes.isNotEmpty()) {
                val sources = sourceRepository.observeSources(pid).first()
                sources.forEach { source ->
                    val mode = playlistModes[source.id] ?: PlaylistAutoRefresh.OFF
                    if (tv.own.owntv.core.sync.PlaylistAutoRefreshPolicy.isDue(mode, source.lastSyncAt, nowMs, includeStartup)) {
                        val counts = importFinalizer.contentCounts(source.id)
                        SafeLog.d(TAG, "checkAutoRefresh playlist sourceId=${source.id} mode=$mode — enqueuing")
                        catalogSyncScheduler.enqueueSync(
                            source.id,
                            reason = "auto_refresh",
                            contentTypes = tv.own.owntv.core.sync.SyncContentTypes.enabledOf(source),
                            baseItemCount = counts.channels + counts.movies + counts.series,
                            policy = ExistingWorkPolicy.KEEP,
                        )
                    } else if (mode == PlaylistAutoRefresh.STARTUP && includeStartup) {
                        // First login: the setup wizard's import finished moments ago in this same session.
                        SafeLog.d(TAG, "checkAutoRefresh playlist sourceId=${source.id} mode=$mode — synced moments ago, skipping")
                    }
                }
            }
            // --- EPG sources --- (no stored choice = every 24 h; an explicit Off stays off). The same check
            // also runs hourly from WorkManager, so a guide refreshes even if the app is never reopened.
            epgAutoRefreshCheck.run(coldStart = includeStartup, trigger = if (includeStartup) "cold_start" else "resume")
            if (includeStartup) refillGuideEmptiedByMigration()
        }
    }

    /**
     * Audit D4 — refill a guide that `MIGRATION_8_9` emptied.
     *
     * That migration deletes every `epg_programmes` row and nothing schedules a re-fetch, so an
     * upgrading user's Guide is simply blank until they think to re-sync EPG by hand. Runs **once per
     * install** (so it also catches users who passed through 8→9 in an earlier version) and only for
     * sources that had previously synced successfully but now hold zero programmes — that is the
     * exact signature of the wipe.
     *
     * EPG is opt-in by design, and this respects that: adding an EPG source *is* the opt-in, and a
     * source the user has never synced is left alone rather than silently downloaded. The enqueue is
     * an ordinary [EpgSyncScheduler] job, so it shows the standard EPG-syncing pill.
     *
     * The one-shot flag is read first and the DB is touched only when it is unset, so this adds no
     * work to a normal cold start.
     */
    private suspend fun refillGuideEmptiedByMigration() {
        if (settings.epgRefillChecked.first()) return
        runCatching {
            val sources = epgSourceStore.getAll().filter { (it.lastSyncAt ?: 0L) > 0L }
            for (src in sources) {
                if (epgDao.countForSources(listOf(src.id)) > 0) continue
                SafeLog.i(TAG, "epgRefill sourceId=${src.id} — synced before but guide is empty, re-fetching")
                epgSyncScheduler.enqueueSync(
                    src.id,
                    reason = "migration_refill",
                    baseProgrammes = 0,
                    policy = ExistingWorkPolicy.KEEP,
                )
            }
        }.onFailure { SafeLog.w(TAG, "epgRefill check failed", it) }
        // Marked regardless: a failed check must not retry on every launch forever, and a failed
        // *sync* is already retried by the scheduler's own policy.
        settings.markEpgRefillChecked()
    }

    val themeMode: StateFlow<ThemeMode> = settings.themeMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, ThemeMode.DARK)

    val uiZoomPercent: StateFlow<Int> = settings.uiZoomPercent
        .stateIn(viewModelScope, SharingStarted.Eagerly, UiZoom.DEFAULT)

    val fontCustomization: StateFlow<FontCustomization> = settings.fontCustomization
        .stateIn(viewModelScope, SharingStarted.Eagerly, FontCustomization())

    val animationLevel: StateFlow<tv.own.owntv.ui.theme.AnimationLevel> = settings.animationLevel
        .stateIn(viewModelScope, SharingStarted.Eagerly, tv.own.owntv.ui.theme.AnimationLevel.FULL)

    private val defaultAccent: AccentColor =
        runCatching {
            AccentColor.valueOf(tv.own.owntv.BuildConfig.DEFAULT_ACCENT)
        }.getOrDefault(AccentColor.TEAL)

    val accent: StateFlow<AccentColor> = settings.accent
        .stateIn(viewModelScope, SharingStarted.Eagerly, defaultAccent)

    /** Custom accent hex ("#52DBC8"); blank = the preset above is in effect. */
    val customAccent: StateFlow<String> = settings.customAccent
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** Focus ring color hex (#121); blank = follow the accent. */
    val focusHighlight: StateFlow<String> = settings.focusHighlight
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** Focus ring width in dp (#121). */
    val focusHighlightWidth: StateFlow<Int> = settings.focusHighlightWidth
        .stateIn(viewModelScope, SharingStarted.Eagerly, 2)

    /** Glass effect background image path (app-private); blank = no background (panels solid). */
    val bgImagePath: StateFlow<String> = settings.bgImagePath
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** Resolved glass config (which surfaces + alpha). Empty scope = feature off. */
    val glassConfig: StateFlow<tv.own.owntv.ui.theme.GlassConfig> = settings.glassConfig
        .stateIn(viewModelScope, SharingStarted.Eagerly, tv.own.owntv.ui.theme.GlassConfig())

    /** The active profile's avatar (so the sidebar reflects profile edits, not a separate setting). */
    val avatarId: StateFlow<Int> = settings.activeProfileId
        .flatMapLatest { pid -> if (pid < 0) flowOf(0) else profileDao.observeById(pid).map { it?.avatarId ?: 0 } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** The active profile's name, shown in the sidebar profile card. */
    val profileName: StateFlow<String> = settings.activeProfileId
        .flatMapLatest { pid -> if (pid < 0) flowOf("") else profileDao.observeById(pid).map { it?.name ?: "" } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    /** The active (default) source's name for the sidebar; null means the profile has none. */
    val sourceSummary: StateFlow<String?> = settings.activeProfileId
        .flatMapLatest { pid -> if (pid < 0) flowOf(emptyList<tv.own.owntv.core.database.entity.SourceEntity>()) else sourceRepository.observeSources(pid) }
        .combine(settings.defaultSourceId) { sources, defaultId ->
            when {
                sources.isEmpty() -> null
                else -> (sources.firstOrNull { it.id == defaultId } ?: sources.first()).name
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The active profile's playlists, for the top-bar quick switcher (empty when the profile has none). */
    val playlists: StateFlow<List<tv.own.owntv.core.database.entity.SourceEntity>> = settings.activeProfileId
        .flatMapLatest { pid -> if (pid < 0) flowOf(emptyList()) else sourceRepository.observeSources(pid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The chosen active-playlist filter: -1 = All playlists (merged view), else a single playlist id. */
    val activePlaylistId: StateFlow<Long> = settings.defaultSourceId
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), -1L)

    /** Switch the active-playlist filter from the top-bar picker. Persists (survives restart). */
    fun setActivePlaylist(id: Long) {
        viewModelScope.launch { settings.setDefaultSource(id) }
    }

    /**
     * Phase 7 — weather chip. Refreshes when connectivity returns, cached 30 min by repository.
     * Gated by the "Show weather" setting (OFF hides the chip) and honouring a manual location
     * override so users on a VPN get their real city instead of the VPN server's.
     */
    val weather: StateFlow<WeatherInfo?> =
        combine(connectivity.isOnline, settings.weatherEnabled, settings.weatherLocation) { online, enabled, loc ->
            Triple(online, enabled, loc)
        }.flatMapLatest { (online, enabled, loc) ->
            if (!online || !enabled) flowOf(null as WeatherInfo?)
            // BUG-039: re-read every 30 minutes while the chip is on screen (the flow is only collected then;
            // after standby or Home it restarts and refreshes once). The repository serves its cache inside the
            // window, so this is at most one request per half hour.
            else flow {
                while (true) {
                    emit(weatherRepository.get(loc))
                    kotlinx.coroutines.delay(tv.own.owntv.core.weather.WeatherRepository.CACHE_MS)
                }
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null as WeatherInfo?)

    /** °F display for the weather chip (default °C). */
    val weatherFahrenheit: StateFlow<Boolean> = settings.weatherFahrenheit
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** null = still loading; < 0 = first run (show setup wizard); >= 0 = active profile (show shell). */
    val activeProfileId: StateFlow<Long?> = settings.activeProfileId
        .map<Long, Long?> { it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _selectedSection = MutableStateFlow(MainSection.LAUNCH)
    val selectedSection: StateFlow<MainSection> = _selectedSection.asStateFlow()

    fun selectSection(section: MainSection) {
        // Without Ask AI (this build, or this customer) nothing can open it, whatever asks.
        if (section == MainSection.ASK_AI && !MainSection.askAiEnabled) return
        _selectedSection.value = section
    }

    /**
     * Which browse sections currently show as icons in the rail (v4.3.0 — Nav menu customization).
     *
     * - **STATIC** (default): all six browse items minus the user's hidden set.
     * - **DYNAMIC**: derived from the active source's live content — Home always; Live/EPG when there are
     *   channels; Movies/Series when their table has rows; Downloads when Movies OR Series exist (Live has
     *   no download). When the top-bar picker is on "All playlists" (`defaultSourceId <= 0`) the counts are
     *   unioned across every source in the profile, so a VOD-only source still hides Live in the merged view.
     *
     * The content counts come from the existing reactive `countAll` DAO flows, which Room re-emits on every
     * table write — so icons update on their own right after each sync, with no migration or probe call.
     */
    val visibleSections: StateFlow<Set<MainSection>> = visibleSectionsFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MainSection.allBrowse)

    private fun visibleSectionsFlow(): Flow<Set<MainSection>> = settings.navMenuMode
        .flatMapLatest { mode ->
            combine(visibleFromSourceCount(), settings.navMenuHidden) { contentBased, hidden ->
                when (mode) {
                    tv.own.owntv.features.settings.data.SettingsRepository.NavMenuMode.STATIC ->
                        MainSection.allBrowse - hidden.mapNotNull { name -> runCatching { MainSection.valueOf(name) }.getOrNull() }.toSet()
                    tv.own.owntv.features.settings.data.SettingsRepository.NavMenuMode.DYNAMIC -> contentBased
                }
            }
        }
        .distinctUntilChanged()

    /**
     * The six browse sections DYNAMIC mode would show, given the active source's live row counts. Home is
     * always present; the rest depend on channels/movies/series counts from the reactive DAO flows.
     */
    private fun visibleFromSourceCount(): Flow<Set<MainSection>> = settings.activeProfileId
        .flatMapLatest { pid ->
            if (pid < 0) flowOf(MainSection.allBrowse)
            else sourceRepository.observeSources(pid)
                .flatMapLatest { sources -> settings.defaultSourceId.flatMapLatest { defaultId -> countCapsFlow(sources, defaultId) } }
        }

    /** Resolves "which source ids count" (the chosen playlist, or all of the profile's when none chosen).
     *  Per-section Off flags drop that section from the nav even when cached rows remain. */
    private fun countCapsFlow(sources: List<tv.own.owntv.core.database.entity.SourceEntity>, defaultId: Long): Flow<Set<MainSection>> {
        val scoped = if (defaultId > 0) sources.filter { it.id == defaultId } else sources
        if (scoped.isEmpty()) return flowOf(MainSection.alwaysVisible())
        val liveIds = scoped.filter { it.syncLive }.map { it.id }
        val movieIds = scoped.filter { it.syncMovies }.map { it.id }
        val seriesIds = scoped.filter { it.syncSeries }.map { it.id }
        // Empty id lists would make countAll misbehave — use a sentinel that matches nothing.
        val empty = listOf(-1L)
        return combine(
            channelDao.countAll(liveIds.ifEmpty { empty }),
            movieDao.countAll(movieIds.ifEmpty { empty }),
            seriesDao.countAll(seriesIds.ifEmpty { empty }),
        ) { channels, movies, series ->
            MainSection.dynamicVisible(
                hasLive = liveIds.isNotEmpty() && channels > 0,
                hasMovies = movieIds.isNotEmpty() && movies > 0,
                hasSeries = seriesIds.isNotEmpty() && series > 0,
            )
        }
    }

    init {
        // v4.3.0 — if the section the user is viewing becomes hidden (in either mode), jump to the first
        // still-visible browse item; if every browse item is hidden, fall back to Settings (always pinned).
        // SEARCH and SETTINGS are never auto-redirected away from.
        visibleSections
            .onEach { visible ->
                val current = _selectedSection.value
                if (current in visible || current == MainSection.SETTINGS || current == MainSection.SEARCH || current == MainSection.ASK_AI) return@onEach
                _selectedSection.value = MainSection.fallback(visible)
            }
            .launchIn(viewModelScope)
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settings.setThemeMode(mode) }
    }

    /** Cycles through the available themes — wired to a temporary button until the Theme screen exists. */
    fun cycleTheme() {
        val next = when (themeMode.value) {
            ThemeMode.DARK -> ThemeMode.LIGHT
            ThemeMode.LIGHT -> ThemeMode.SYSTEM
            ThemeMode.SYSTEM -> ThemeMode.DARK
        }
        setThemeMode(next)
    }

    fun setUiZoom(percent: Int) {
        viewModelScope.launch { settings.setUiZoomPercent(UiZoom.clamp(percent)) }
    }

    fun setFontCustomization(value: FontCustomization) {
        viewModelScope.launch {
            settings.setFontCustomization(value.copy(sizePercent = UiFontScale.clamp(value.sizePercent)))
        }
    }

    fun setAccent(accent: AccentColor) {
        viewModelScope.launch { settings.setAccent(accent) }
    }

    fun setAvatar(id: Int) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            profileDao.setAvatar(pid, id)
        }
    }

    /** Cycles through the accent presets. */
    fun cycleAccent() {
        val values = AccentColor.entries
        val next = values[(accent.value.ordinal + 1) % values.size]
        setAccent(next)
    }

    private suspend fun currentProfileId(): Long? {
        val preferred = settings.activeProfileId.first()
        return profileDao.resolveExistingProfileId(preferred)
    }
}
