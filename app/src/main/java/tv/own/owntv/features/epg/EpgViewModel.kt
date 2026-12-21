@file:OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class) // debounce, flatMapLatest

package tv.own.owntv.features.epg

import tv.own.owntv.core.epg.displayLogoUrl
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.epg.CatchupUrl
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.applyCustomizations
import tv.own.owntv.core.customize.applyCustomizationsWithCustoms
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.repository.SourceRepository
import tv.own.owntv.core.profiles.ProfileTransitions
import tv.own.owntv.core.profiles.currentOnly
import tv.own.owntv.core.profiles.whileProfileShown
import tv.own.owntv.core.repository.currentProfileSources
import tv.own.owntv.core.repository.activeSourceIds
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.core.diagnostics.SafeLog

sealed interface EpgMessage {
    data object CreateProfile : EpgMessage
    data object AddPlaylist : EpgMessage
    data class NoChannelsForQuery(val query: String) : EpgMessage
    data object MismatchedIds : EpgMessage
}

data class EpgStats(
    val guideChannels: Int,
    val programmes: Int,
    val catchupChannels: Int,
)

sealed interface EpgMatchSummary {
    data object CatchupUnavailable : EpgMatchSummary
    data object MatchedNoProgrammes : EpgMatchSummary
    data object AddPlaylist : EpgMatchSummary
    data object NoData : EpgMatchSummary
    data class AutoMatched(val applied: Int, val review: Int) : EpgMatchSummary
    data object AllMatched : EpgMatchSummary
    data class NoMatch(val channelName: String) : EpgMatchSummary
}

data class EpgUiState(
    /** All channels with guide data in the window; each row loads its own programmes lazily. */
    val channels: List<ChannelEntity> = emptyList(),
    val windowStart: Long = 0,
    val windowEnd: Long = 0,
    val now: Long = 0,
    val loading: Boolean = true,
    /** A reload or category change is running while the previous list stays on screen. */
    val refreshing: Boolean = false,
    val message: EpgMessage? = null,
    val isError: Boolean = false,
    /** False when the user hasn't added any EPG source yet → the screen shows an "Add EPG" prompt. */
    val hasEpgSources: Boolean = true,
    /** Guide counts once data is stored — rendered with the active locale by the screen. */
    val stats: EpgStats? = null,
    /** How many of the profile's channels advertise catch-up — 0 hides the Catch-up sort option. */
    val catchupCount: Int = 0,
    /** How many of the profile's channels are favourited — 0 hides the Favorites sort option. */
    val favoriteCount: Int = 0,
)

/** Provider or user-created category offered by the Guide category picker. */
data class GuideCategory(
    val key: String,
    val name: String,
    val categoryId: Long? = null,
    val customId: String? = null,
)

/**
 * Drives the EPG guide grid. Loads the active profile's EPG-capable channels and the programmes in a
 * rolling [GRID_HOURS] window from the DB, and can re-download the bulk XMLTV guide via [EpgRepository].
 */
class EpgViewModel(
    private val settings: SettingsRepository,
    private val sourceRepository: SourceRepository,
    private val channelDao: ChannelDao,
    private val epgDao: EpgDao,
    private val profileDao: ProfileDao,
    private val epgRepository: EpgRepository,
    private val epgSourceStore: tv.own.owntv.core.epg.EpgSourceStore,
    private val connectivity: ConnectivityObserver,
    private val customize: CustomizationStore,
    private val sourceDao: SourceDao,
    private val xtream: XtreamClient,
    private val favoriteDao: tv.own.owntv.core.database.dao.FavoriteDao,
    private val categoryDao: tv.own.owntv.core.database.dao.CategoryDao,
    private val streamUrlResolver: tv.own.owntv.core.stalker.StreamUrlResolver,
    private val externalPlayerLauncher: tv.own.owntv.core.player.ExternalPlayerLauncher,
    private val customCategoryDao: tv.own.owntv.core.database.dao.CustomCategoryDao,
    private val epgActivity: tv.own.owntv.core.sync.EpgActivityTracker,
    private val historyDao: tv.own.owntv.core.database.dao.HistoryDao,
    private val transitions: ProfileTransitions = ProfileTransitions(),
) : ViewModel() {

    // The guide grid can hold hundreds of thousands of programme rows. Only one load may be in flight
    // (a newer request cancels the older one and its catch-up back-fill), otherwise overlapping reloads
    // each hold a full copy of the window and a low-RAM TV box runs out of heap.
    private var loadJob: kotlinx.coroutines.Job? = null
    private var backfillJob: kotlinx.coroutines.Job? = null
    private var categoryJob: kotlinx.coroutines.Job? = null
    /** WPF-D1: the running restore of the active profile's last Guide category ([restoreGuideCategoryOnOpen]). */
    private var categoryRestore: kotlinx.coroutines.Job? = null

    /**
     * The last full load's channel list before its category filter, so a category change only has to
     * re-filter it. A full [load] re-runs the playlist-channel join against the whole guide table and two
     * table-wide counts, none of which depend on the category; on the onn that took 10 s, and up to 70 s
     * when the catch-up back-fill was reading at the same time. Null until a load has finished, and for a
     * custom category (its members may include channels hidden elsewhere, so it always loads fully).
     */
    private class GuideBase(val profileId: Long, val query: String, val sorted: List<ChannelEntity>, val cust: tv.own.owntv.core.customize.SectionCustomizations)
    @Volatile private var lastBase: GuideBase? = null

    /** Phase 4B: open timing (logcat `GuideTiming`) and the inputs of the list on screen (see GuideLoad). */
    internal val timing = GuideTiming()

    /** 4.6.0: the Guide screen's prepared rows, texts, logos and scroll position, kept between visits. */
    internal val screenCache = GuideScreenCache()
    @Volatile private var lastKey: GuideLoad.Key? = null
    @Volatile private var lastSignal: GuideLoad.Signal? = null
    // The per-feed stored programme counts Room already observes (summed): a cheap "guide data changed" signal.
    @Volatile private var dataSignal: Long? = null

    /** Called by the Guide screen when it opens, before [load]. */
    fun onGuideOpened() = timing.open()

    // 4.6.0: D-pad activity in the guide; the background window preload waits while it is recent.
    private val inputGate = GuideInputGate()

    /** Called by the Guide screen on each key press in the grid. */
    fun noteGuideInput() = inputGate.note()

    // Whether the Guide screen is on screen. The ViewModel is activity-scoped and outlives the screen;
    // data-change reloads are skipped while it is hidden because the screen reloads on every open anyway.
    private val screenVisible = MutableStateFlow(false)

    /** Frees the loaded guide window; the next load() re-reads it from the database. */
    private fun releaseGridCache() {
        loadJob?.cancel()
        backfillJob?.cancel()
        rowCache.clear()
        shiftedRowCache.clear()
        cachedWindow = null
        coverage = null
        preloadProgress.clear()
        lastStored = -1
        lastKey = null
        guideKeyCache.clear()
        _cacheRevision.value++
    }

    /** Called by the Guide screen as it enters / leaves composition. */
    fun setScreenVisible(visible: Boolean) {
        screenVisible.value = visible
    }

    // This profile's customizations — shared by the Guide picker, guide rows, and manual EPG match.
    // It must be initialized before guideCategories (Kotlin property initializers run top-to-bottom).
    private val custom: StateFlow<SectionCustomizations> = settings.activeProfileId.distinctUntilChanged()
        .currentOnly(owner = { it }, none = SectionCustomizations()) { pid -> if (pid < 0) flowOf(SectionCustomizations()) else customize.observe(pid, MediaType.LIVE) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, SectionCustomizations())

    /** Global guide shift in minutes; a per-channel override in [custom] wins over it. */
    private val epgOffset: StateFlow<Int> = settings.epgOffsetMinutes
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    /** Guide category filter: null = all channels, otherwise a provider/custom stable key. */
    private val _categoryFilter = MutableStateFlow<String?>(null)
    val categoryFilter: StateFlow<String?> = _categoryFilter.asStateFlow()

    /** Guide → More → Show all channels: include rows whose loaded window has no programmes. */
    private val _showAllChannels = MutableStateFlow(false)
    val showAllChannels: StateFlow<Boolean> = _showAllChannels.asStateFlow()
    fun setShowAllChannels(show: Boolean) { _showAllChannels.value = show }

    /** Live categories for the active profile — drives the guide's "Category" picker. Applies the
     *  profile's Live customizations like the Live TV rail does: hidden categories stay out of the
     *  picker, renames show, manually reordered categories stay pinned first. */
    val guideCategories: StateFlow<List<GuideCategory>> =
        currentProfileSources(settings, sourceDao)
            .currentOnly(owner = { it.profileId }, none = emptyList()) { aps ->
                if (aps.sources.isEmpty()) flowOf(emptyList())
            else combine(categoryDao.observe(aps.liveSourceIds, MediaType.LIVE), settings.sortLive, custom, profileDao.observeById(aps.profileId)) { cats, sort, cust, profile ->
                // Mirror Live TV: hidden filtered + renames + pinned order; A–Z sorts the rest.
                val visibleCats = if (profile?.isKids != false) {
                    cats.filterNot { tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(it.name) }
                } else cats
                val visibleCustoms = if (profile?.isKids != false) {
                    cust.customCategories.filterNot { tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(it.name) }
                } else cust.customCategories
                visibleCats.applyCustomizationsWithCustoms(
                    cust,
                    visibleCustoms,
                    alphaRest = sort == SettingsRepository.SortMode.ALPHA,
                    ).map { entry ->
                        GuideCategory(
                            key = entry.key,
                            name = entry.displayName,
                            categoryId = entry.categoryId,
                            customId = entry.customId,
                        )
                    }
                }
            }
            .stateIn(viewModelScope, whileProfileShown(settings.activeProfileId), emptyList())

    /**
     * 4.6.0: the grid's category dot colours by category id, worked out off the main thread once per category
     * list. The Guide built this map in its first composition, classifying every live category (adult-content
     * check, genre keywords): on the onn that was the largest single cost of the 2.9 s Guide open.
     */
    val guideCategoryDots: StateFlow<Map<Long, androidx.compose.ui.graphics.Color>> = guideCategories
        .map { GuideCategoryDots.of(it) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** The customer picked [categoryKey] (null = All) in the Guide's picker: shown now and remembered for this profile. */
    fun setCategoryFilter(categoryKey: String?) {
        _categoryFilter.value = categoryKey
        viewModelScope.launch { settings.setLastGuideCategory(settings.activeProfileId.first(), categoryKey.orEmpty()) }
    }

    /**
     * WP-D (OwnTV 5.2.3 audit, from OwnTV Core 7275cd1b): the Guide opens on the category this profile last picked,
     * not always on All. When the Guide is created and after every profile change ([endForProfileChange]), for the
     * profile active then; only if that profile's category list (already filtered for it, so nothing a Kids profile
     * may not see) still offers it, only while the same profile is active, and only if nothing was picked meanwhile.
     * A newer call replaces a running one, so the profile stored last wins.
     */
    private fun restoreGuideCategoryOnOpen() {
        categoryRestore?.cancel()
        categoryRestore = viewModelScope.launch {
            val pid = settings.activeProfileId.first()
            if (pid < 0) return@launch
            val stored = settings.lastGuideCategory(pid).takeIf { it.isNotBlank() } ?: return@launch
            val cats = guideCategories.first { it.isNotEmpty() }
            if (_categoryFilter.value == null && settings.activeProfileId.first() == pid &&
                GuideCategoryMemory.restorable(stored, cats.map { it.key })
            ) {
                _categoryFilter.value = stored
            }
        }
    }

    private val _state = MutableStateFlow(EpgUiState())
    val state: StateFlow<EpgUiState> = _state.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    // Per-row programme cache (epg key → programmes in the current window). Rows re-read it instantly
    // when scrolled back into view; cleared whenever the window/data reloads.
    private val rowCache = java.util.concurrent.ConcurrentHashMap<String, List<EpgProgrammeEntity>>()
    // Phase 4C: the ids the rows read with, set before any list is shown (see GuideRowSources).
    private val rowSources = GuideRowSources()
    // Phase 4C: the guide keys that have programmes, kept while the stored guide is unchanged.
    private val guideKeyCache = GuideKeyCache()
    // The window the rowCache was filled for — re-batch only when it actually changes (a sort/filter change
    // keeps the same window, so the cache stays valid and we skip the reload entirely).
    @Volatile private var cachedWindow: Pair<Long, Long>? = null
    @Volatile private var lastStored = -1 // stored programme count the cache was built from (data-change guard)
    // 4.6.0: what rowCache holds IN FULL — every programme overlapping [from, to) of these sources, for this
    // stored guide — so a half-hour window move can keep it and read only what the window gained.
    private data class Coverage(val ids: List<Long>, val from: Long, val to: Long, val stored: Int, val maxProgrammeId: Long)
    @Volatile private var coverage: Coverage? = null
    // 4.6.0: the pages of an interrupted window preload, continued by the next load of the same window.
    private val preloadProgress = GuideWindowProgress<EpgProgrammeEntity>()
    // Bumped when the background catch-up lookback (pass 2) merges into rowCache, so visible rows re-read it.
    private val _cacheRevision = MutableStateFlow(0)
    val cacheRevision: StateFlow<Int> = _cacheRevision.asStateFlow()

    // Rows whose guide is shifted can't share the batch cache — their window is a different slice of
    // stored time — so they get their own cache, keyed "<epg key>|<minutes>". Empty unless the user
    // has actually set an offset, which keeps the normal guide exactly as fast as before.
    private val shiftedRowCache = java.util.concurrent.ConcurrentHashMap<String, List<EpgProgrammeEntity>>()

    /** Minutes this channel's guide is shifted by (per-channel override, else the global offset). */
    private fun shiftFor(channel: ChannelEntity): Int =
        tv.own.owntv.core.epg.EpgShift.minutesFor(custom.value, channel, epgOffset.value)

    /**
     * Whether [channel]'s row has programmes in the loaded window: null while unknown (its guide isn't
     * read yet, or no batch load backs the cache, e.g. during an EPG import), so it is never hidden early.
     */
    /**
     * Phase 10O (B4): nothing of the guide is loaded yet (first open). [hasGuideInWindow] then answers false for a
     * channel without a guide key and null (unknown) for every other, so the screen can keep exactly those channels
     * without asking 19k times on the main thread.
     */
    fun guideFilterInert(): Boolean = cachedWindow == null && rowCache.isEmpty() && shiftedRowCache.isEmpty()

    fun hasGuideInWindow(channel: ChannelEntity): Boolean? {
        cachedProgrammes(channel)?.let { return it.isNotEmpty() }
        if (channel.epgChannelId.isNullOrBlank()) return false
        // The batch load covers every unshifted guide key in the forward window: absent means empty.
        return if (cachedWindow != null && shiftFor(channel) == 0) false else null
    }

    /** Synchronous cache peek — lets a re-composed row render instantly without a loading flash. */
    fun cachedProgrammes(channel: ChannelEntity): List<EpgProgrammeEntity>? {
        val key = channel.epgChannelId?.trim()?.lowercase() ?: return null
        val shift = shiftFor(channel)
        return if (shift == 0) rowCache[key] else shiftedRowCache["$key|$shift"]
    }

    /** Lazily loads one row's programmes (indexed query + cache) as the row scrolls into view. */
    suspend fun programmesFor(channel: ChannelEntity): List<EpgProgrammeEntity> {
        val key = channel.epgChannelId?.trim()?.lowercase() ?: return emptyList()
        // Not known yet: answer empty WITHOUT caching it, so the row reads again once they are (Phase 4C).
        if (!rowSources.canQuery()) return emptyList()
        val sourceIds = rowSources.ids
        val s = _state.value
        val shift = shiftFor(channel)
        if (shift != 0) {
            val cacheKey = "$key|$shift"
            shiftedRowCache[cacheKey]?.let { return it }
            val from = tv.own.owntv.core.epg.EpgShift.toStored(s.windowStart, shift)
            val to = tv.own.owntv.core.epg.EpgShift.toStored(s.windowEnd, shift)
            val shifted = epgDao.programmeSummariesForChannel(sourceIds, key, from, to)
                .map { tv.own.owntv.core.epg.EpgShift.apply(it, shift) }
            shiftedRowCache[cacheKey] = shifted
            return shifted
        }
        rowCache[key]?.let { return it }
        val list = epgDao.programmeSummariesForChannel(sourceIds, key, s.windowStart, s.windowEnd)
        rowCache[key] = list
        return list
    }

    /** Synopsis for one programme, fetched on demand for the detail dialog (the grid load drops it). */
    suspend fun programmeDescription(programmeId: Long): String? =
        runCatching { epgDao.programmeDescription(programmeId) }.getOrNull()

    /**
     * Load the whole guide window in id-keyset pages (each bounded so it fits a single CursorWindow),
     * grouped by EPG channel id with every row list ordered by start time for the grid. A big lineup
     * returns far more rows than one ~2 MB window holds, so it MUST be paged. Runs off the main thread.
     */
    private suspend fun loadWindowGrouped(key: GuideWindowProgress.Key): Map<String, List<EpgProgrammeEntity>> =
        withContext(Dispatchers.Default) {
            // 4.6.0: one run at a time, continuing the pages an interrupted run of the same read left.
            preloadProgress.lock.withLock {
                val run = preloadProgress.resume(key)
                while (true) {
                    inputGate.awaitQuiet()
                    val page = epgDao.programmesInWindowPage(key.sourceIds, key.from, key.to, run.afterId, EPG_WINDOW_PAGE)
                    if (page.isEmpty()) break
                    run.add(page, page.last().id)
                    if (page.size < EPG_WINDOW_PAGE) break
                }
                preloadProgress.finished(run)
                run.rows.groupBy { it.epgChannelId }.mapValues { (_, v) -> v.sortedBy { it.startMs } }
            }
        }

    /** 4.6.0: what a moved window gained: the programmes of [keys] starting in [from, to) (GuideWindowMove). */
    private suspend fun loadWindowTopUp(ids: List<Long>, keys: Set<String>, from: Long, to: Long): Map<String, List<EpgProgrammeEntity>> =
        withContext(Dispatchers.Default) {
            val all = ArrayList<EpgProgrammeEntity>()
            for (chunk in keys.toList().chunked(GuideChannelQuery.CHUNK)) {
                inputGate.awaitQuiet()
                all += epgDao.programmesStartingIn(ids, chunk, from, to)
            }
            all.groupBy { it.epgChannelId }.mapValues { (_, v) -> v.sortedBy { it.startMs } }
        }

    /**
     * Phase 10N: the profile is changing. The list on screen, everything kept for the next visit and the match
     * suggestions go, and a load still running for the previous profile is dropped (see [transitions] in [load]).
     * It used to stay until the next profile's own load had finished.
     */
    private fun endForProfileChange() {
        categoryJob?.cancel()
        // WPF-D1: the outgoing profile's category leaves with it; the incoming one gets its own back below.
        categoryRestore?.cancel()
        _categoryFilter.value = null
        releaseGridCache()
        lastBase = null
        lastSignal = null
        lastTunedChannelId = null
        _review.value = emptyList()
        _matchSummary.value = null
        _state.value = EpgUiState()
        if (screenVisible.value) load()
        restoreGuideCategoryOnOpen()
    }

    init {
        transitions.onChange(viewModelScope, clear = ::endForProfileChange)
        restoreGuideCategoryOnOpen()
        // Re-filter the grid as the user types (DB-level, so it searches ALL guide channels, not
        // just the visible rows). drop(1): the screen triggers the initial load itself.
        _query
            .drop(1)
            .debounce(300)
            .distinctUntilChanged()
            .onEach { load() }
            .launchIn(viewModelScope)
        // Reload the guide when its own sort, or (for the LIVE_TV mode) the Live sort, changes.
        // drop(1): the screen triggers the initial load itself.
        settings.sortGuide
            .drop(1)
            .distinctUntilChanged()
            .onEach { load() }
            .launchIn(viewModelScope)
        // Category filter changes (#8): re-filter the last list when possible, else reload.
        _categoryFilter
            .drop(1)
            .distinctUntilChanged()
            .onEach { applyCategoryChange() }
            .launchIn(viewModelScope)
        settings.sortLive
            .drop(1)
            .distinctUntilChanged()
            .onEach { if (settings.sortGuide.first() == SettingsRepository.GuideSort.LIVE_TV) load() }
            .launchIn(viewModelScope)
        // Reload the guide when the active-playlist filter (Settings "Default" / Browse picker) changes,
        // so the grid narrows to the chosen playlist's channels (or back to all). drop(1): initial load
        // is triggered by the screen.
        settings.defaultSourceId
            .drop(1)
            .distinctUntilChanged()
            .onEach { load() }
            .launchIn(viewModelScope)
        // Reload when the stored guide data changes — but never mid-import. An EPG sync writes a batch every
        // few seconds; reloading the whole window after each one stacked full copies of the guide in memory
        // and crashed the app (OutOfMemoryError) while the user browsed during a long sync. A sync causes
        // exactly one reload when it finishes, and only while the Guide is actually on screen (it reloads
        // itself on the next open otherwise).
        // Phase 10O: the count itself is observed only while no bulk guide write runs. Room re-runs an observed
        // COUNT after every committed batch; on the onn each run took 12-17 s, so a reader always held an old
        // snapshot, the WAL could never restart, and it grew to 3.5 GB and filled the device.
        guideProgrammeCount(
            ids = epgSourceStore.sources.map { sources -> sources.map { it.id } },
            writesIdle = epgRepository.guideWritesIdle,
            count = epgDao::countForSource,
        )
            .onEach { dataSignal = it.toLong() }
            .let { counts -> guideReloadTriggers(counts, epgActivity.active.map { it.isEmpty() }, GUIDE_DATA_SETTLE_MS) }
            .onEach { if (screenVisible.value) load() }
            .launchIn(viewModelScope)
        // While an EPG sync runs and the guide is off screen, drop its programme cache. On a big lineup
        // that cache is the whole guide window (hundreds of thousands of rows) and, kept alongside a
        // running import, it left only a few MB of a TV box's heap. The data is stale during a sync
        // anyway, and the screen reloads the window on its next open.
        combine(screenVisible, epgActivity.active.map { it.isNotEmpty() }) { visible, syncing -> !visible && syncing }
            .distinctUntilChanged()
            .onEach { release -> if (release) releaseGridCache() }
            .launchIn(viewModelScope)
        // 4.6.0: and under real memory pressure while the guide is off screen (GuideMemoryPressure).
        GuideMemoryPressure.events
            .onEach { if (!screenVisible.value) releaseGridCache() }
            .launchIn(viewModelScope)
    }

    /** The Guide's current sort, for the header button. */
    val sortGuide: StateFlow<SettingsRepository.GuideSort> = settings.sortGuide
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.GuideSort.LIVE_TV)

    /** Cycle the Guide sort: A–Z → Provider → Live TV → Catch-up → … (Catch-up only when one exists). */
    fun cycleGuideSort() {
        viewModelScope.launch {
            val modes = SettingsRepository.GuideSort.entries
                .filter { it != SettingsRepository.GuideSort.CATCHUP || _state.value.catchupCount > 0 }
                .filter { it != SettingsRepository.GuideSort.FAVORITES || _state.value.favoriteCount > 0 }
            val cur = modes.indexOf(sortGuide.value).let { if (it < 0) 0 else it }
            settings.setSortGuide(modes[(cur + 1) % modes.size])
        }
    }

    fun setQuery(q: String) {
        _query.value = q
    }

    /** The channel last tuned from the guide — the screen refocuses its row after fullscreen exits. */
    var lastTunedChannelId: Long? = null
        private set

    /** Record that this channel was tuned from the guide, so focus returns to its row on Back.
     *  Call this before delegating playback to liveVm, so lastTunedChannelId is set correctly. */
    fun noteChannelTuned(channel: ChannelEntity) {
        lastTunedChannelId = channel.id
    }

    // Two more live-start paths used to live here — a `play(channel)` that tuned a Guide channel
    // straight on mpv, and a `playCatchup(...)` that opened the archive itself. Both bypassed the
    // ExoPlayer-first ladder, the per-channel engine pin and the learned decode quirks, and `play()`
    // also recorded its own history row. They were unreachable (the shell always supplies the
    // callbacks), so EpgScreen now REQUIRES them and these copies are gone: LiveViewModel is the one
    // place a live channel or an archive programme starts. `playCatchupExternal` below is different —
    // it hands the URL to another app, so it stays.

    /** Which player takes a catch-up archive — read by the Guide's programme dialog to route itself. */
    val catchupPlayer: StateFlow<SettingsRepository.CatchupPlayer> = settings.catchupPlayer
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.CatchupPlayer.INTERNAL)

    /** Phase 10O: the live rule every other live and catch-up start asks (see [tv.own.owntv.core.content.LivePlaybackAccess]). */
    private val livePlaybackAccess = tv.own.owntv.core.content.LivePlaybackAccess(
        { currentProfileId() }, channelDao, sourceDao,
        tv.own.owntv.features.home.HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao),
    )

    /**
     * Hand an archive programme to an external app (VLC, MX Player) instead of the in-app player. Phase 10O: it asked
     * only the Kids adult rule, not hidden channels and categories or playlist ownership. Nothing can be stopped once
     * the other app has the link, so the rule is asked before the link is looked up and again right before the launch.
     */
    fun playCatchupExternal(channel: ChannelEntity, programme: EpgProgrammeEntity) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            livePlaybackAccess.authorize(channel) ?: return@launch
            val url = withContext(kotlinx.coroutines.Dispatchers.IO) { catchupUrlFor(channel, programme) }
            if (epoch != transitions.epoch) return@launch // neither the link nor "unavailable" is the new profile's
            if (url == null) {
                _matchSummary.value = EpgMatchSummary.CatchupUnavailable
                return@launch
            }
            val sourceUa = withContext(kotlinx.coroutines.Dispatchers.IO) { sourceDao.getById(channel.sourceId)?.userAgent }
            livePlaybackAccess.authorize(channel) ?: return@launch // the rules changed during the lookup
            if (epoch != transitions.epoch) return@launch // the profile changed during the lookup
            externalPlayerLauncher.launch(
                url = url,
                title = channel.name,
                subtitle = programme.title,
                userAgent = sourceUa,
                httpHeaders = channel.httpHeaders,
            )
        }
    }

    /** Build the catch-up URL for a [programme] on [channel], or null if the provider can't serve it. */
    private suspend fun catchupUrlFor(channel: ChannelEntity, programme: EpgProgrammeEntity): String? {
        val source = sourceDao.getById(channel.sourceId) ?: return null
        // Stalker archive URLs are minted per-play via create_link (Phase E §5.6); the others are
        // pure string templates handled by CatchupUrl.
        if (source.type == SourceType.STALKER) {
            return channel.remoteId?.let { rid ->
                runCatching { streamUrlResolver.resolveCatchup(source, rid, programme.startMs, programme.stopMs) }
                    .onFailure { SafeLog.w("EpgViewModel", "Stalker catch-up resolve failed channelId=${channel.id}", it) }
                    .getOrNull()
            }
        }
        return CatchupUrl.forSource(channel, programme, source, settings.resolveCatchupTimeZone(), xtream)
    }

    /** True when a programme can be played from the archive: a catch-up channel, already started, and
     *  still inside the channel's archive window. The Guide gates its "Watch from start" button on this. */
    fun canCatchup(channel: ChannelEntity, programme: EpgProgrammeEntity, now: Long): Boolean =
        GuideNav.canCatchup(channel, programme, now)

    /** Live channels this profile has favourited — so the Guide can show/toggle a channel's star. */
    val favoriteChannelIds: StateFlow<Set<Long>> = settings.activeProfileId.distinctUntilChanged()
        .currentOnly(owner = { it }, none = emptyList()) { pid -> if (pid < 0) flowOf(emptyList()) else favoriteDao.observeFavoriteIds(pid, MediaType.LIVE) }
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Add/remove a channel from Favourites directly from the Guide (channel long-press / detail). */
    fun toggleFavoriteChannel(channel: ChannelEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            if (favoriteChannelIds.value.contains(channel.id)) {
                favoriteDao.remove(pid, MediaType.LIVE, channel.id)
            } else {
                favoriteDao.add(tv.own.owntv.core.database.entity.FavoriteEntity(profileId = pid, mediaType = MediaType.LIVE, itemId = channel.id))
            }
            // The "Favorites" guide sort shows only favourited channels — refresh it to match.
            if (settings.sortGuide.first() == SettingsRepository.GuideSort.FAVORITES) load()
        }
    }

    /** The channel's current manual EPG match (or null if auto-matched). */
    fun currentEpgMatch(channel: ChannelEntity): String? = custom.value.epgMatches[CustomizeKeys.channel(channel)]

    /** The channel's own guide shift in minutes, or null when it follows the global offset. */
    fun currentEpgShift(channel: ChannelEntity): Int? =
        tv.own.owntv.core.epg.EpgShift.overrideFor(custom.value, channel)

    /** The global guide shift — the per-channel dialog's "follow global" default. */
    fun globalEpgShift(): Int = epgOffset.value

    /** Shift this channel's guide by [minutes] (null → follow the global offset), then refresh. */
    fun setEpgShift(channel: ChannelEntity, minutes: Int?) {
        viewModelScope.launch {
            val pid = settings.activeProfileId.first()
            val key = CustomizeKeys.channel(channel)
            customize.setEpgShift(pid, MediaType.LIVE, key, minutes)
            // Rows re-read the shift from `custom` — wait for the DataStore edit to land there first,
            // or the refresh below can still render with the old offset.
            kotlinx.coroutines.withTimeoutOrNull(1_000) { custom.first { it.epgShifts[key]?.toIntOrNull() == minutes } }
            shiftedRowCache.clear()
            _cacheRevision.value++ // visible rows re-read with the new shift
        }
    }

    /** Set/clear a channel's manual EPG match (null clears → auto-match), then reload the guide. */
    fun setEpgMatch(channel: ChannelEntity, epgChannelId: String?) {
        viewModelScope.launch {
            val pid = settings.activeProfileId.first()
            customize.setEpgMatch(pid, MediaType.LIVE, CustomizeKeys.channel(channel), epgChannelId)
            if (epgChannelId != null) fillMatchedInBackground(listOf(epgChannelId)) else load()
        }
    }

    /** Fill in matched channels' programmes from the cached XMLTV (no network) and refresh the guide — in the
     *  BACKGROUND so the match action/spinner returns instantly and doesn't wait on a full cache re-parse. */
    private fun fillMatchedInBackground(epgIds: Collection<String>) {
        viewModelScope.launch {
            val ids = epgIds.map { it.trim().lowercase() }.filterTo(HashSet()) { it.isNotBlank() }
            if (ids.isEmpty()) return@launch
            // One cache pass for the whole set; only re-sync over the network if the cache is gone/stale
            // (returns false when it held none of the matched channels' programmes).
            val handled = runCatching { epgRepository.storeProgrammesForIdsFromCache(ids) }.getOrDefault(false)
            if (!handled) runCatching { refreshAllEpgFromNetwork() }
            load()
            // Single-channel match (manual pick / review Accept / single auto-match): if the feed has no
            // current-or-upcoming programmes for it, its guide row will be empty even though the match
            // succeeded — say so, instead of leaving the user staring at a blank row (the provider simply
            // hasn't published a current schedule for that channel).
            if (ids.size == 1) {
                val upcoming = runCatching { epgDao.countUpcomingForChannel(ids.first(), System.currentTimeMillis()) }.getOrDefault(1)
                if (upcoming == 0) {
                    _matchSummary.value = EpgMatchSummary.MatchedNoProgrammes
                }
            }
        }
    }


    private suspend fun refreshAllEpgFromNetwork() {
        val pid = settings.activeProfileId.first()
        if (pid >= 0) sourceRepository.observeSources(pid).first().forEach { runCatching { epgRepository.refresh(it) } }
        epgSourceStore.getAll().forEach { src ->
            runCatching {
                epgRepository.refreshUrl(src.id, src.url, src.userAgent, onSuccess = { epgSourceStore.setSynced(src.id, System.currentTimeMillis(), null) })
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        }
    }

    // ---- Smart EPG matching (#13): scan channels with no working guide and match them by name ----

    /** A proposed EPG match for a channel that didn't auto-resolve confidently enough to apply. */
    data class EpgMatchSuggestion(
        val channel: ChannelEntity,
        val epgChannelId: String,
        val epgName: String?,
        val score: Double,
    )

    private val _matching = MutableStateFlow(false)
    val matching: StateFlow<Boolean> = _matching.asStateFlow()

    /** Low-confidence suggestions awaiting the user's accept/skip (high-confidence ones auto-apply). */
    private val _review = MutableStateFlow<List<EpgMatchSuggestion>>(emptyList())
    val review: StateFlow<List<EpgMatchSuggestion>> = _review.asStateFlow()

    /** One-line outcome of the last auto-match run, shown as a transient banner. */
    private val _matchSummary = MutableStateFlow<EpgMatchSummary?>(null)
    val matchSummary: StateFlow<EpgMatchSummary?> = _matchSummary.asStateFlow()

    /**
     * Scan every channel that has no working guide (no manual match and its tvg-id isn't in the EPG
     * feed), match it by name, auto-apply high-confidence hits and queue the rest for review.
     */
    fun autoMatchEpg() {
        if (_matching.value) return
        val epoch = transitions.epoch
        viewModelScope.launch {
            _matching.value = true
            try {
                val pid = settings.activeProfileId.first()
                val playlistIds = if (pid < 0) emptyList() else sourceRepository.observeSources(pid).first().map { it.id }
                if (playlistIds.isEmpty()) { _matchSummary.value = EpgMatchSummary.AddPlaylist; return@launch }
                val ids = playlistIds + epgSourceStore.getAll().map { it.id }
                val cust = customize.observe(pid, MediaType.LIVE).first()

                val candidates = epgDao.listEpgChannels(ids, "", MAX_EPG_CANDIDATES)
                if (candidates.isEmpty()) { _matchSummary.value = EpgMatchSummary.NoData; return@launch }
                val knownIds = candidates.mapTo(HashSet()) { it.epgChannelId.trim().lowercase() }

                val (applied, review, appliedIds) = withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val prepared = tv.own.owntv.core.epg.EpgMatcher.prepare(
                        candidates.map { tv.own.owntv.core.epg.EpgMatcher.Candidate(it.epgChannelId, it.displayName) },
                    )
                    val unmatched = channelDao.allForSources(playlistIds, MAX_CHANNELS).filter { ch ->
                        val key = CustomizeKeys.channel(ch)
                        if (key in cust.epgMatches || key in cust.hiddenItems) return@filter false // already matched/hidden
                        val tvg = ch.epgChannelId?.trim()?.lowercase()
                        tvg.isNullOrEmpty() || tvg !in knownIds // anything else already has a working guide
                    }
                    val best = tv.own.owntv.core.epg.EpgMatcher.bestEpgMatchBulk(unmatched.map { it.name }, prepared)
                    var applied = 0
                    val toApply = mutableListOf<Pair<String, String>>() // key -> epgId
                    val review = mutableListOf<EpgMatchSuggestion>()
                    for ((ch, match) in unmatched.zip(best)) {
                        if (match == null) continue
                        if (match.score >= tv.own.owntv.core.epg.EpgMatcher.AUTO_THRESHOLD) {
                            toApply.add(CustomizeKeys.channel(ch) to match.epgChannelId)
                            applied++
                        } else {
                            review.add(EpgMatchSuggestion(ch, match.epgChannelId, match.displayName, match.score))
                        }
                    }
                    // Persist the confident matches (DataStore writes are cheap but do them off the scan).
                    for ((key, epgId) in toApply) customize.setEpgMatch(pid, MediaType.LIVE, key, epgId)
                    Triple(applied, review.sortedByDescending { it.score }, toApply.map { it.second })
                }

                if (epoch != transitions.epoch) return@launch // the suggestions are the previous profile's
                _review.value = review
                _matchSummary.value = if (applied == 0 && review.isEmpty()) {
                    EpgMatchSummary.AllMatched
                } else {
                    EpgMatchSummary.AutoMatched(applied, review.size)
                }
                if (applied > 0) fillMatchedInBackground(appliedIds) // off the spinner — fills in shortly after
            } finally {
                _matching.value = false
            }
        }
    }

    /**
     * Auto-match a SINGLE channel by name (Guide long-press → "Auto-match"). Surfaces the best candidate
     * in the same review dialog (one entry, so no accept/skip-all) for the user to accept or skip, rather
     * than applying silently — or reports none found.
     */
    fun autoMatchOne(channel: ChannelEntity) {
        if (_matching.value) return
        val epoch = transitions.epoch
        viewModelScope.launch {
            _matching.value = true
            try {
                val pid = settings.activeProfileId.first()
                val playlistIds = if (pid < 0) emptyList() else sourceRepository.observeSources(pid).first().map { it.id }
                val ids = playlistIds + epgSourceStore.getAll().map { it.id }
                val candidates = epgDao.listEpgChannels(ids, "", MAX_EPG_CANDIDATES)
                if (candidates.isEmpty()) { _matchSummary.value = EpgMatchSummary.NoData; return@launch }
                val best = withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val prepared = tv.own.owntv.core.epg.EpgMatcher.prepare(
                        candidates.map { tv.own.owntv.core.epg.EpgMatcher.Candidate(it.epgChannelId, it.displayName) },
                    )
                    tv.own.owntv.core.epg.EpgMatcher.bestEpgMatchPrepared(channel.name, prepared)
                }
                if (epoch != transitions.epoch) return@launch
                if (best == null) {
                    _matchSummary.value = EpgMatchSummary.NoMatch(channel.name)
                } else {
                    // Show it in the review dialog (accept/skip) instead of applying silently. acceptSuggestion
                    // persists the match + fills the guide; dismissSuggestion just drops it.
                    _review.value = listOf(EpgMatchSuggestion(channel, best.epgChannelId, best.displayName, best.score))
                }
            } finally {
                _matching.value = false
            }
        }
    }

    /** Accept a reviewed suggestion → persist the match and drop it from the review list. */
    fun acceptSuggestion(s: EpgMatchSuggestion) {
        viewModelScope.launch {
            val pid = settings.activeProfileId.first()
            customize.setEpgMatch(pid, MediaType.LIVE, CustomizeKeys.channel(s.channel), s.epgChannelId)
            _review.value = _review.value.filterNot { it.channel.id == s.channel.id }
            fillMatchedInBackground(listOf(s.epgChannelId))
        }
    }

    /** Skip a suggestion without matching it (just remove it from the review list). */
    fun dismissSuggestion(s: EpgMatchSuggestion) {
        _review.value = _review.value.filterNot { it.channel.id == s.channel.id }
    }

    /** Accept every remaining suggestion at once, then clear the review list and reload the guide. */
    fun acceptAllSuggestions() {
        val all = _review.value
        if (all.isEmpty()) return
        viewModelScope.launch {
            val pid = settings.activeProfileId.first()
            for (s in all) customize.setEpgMatch(pid, MediaType.LIVE, CustomizeKeys.channel(s.channel), s.epgChannelId)
            _review.value = emptyList()
            fillMatchedInBackground(all.map { it.epgChannelId })
        }
    }

    /** Close the review list / clear the summary banner. */
    fun clearReview() {
        _review.value = emptyList()
        _matchSummary.value = null
    }

    // A guide-local `zap(delta)` used to live here, stepping the guide list and calling the deleted
    // `play()`. It was already unreachable: a Guide tune goes through LiveViewModel.watchFromGuide,
    // which sets the shell's zapSource to LIVE_TV, so CH+/CH- always used LiveViewModel.zap — the one
    // with the ExoPlayer ladder, the pending-tune anchor and the bounded rebuild.

    /**
     * A category change: filter the last full list in memory (milliseconds on 11k channels), keeping the
     * cache and any running catch-up back-fill. Falls back to [load] when there is no list to filter, a
     * full load is already running (it will apply the new category itself), or the category is custom.
     * Each change cancels the previous one, so a stale result can never replace a newer selection.
     */
    private fun applyCategoryChange() {
        val base = lastBase
        val category = _categoryFilter.value?.let { key -> guideCategories.value.firstOrNull { it.key == key } }
        val mode = GuideNav.categoryChange(
            hasLastList = base != null,
            fullLoadRunning = loadJob?.isActive == true,
            customCategory = category?.customId != null,
        )
        if (base == null || mode == GuideNav.CategoryChange.FULL_LOAD) {
            load()
            return
        }
        categoryJob?.cancel()
        val epoch = transitions.epoch
        categoryJob = viewModelScope.launch {
            if (currentProfileId() != base.profileId) {
                load()
                return@launch
            }
            if (epoch != transitions.epoch) return@launch
            _state.value = _state.value.copy(refreshing = true)
            val channels = withContext(Dispatchers.Default) {
                GuideNav.filterByCategory(base.sorted, null, category?.categoryId, category?.key) { ch ->
                    base.cust.movedFromOrigin[CustomizeKeys.channel(ch)]
                }
            }
            val message = when {
                channels.isEmpty() && base.query.isNotBlank() -> EpgMessage.NoChannelsForQuery(base.query)
                channels.isEmpty() -> EpgMessage.MismatchedIds
                else -> null
            }
            if (epoch != transitions.epoch) return@launch // the profile changed while it was filtered
            _state.value = _state.value.copy(channels = channels, message = message, refreshing = false)
            lastKey = lastKey?.copy(category = _categoryFilter.value)
        }
    }

    /** The live channel this profile watched most recently (from watch history), or null. */
    suspend fun lastWatchedChannelId(): Long? {
        val pid = currentProfileId() ?: return null
        return runCatching { historyDao.mostRecentItemId(pid, MediaType.LIVE) }.getOrNull()
    }

    /** What one load reads before its channel query (read together, see load()). */
    private class LoadInputs(
        val maxCatchupDays: Int,
        val cust: tv.own.owntv.core.customize.SectionCustomizations,
        val favoriteIds: Set<Long>,
        val sortLive: SettingsRepository.SortMode,
        val sortGuide: SettingsRepository.GuideSort,
        val maxProgrammeId: Long,
        val channelCount: Int,
    )

    /** What the Guide's rules need besides the customizations. Part of [GuideLoad.Key], so a kept list never outlives them. */
    private data class RuleInputs(val isKids: Boolean, val categories: List<tv.own.owntv.core.database.entity.CategoryEntity>)

    /**
     * Null when the profile is gone or these cannot be read: nothing may be listed then. The categories are read only
     * when something can depend on them.
     */
    private suspend fun ruleInputs(pid: Long, playlistIds: List<Long>, cust: SectionCustomizations): RuleInputs? = try {
        profileDao.getById(pid)?.let { profile ->
            val needed = profile.isKids || cust.hiddenCategories.isNotEmpty()
            RuleInputs(profile.isKids, if (needed) categoryDao.observe(playlistIds, MediaType.LIVE).first() else emptyList())
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        tv.own.owntv.core.diagnostics.SafeLog.w("EpgViewModel", "guide rules unavailable; failing closed", e)
        null
    }

    /** One load's channel list, with the counts shown beside it. */
    private class BuiltList(val channels: List<ChannelEntity>, val catchupCount: Int, val favoriteIds: Set<Long>)

    /**
     * The guide's channels, as `ChannelDao.channelsWithGuide` returns them, without its cost (Phase 4C).
     * That one query returned ~19k full rows; SQLite re-ran it, with its scan of ~2.1M programmes, for every
     * CursorWindow it filled (7 on the onn). Here: the guide keys once (kept while the guide is unchanged),
     * the ordered candidates as narrow rows (one window), the matching ids picked in Kotlin, then the full
     * rows by primary key in window-sized chunks.
     */
    private suspend fun guideChannels(ids: List<Long>, query: String, signal: GuideLoad.Signal, importRunning: Boolean): List<ChannelEntity> {
        val keys = guideKeyCache.get(ids, signal, importRunning) ?: epgDao.guideKeys(ids).toHashSet().also {
            guideKeyCache.put(ids, signal, importRunning, it)
            timing.mark("guide keys read (${it.size})")
        }
        val candidates = channelDao.guideCandidates(ids, query)
        val wanted = withContext(Dispatchers.Default) { GuideChannelQuery.select(candidates, keys, MAX_CHANNELS) }
        val rows = ArrayList<ChannelEntity>(wanted.size)
        for (chunk in GuideChannelQuery.chunks(wanted)) rows += channelDao.byIds(chunk)
        return GuideChannelQuery.inOrder(wanted, rows) { it.id }
    }

    fun load() {
        loadJob?.cancel()
        backfillJob?.cancel()
        categoryJob?.cancel()
        val epoch = transitions.epoch
        loadJob = viewModelScope.launch {
            // Show the spinner only on the FIRST load. The EpgViewModel is shared, so on re-entry the guide
            // is already populated — keep the existing list on screen and refresh it silently, so opening the
            // Guide menu is instant instead of flashing a spinner and re-rendering from scratch every time.
            // (`refreshing` lets the screen show that a reload is under way without hiding the list.)
            if (_state.value.channels.isEmpty()) _state.value = _state.value.copy(loading = true, message = null)
            else _state.value = _state.value.copy(refreshing = true)
            timing.mark("load start")
            val pid = currentProfileId()
            if (pid == null) {
                _state.value = EpgUiState(
                    loading = false,
                    message = EpgMessage.CreateProfile,
                    hasEpgSources = epgSourceStore.getAll().isNotEmpty(),
                )
                return@launch
            }
            val playlistIds = activeSourceIds(settings, sourceDao, pid, MediaType.LIVE)
            val epgIds = epgSourceStore.getAll().map { it.id }
            // Channels come from the playlists; guide data is matched from BOTH the playlists' own EPG
            // (kept for compatibility) and the standalone EPG sources — by epgChannelId across all ids.
            val ids = playlistIds + epgIds

            if (playlistIds.isEmpty()) {
                _state.value = EpgUiState(loading = false, message = EpgMessage.AddPlaylist)
                return@launch
            }
            // Phase 4C: the rows get their playlist ids BEFORE any list is shown (Phase 4B set them after the
            // stored count, so the first visible rows read `sourceId IN ()` and stayed empty). New sources
            // make the row caches stale.
            val sourcesChanged = rowSources.prepare(ids)
            if (sourcesChanged) {
                cachedWindow = null
                coverage = null
                rowCache.clear()
                shiftedRowCache.clear()
            }

            val now = System.currentTimeMillis()
            val nowAligned = now - (now % HALF_HOUR_MS) // align to the half hour
            // 4.6.0: the reads the channel query waits on are independent, so they run together (Room serves
            // reads from its pool). Phase 4C measured ~2.1 s of them back to back before the query.
            val inputs = kotlinx.coroutines.coroutineScope {
                val catchupDays = async { channelDao.maxCatchupDays(playlistIds) }
                val custAsync = async { customize.observe(pid, MediaType.LIVE).first() }
                val favAsync = async { favoriteDao.observeFavoriteIds(pid, MediaType.LIVE).first().toSet() }
                val sortLiveAsync = async { settings.sortLive.first() }
                val sortGuideAsync = async { settings.sortGuide.first() }
                val maxIdAsync = async { epgDao.maxProgrammeId() }
                val channelCountAsync = async { channelDao.countForSources(playlistIds) }
                LoadInputs(
                    catchupDays.await(), custAsync.await(), favAsync.await(), sortLiveAsync.await(),
                    sortGuideAsync.await(), maxIdAsync.await(), channelCountAsync.await(),
                )
            }
            timing.mark("inputs read")
            // When the profile has catch-up channels, extend the guide BACKWARD so archived programmes
            // are visible (and playable), bounded by both the archive depth and what EPG we retain.
            val maxCatchupDays = inputs.maxCatchupDays
            val lookbackMs = if (maxCatchupDays > 0)
                minOf(maxCatchupDays * DAY_MS, CATCHUP_LOOKBACK_CAP_MS) else 0L
            val windowStart = nowAligned - lookbackMs
            val windowEnd = nowAligned + GRID_HOURS * 60L * 60 * 1000

            // Respect customizations: hidden channels stay out of the guide, renames show.
            val cust = inputs.cust
            val q = _query.value.trim()
            val favoriteIdsEarly = inputs.favoriteIds
            val ruleInputs = ruleInputs(pid, playlistIds, cust)
            val key = GuideLoad.Key(
                profileId = pid, sourceIds = ids, query = q, category = _categoryFilter.value,
                sortLive = inputs.sortLive.name, sortGuide = inputs.sortGuide.name,
                favoriteIds = favoriteIdsEarly, customizations = cust, windowStart = windowStart,
                rules = ruleInputs,
            )
            val signal = GuideLoad.Signal(dataSignal, inputs.maxProgrammeId, inputs.channelCount)
            val importRunningAtOpen = epgActivity.active.value.isNotEmpty()
            if (GuideLoad.reuse(lastKey, key, lastSignal, signal, _state.value.channels.isNotEmpty(), importRunningAtOpen)) {
                // Nothing changed since the last load: the list and window cache on screen are current.
                _state.value = _state.value.copy(loading = false, refreshing = false, now = now)
                timing.mark("reused list on screen (no query)")
                return@launch
            }
            // Phase 10O (B3): the stored programme count (a full count, about 2.5 s on the onn) starts now, alongside the
            // keys and channel reads, instead of after the first rows are shown; the result is the same.
            val storedAsync = async { epgDao.countForSources(ids) }
            // Phase 4C: only the half-hour window moved: the same channel list, new programmes.
            val reuseList = GuideLoad.reuseList(lastKey, key, lastSignal, signal, _state.value.channels.isNotEmpty(), importRunningAtOpen)
            val built: BuiltList = if (reuseList) {
                timing.mark("channel list kept (window moved)")
                BuiltList(_state.value.channels, _state.value.catchupCount, favoriteIdsEarly)
            } else run {
                timing.mark("channel query start")
                val rawChannels = guideChannels(ids, q, signal, importRunningAtOpen)
                timing.mark("channel query end (${rawChannels.size} channels)")
                // Catch-up count comes from the playlist channels (the tv_archive flag), so it shows even
                // before any XMLTV guide is downloaded — it tells the user their provider supports catch-up.
                val catchupCount = channelDao.countCatchup(playlistIds)
                val favoriteIds = favoriteIdsEarly
                val sortLiveMode = inputs.sortLive
                val sortGuideMode = inputs.sortGuide
                // Hidden categories keep their channels out of the guide too (parity with Live TV), and a
                // filter pointing at a now-hidden category falls back to "All" instead of an empty grid.
                // Phase 10O: one rule, Live TV's, for every list. Custom categories used to skip the category part of
                // it, and a manual guide match could add a channel it had left out.
                val categoryFilter = _categoryFilter.value
                    ?.let { key -> guideCategories.value.firstOrNull { it.key == key } }
                val customMemberIds = categoryFilter?.customId
                    ?.let { customCategoryDao.itemIds(pid, MediaType.LIVE, it).toSet() }
                // Heavy work — filter hidden, apply renames + manual EPG matches, sort, category-filter — runs off
                // the main thread (#3/#5) so a 50k-channel playlist never freezes the UI building the guide list.
                val (sortedAll, channels) = withContext(Dispatchers.Default) {
                    val access = ruleInputs?.let {
                        tv.own.owntv.core.content.LiveChannelAccess.of(pid, it.isKids, it.categories, cust)
                    }
                    val allowed: (ChannelEntity) -> Boolean = { access?.allows(it) == true }
                    val auto = rawChannels
                        .filter(allowed)
                        .map { ch -> cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
                    val matched = applyEpgMatches(auto, cust, playlistIds, q, allowed)
                    // Order the guide by its own sort. LIVE_TV mirrors the Live sort; CATCHUP floats archive
                    // channels to the top; ALPHA/PROVIDER are explicit. CATCHUP with none available falls to LIVE_TV.
                    val byAlpha = compareBy<ChannelEntity> { it.name.lowercase() }
                    val byProvider = compareBy<ChannelEntity>({ it.sourceId }, { it.sortOrder }, { it.name.lowercase() })
                    val liveOrdered = when (sortLiveMode) {
                        SettingsRepository.SortMode.ALPHA -> matched.sortedWith(byAlpha)
                        // Live/EPG have no rating; RATING can't be selected there, so treat it as provider order.
                        SettingsRepository.SortMode.PLAYLIST, SettingsRepository.SortMode.RATING, SettingsRepository.SortMode.DATE_ADDED -> matched.sortedWith(byProvider)
                    }
                    when (sortGuideMode) {
                        SettingsRepository.GuideSort.ALPHA -> matched.sortedWith(byAlpha)
                        SettingsRepository.GuideSort.PROVIDER -> matched.sortedWith(byProvider)
                        SettingsRepository.GuideSort.CATCHUP ->
                            if (catchupCount > 0) matched.sortedWith(compareByDescending<ChannelEntity> { it.catchup }.then(byAlpha)) else liveOrdered
                        // Favorites: show ONLY favourited channels (in the Live order); none favourited → fall back.
                        SettingsRepository.GuideSort.FAVORITES ->
                            if (favoriteIds.isNotEmpty()) liveOrdered.filter { it.id in favoriteIds } else liveOrdered
                        SettingsRepository.GuideSort.LIVE_TV -> liveOrdered
                    }.let { sorted ->
                        // Category filter (#8): when a group is chosen, show only its channels.
                        sorted to GuideNav.filterByCategory(
                            sorted, customMemberIds, categoryFilter?.categoryId, categoryFilter?.key,
                        ) { ch -> cust.movedFromOrigin[CustomizeKeys.channel(ch)] }
                    }
                }
                if (epoch != transitions.epoch) return@launch // built for the previous profile
                // Kept for category changes, unless it is empty only because the rules could not be read.
                lastBase = if (customMemberIds == null && ruleInputs != null) GuideBase(pid, q, sortedAll, cust) else null
                BuiltList(channels, catchupCount, favoriteIds)
            }
            val channels = built.channels
            val catchupCount = built.catchupCount
            val favoriteIds = built.favoriteIds

            // Show the guide now (Phase 4B): rows read their own programmes (one indexed query each) while the
            // window preload, counts and stats below run behind them. An empty list still waits for the
            // count, which decides between "no guide yet" and "no matches".
            if (epoch != transitions.epoch) return@launch
            if (channels.isNotEmpty()) {
                _state.value = _state.value.copy(
                    channels = channels, windowStart = windowStart, windowEnd = windowEnd, now = now,
                    loading = false, refreshing = true, message = null, hasEpgSources = epgIds.isNotEmpty(),
                    catchupCount = catchupCount, favoriteCount = favoriteIds.size,
                )
                timing.mark("first channel data published (${channels.size} rows)")
            }
            val stored = storedAsync.await()
            timing.mark("stored count done ($stored)")


            // Per-row programmes are loaded in ONE batched query and grouped into rowCache here, instead of
            // each row firing its own programmesForChannel (an N+1 query storm on cold open). Only re-batch
            // when the window or sources actually change — a sort / filter / category change keeps the same
            // window, so the cache stays valid and we reuse it. Grouping runs off the main thread.
            // Also re-batch when the stored programme count changed (a sync, or a post-match top-up, added
            // data) even if the window is unchanged — so freshly-matched channels' guides appear.
            val windowChanged = cachedWindow != (windowStart to windowEnd) || sourcesChanged || stored != lastStored
            lastStored = stored
            // While an EPG import is running, skip the whole-window preload: on a big lineup it holds
            // hundreds of thousands of rows, and together with the import it nearly filled a TV box's heap.
            // Rows then load lazily as they scroll into view (programmesFor); the one reload when the sync
            // finishes restores the fast preloaded grid.
            val importRunning = epgActivity.active.value.isNotEmpty()
            // 4.6.0: only the half-hour window moved on the same stored guide: keep what is loaded and read
            // what the window gained (GuideWindowMove), instead of the whole 24-hour preload again.
            val loaded = coverage
            val guideKeys = guideKeyCache.get(ids, signal, importRunning)
            val move = if (!windowChanged) null else GuideWindowMove.plan(
                coveredFrom = loaded?.from, coveredTo = loaded?.to, forwardFrom = nowAligned, windowEnd = windowEnd,
                dataUnchanged = loaded != null && loaded.ids == ids && loaded.stored == stored && loaded.maxProgrammeId == inputs.maxProgrammeId,
                sourcesChanged = sourcesChanged, importRunning = importRunning, keysKnown = guideKeys != null,
            )
            if (windowChanged && importRunning) {
                cachedWindow = null
                coverage = null
                lastStored = -1
                rowCache.clear()
                shiftedRowCache.clear()
                _cacheRevision.value++
            } else if (move != null && loaded != null && guideKeys != null) {
                cachedWindow = null
                shiftedRowCache.clear() // read per row for its own shifted window; re-read lazily
                timing.mark("window top-up start (loaded guide kept)")
                val added = if (move.fetchFrom < move.fetchTo) loadWindowTopUp(ids, guideKeys, move.fetchFrom, move.fetchTo) else emptyMap()
                val merged = GuideWindowMove.merge(HashMap(rowCache), added, windowStart, { it.id }, { it.startMs }, { it.stopMs })
                rowCache.keys.retainAll(merged.keys)
                rowCache.putAll(merged)
                cachedWindow = windowStart to windowEnd
                coverage = Coverage(ids, maxOf(loaded.from, windowStart), windowEnd, stored, inputs.maxProgrammeId)
                timing.mark("window top-up end (${added.size} guide channels)")
                _cacheRevision.value++
            } else if (windowChanged) {
                cachedWindow = null
                coverage = null
                rowCache.clear()
                shiftedRowCache.clear()
                // Pass 1: the forward window, read behind the rows already on screen. Only once it is complete
                // does the window count as cached (absent = empty); until then no row is hidden as empty.
                val forwardKey = GuideWindowProgress.Key(ids, nowAligned, windowEnd, stored, inputs.maxProgrammeId)
                timing.mark("window preload start")
                val forward = loadWindowGrouped(forwardKey)
                if (epoch != transitions.epoch) return@launch
                forward.forEach { (k, list) -> rowCache[k] = list }
                cachedWindow = windowStart to windowEnd
                coverage = Coverage(ids, nowAligned, windowEnd, stored, inputs.maxProgrammeId)
                timing.mark("window preload end (${forward.size} guide channels)")
                // Signal GuideChannelRow's produceState to re-read rowCache now that the batch load
                // is complete — without this, the initial composition renders channels with empty
                // programmes until the user scrolls and triggers fresh item composition.
                _cacheRevision.value++
            }

            val hasEpg = epgIds.isNotEmpty()
            val message = when {
                stored == 0 -> null // handled by the "No EPG added" prompt (hasEpgSources=false)
                channels.isEmpty() && q.isNotBlank() -> EpgMessage.NoChannelsForQuery(q)
                channels.isEmpty() -> EpgMessage.MismatchedIds
                else -> null
            }
            // Phase 10O (B2): the key set read for the channel list is exactly COUNT(DISTINCT epgChannelId) under the same
            // filter, so its size is the count; the query (a second full scan) runs only when no current set is held.
            val guideChannels = GuideStatsCount.guideChannels(stored, guideKeys?.size) { epgDao.countGuideChannels(ids) }
            val stats = EpgStats(
                guideChannels = guideChannels,
                programmes = stored,
                catchupChannels = catchupCount,
            )

            if (epoch != transitions.epoch) return@launch
            _state.value = EpgUiState(
                channels = channels, windowStart = windowStart, windowEnd = windowEnd, now = now,
                loading = false, message = message, hasEpgSources = hasEpg, stats = stats, catchupCount = catchupCount,
                favoriteCount = favoriteIds.size,
            )
            lastKey = key
            lastSignal = signal
            timing.mark("background refresh complete")

            // Pass 2 (background): merge the catch-up lookback into rowCache gradually, so a multi-day × many-
            // channel window never blocks the open or spikes memory on low-RAM (1.8 GB) boxes. Only runs when
            // there's a real lookback (catch-up channels). distinctBy(id): a programme straddling `now` is in
            // both window queries. The revision bump makes already-visible rows re-read the completed cache.
            // 4.6.0: only the part not loaded yet (a moved window usually has its lookback already).
            val forwardLoaded = coverage
            val backTo = forwardLoaded?.from?.coerceAtMost(nowAligned) ?: nowAligned
            if (windowChanged && !importRunning && forwardLoaded != null && windowStart < backTo) {
                backfillJob = viewModelScope.launch {
                    val back = loadWindowGrouped(GuideWindowProgress.Key(ids, windowStart, backTo, stored, inputs.maxProgrammeId))
                    if (back.isNotEmpty()) {
                        back.forEach { (k, extra) ->
                            rowCache[k] = (extra + (rowCache[k] ?: emptyList())).distinctBy { it.id }.sortedBy { it.startMs }
                        }
                        _cacheRevision.value++
                    }
                    if (coverage === forwardLoaded) coverage = forwardLoaded.copy(from = windowStart)
                }
            }
        }
    }

    /** Apply per-channel manual EPG overrides to the auto-matched guide list; only [allowed] channels are added. */
    private suspend fun applyEpgMatches(
        auto: List<ChannelEntity>,
        cust: tv.own.owntv.core.customize.SectionCustomizations,
        playlistIds: List<Long>,
        query: String,
        allowed: (ChannelEntity) -> Boolean,
    ): List<ChannelEntity> {
        val matches = cust.epgMatches
        if (matches.isEmpty()) return auto
        val byKey = auto.associateBy { CustomizeKeys.channel(it) }
        // Override the epg id of channels already in the list.
        val overridden = auto.map { ch -> matches[CustomizeKeys.channel(ch)]?.let { ch.copy(epgChannelId = it) } ?: ch }.toMutableList()
        // Add matched channels that didn't auto-appear. Resolve them with ONE bulk query (all channels keyed
        // by their customize key) instead of two DB lookups per match — the old per-match resolveChannel was a
        // query-storm that dominated guide load time once a lot of channels had been smart-matched.
        val missingKeys = matches.keys.filter { it !in byKey && it !in cust.hiddenItems }
        if (missingKeys.isNotEmpty()) {
            // Resolve only the matched channels (their key's tail is the remoteId/Xtream stream id) in one
            // query, instead of loading the entire channel table — that table-load was seconds on big lists.
            val remoteIds = missingKeys.mapNotNull { it.substringAfter(':', "").takeIf { r -> r.isNotEmpty() } }.distinct()
            val resolved = channelDao.findByRemoteIds(playlistIds, remoteIds).associateBy { CustomizeKeys.channel(it) }
            for (key in missingKeys) {
                val epgId = matches[key] ?: continue
                val ch = resolved[key]?.takeIf(allowed) ?: continue // the stored row, before any rename
                val name = cust.itemNames[key] ?: ch.name
                if (query.isNotBlank() && !name.contains(query, ignoreCase = true)) continue
                overridden.add(ch.copy(epgChannelId = epgId, name = name))
            }
        }
        return overridden
    }

    /** Distinct EPG channels for the manual "Match EPG" picker (across the profile's feeds),
     *  ranked so guide channels resembling [channelName] come first instead of a plain A-Z list. */
    suspend fun availableEpgChannels(channelName: String, query: String): List<tv.own.owntv.core.database.entity.EpgChannelEntity> {
        val pid = currentProfileId() ?: return emptyList()
        val playlistIds = sourceRepository.observeSources(pid).first().map { it.id }
        val ids = playlistIds + epgSourceStore.getAll().map { it.id }
        if (ids.isEmpty()) return emptyList()
        // Fetch the whole (filtered) candidate set, not just the first 300 alphabetically — the best
        // name match may sit far down the alphabet. Rank off-main, then cap for the dialog list.
        val all = epgDao.listEpgChannels(ids, query.trim().lowercase(), MAX_EPG_CANDIDATES)
        return withContext(kotlinx.coroutines.Dispatchers.Default) {
            tv.own.owntv.core.epg.EpgMatcher.rankForPicker(channelName, all, { it.displayName }, { it.epgChannelId }).take(EPG_PICKER_RESULT_LIMIT)
        }
    }

    private suspend fun currentProfileId(): Long? {
        return profileDao.existingProfileIdOrNull(settings.activeProfileId.first())
    }

    companion object {
        const val GRID_HOURS = 24
        private const val GUIDE_DATA_SETTLE_MS = 1_500L
        private const val HALF_HOUR_MS = 30L * 60 * 1000
        private const val DAY_MS = 24L * 60 * 60 * 1000
        // How far back the Guide may extend for catch-up (must stay within EpgRepository's retention).
        private const val CATCHUP_LOOKBACK_CAP_MS = 7L * 24 * 60 * 60 * 1000
        // Generous safety bound only (rows load lazily, so this is about the channel list itself).
        private const val MAX_CHANNELS = 20_000
        // Cap the candidate set the bulk matcher scans against (keeps the O(channels×candidates) scan bounded).
        private const val MAX_EPG_CANDIDATES = 20_000
        private const val EPG_PICKER_RESULT_LIMIT = 300
        // Rows per guide-window page — bounded so a page always fits a single ~2 MB CursorWindow.
        private const val EPG_WINDOW_PAGE = 1_000
    }
}
