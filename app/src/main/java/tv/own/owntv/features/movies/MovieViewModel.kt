@file:OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)

package tv.own.owntv.features.movies

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tv.own.owntv.core.catalog.VodSortBeforeMove
import tv.own.owntv.core.catalog.VodSortDefaults
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.customize.applyCustomizations
import tv.own.owntv.core.customize.applyCustomizationsWithCustoms
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ContentOrderDao
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.dao.FavoriteDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.util.throttleLatest
import tv.own.owntv.features.customize.MoveTarget
import tv.own.owntv.features.live.LiveRailItem
import tv.own.owntv.features.live.LiveKey
import tv.own.owntv.features.live.SectionSelection
import tv.own.owntv.features.live.effectiveKey
import tv.own.owntv.features.live.hiddenRowsInScope
import tv.own.owntv.features.live.visibleCount
import tv.own.owntv.core.download.DownloadManager
import tv.own.owntv.core.storage.StorageAccess
import tv.own.owntv.core.profiles.ProfileTransitions
import tv.own.owntv.core.profiles.SectionRules
import tv.own.owntv.core.profiles.currentOnly
import tv.own.owntv.core.profiles.currentPages
import tv.own.owntv.core.profiles.sectionRules
import tv.own.owntv.core.profiles.whileProfileShown
import tv.own.owntv.core.repository.currentProfileSources
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.OwnTVPlayer
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.core.diagnostics.SafeLog

class MovieViewModel(
    private val movieDao: MovieDao,
    private val categoryDao: CategoryDao,
    private val favoriteDao: FavoriteDao,
    private val historyDao: HistoryDao,
    private val progressDao: ProgressDao,
    private val profileDao: ProfileDao,
    private val sourceDao: SourceDao,
    private val settings: SettingsRepository,
    private val customize: CustomizationStore,
    private val player: OwnTVPlayer,
    private val downloadManager: DownloadManager,
    private val launcherIntegrationRepository: LauncherIntegrationRepository,
    private val contentOrderDao: ContentOrderDao,
    private val customCategoryDao: CustomCategoryDao,
    private val metadata: tv.own.owntv.core.metadata.MetadataRepository,
    private val movieRepository: tv.own.owntv.core.repository.MovieRepository,
    private val externalPlayerLauncher: tv.own.owntv.core.player.ExternalPlayerLauncher,
    private val streamUrlResolver: tv.own.owntv.core.stalker.StreamUrlResolver,
    private val subtitleController: tv.own.owntv.core.subtitles.SubtitleController,
    private val versionRepository: tv.own.owntv.core.catalog.versions.VersionRepository,
    private val deviceVideo: tv.own.owntv.core.player.DeviceVideoCapabilities,
    /** PERF-012: the "All" searches with a direct count; absent only in hand-built unit tests (Room's source then). */
    private val searchPaging: tv.own.owntv.core.database.CatalogSearchPaging? = null,
    private val transitions: ProfileTransitions = ProfileTransitions(),
) : ViewModel() {

    data class MovieMoveState(val items: List<MovieEntity>, val activeIndex: Int, val contextKey: String)
    private val _moveState = MutableStateFlow<MovieMoveState?>(null)
    val moveState: StateFlow<MovieMoveState?> = _moveState.asStateFlow()

    private data class Ctx(val profileId: Long, val sourceIds: List<Long>)
    /** BUG-047: the final playback check (shared content rules, playlist ownership, fail closed). */
    private val playbackAccess = tv.own.owntv.core.content.VodPlaybackAccess(
        settings, profileDao, sourceDao, tv.own.owntv.features.home.HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao),
    )

    // Observe the active profile's sources reactively so adding/removing a playlist refreshes Movies
    // immediately (was read once at startup, so a new playlist showed nothing until app restart).
    private val ctx: StateFlow<Ctx> = currentProfileSources(settings, sourceDao)
        .map { aps -> Ctx(aps.profileId, aps.movieSourceIds) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, Ctx(-1L, emptyList()))

    /** For values that belong to a profile: kept between screens, but never into the next profile (Phase 10N). */
    private val whileShown = whileProfileShown(settings.activeProfileId)

    private val folderContextKeys: StateFlow<Map<Long, String>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) flowOf(emptyMap())
            else categoryDao.observe(c.sourceIds, MediaType.MOVIE).map { cats ->
                cats.associateBy({ it.id }, { CustomizeKeys.category(it) })
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Contexts that actually have manual-order rows (C3): only those folders pay the
     *  unindexable content_order join-sort; everything else stays on the plain indexed query. */
    private val orderedContexts: StateFlow<Set<String>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) flowOf(emptySet())
            else contentOrderDao.observeContextKeys(c.profileId, MediaType.MOVIE).map { it.toSet() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** This profile's hide/rename/reorder customizations for Movies. */
    private val custom: StateFlow<SectionCustomizations> = ctx
        .currentOnly(owner = { it.profileId }, none = SectionCustomizations()) { c ->
            if (c.profileId < 0) flowOf(SectionCustomizations())
            else customize.observe(c.profileId, MediaType.MOVIE)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, SectionCustomizations())

    /** The user's custom combined categories with live member counts — the "Move to…" dialog's list. */
    val moveTargets: StateFlow<List<MoveTarget>> = combine(ctx, custom) { c, cust -> c to cust }
        .flatMapLatest { (c, cust) ->
            if (c.profileId < 0 || cust.customCategories.isEmpty()) flowOf(emptyList())
            else customCategoryDao.observeCountsByContexts(
                c.profileId,
                MediaType.MOVIE,
                cust.customCategories.map { it.id },
                c.sourceIds.ifEmpty { listOf(-1L) },
            ).map { counts ->
                cust.customCategories.map { cc ->
                    MoveTarget(
                        id = cc.id,
                        displayName = cust.categoryNames[cc.id] ?: cc.name,
                        count = counts.firstOrNull { it.contextKey == cc.id }?.count ?: 0,
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The stable key of a provider folder ([null] when the folder vanished) — the Move dialog's origin. */
    fun folderKey(id: Long): String? = folderContextKeys.value[id]

    /** Creates a custom category (issue #87) — the Move dialog's "＋ New category…" flow. */
    fun createCustomCategory(name: String) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.createCustomCategory(pid, MediaType.MOVIE, name)
        }
    }

    /**
     * Moves (or copies, [keepInOrigin]) one movie into a custom category (issue #87). The item is
     * appended at the category's tail (maxPosition + 1). Without [keepInOrigin] the item leaves its
     * origin: a favorite row is deleted, a custom-category membership row is deleted, and a provider
     * folder is marked in movedFromOrigin — the pager chain then drops it from that folder while
     * keeping it in All / search / recent.
     */
    fun moveToCategory(itemKey: String, itemId: Long, originKey: String, targetId: String, keepInOrigin: Boolean) {
        if (targetId == originKey) return
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customCategoryDao.appendItem(pid, MediaType.MOVIE, targetId, itemId)
            if (!keepInOrigin) {
                when {
                    originKey == ContentOrderEntity.FAV_CONTEXT -> favoriteDao.remove(pid, MediaType.MOVIE, itemId)
                    CustomizeKeys.isCustom(originKey) -> customCategoryDao.deleteItem(pid, MediaType.MOVIE, originKey, itemId)
                    else -> customize.setItemMovedFromOrigin(pid, MediaType.MOVIE, itemKey, originKey, moved = true)
                }
            }
        }
    }

    /**
     * Category DB ids of this profile's hidden Movie categories — so hiding a category hides its
     * movies everywhere (All, search, Home rails), not just the rail folder (mirrors Live TV).
     */
    // Phase 10N: null until the profile's own rules have loaded, and then nothing is listed.
    private val rules: StateFlow<SectionRules?> = sectionRules(
        ctx.map { it.profileId to it.sourceIds }, MediaType.MOVIE, customize, categoryDao, profileDao,
    ).stateIn(viewModelScope, whileShown, null)

    /**
     * The order the list uses: the customer's saved choice, else the automatic default for this profile's playlists
     * ([VodSortDefaults]: Date added when it can see a dated movie, else playlist order). With a saved choice nothing
     * is looked up. The default is decided once per screen visit (and again on a profile or playlist change), never
     * because a sync wrote while the customer browses. Null until known: the list waits rather than flashing another
     * order first (this used to start as A–Z).
     */
    private val effectiveSort: StateFlow<SettingsRepository.SortMode?> = VodSortDefaults.effectiveSort(
        saved = settings.savedSortMovies,
        rules = rules,
        scopeOf = { it.profileId to it.sourceIds },
        automatic = ::automaticSort,
    ).stateIn(viewModelScope, whileShown, null)

    /** List ordering for the sort chip, the folder rail and Move mode. */
    val sortMode: StateFlow<SettingsRepository.SortMode> = effectiveSort.filterNotNull()
        .stateIn(viewModelScope, whileShown, VodSortDefaults.WHEN_DATED)

    private suspend fun automaticSort(r: SectionRules): SettingsRepository.SortMode = try {
        withContext(Dispatchers.IO) {
            VodSortDefaults.automatic(
                VodSortDefaults.hasVisibleDatedTitle(
                    hiddenItemCount = r.customizations.hiddenItems.size,
                    rows = { limit ->
                        movieDao.datedTitles(r.sourceIds.ifEmpty { listOf(-1L) }, VodSortDefaults.hiddenCategoryArg(r.hiddenCategoryIds), limit)
                    },
                    visible = r::shows,
                ),
            )
        }
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (t: Throwable) {
        SafeLog.w(TAG, "default sort check failed; using playlist order", t)
        VodSortDefaults.WHEN_UNDATED
    }

    fun toggleSort() {
        viewModelScope.launch {
            // Cycle Provider → A–Z → Rating → Provider.
            settings.setSortMovies(
                when (sortMode.value) {
                    SettingsRepository.SortMode.PLAYLIST -> SettingsRepository.SortMode.ALPHA
                    SettingsRepository.SortMode.ALPHA -> SettingsRepository.SortMode.RATING
                    SettingsRepository.SortMode.RATING -> SettingsRepository.SortMode.DATE_ADDED
                    SettingsRepository.SortMode.DATE_ADDED -> SettingsRepository.SortMode.PLAYLIST
                },
            )
        }
    }

    val viewMode: StateFlow<SettingsRepository.VodViewMode> = settings.vodViewMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.VodViewMode.GRID)

    fun toggleViewMode() {
        viewModelScope.launch {
            settings.setVodViewMode(
                if (viewMode.value == SettingsRepository.VodViewMode.GRID) SettingsRepository.VodViewMode.LIST
                else SettingsRepository.VodViewMode.GRID,
            )
        }
    }

    private val _selected = MutableStateFlow<LiveKey>(LiveKey.All)


    /** Phase 10O Stage 6A: per-profile save/restore of the selection; created last (see the final init). */
    private lateinit var selection: SectionSelection

    // Bumped after a favourite/history mutation so the pager rebuilds its (manual, non-reactive)
    // PagingSource. Without this, unfavouriting on the Favorites category (or removing from History)
    // can leave the removed movie in the paged snapshot, which breaks focus restore (the stale row
    // disposes under focus). Behaviour is intermittent because Room's invalidation timing varies.
    private val _listRefresh = MutableStateFlow(0)
    private fun refreshList() { _listRefresh.value++ }

    private val _search = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _search.asStateFlow()

    private val _selectedMovie = MutableStateFlow<MovieEntity?>(null)
    val selectedMovie: StateFlow<MovieEntity?> = _selectedMovie.asStateFlow()

    private val _detailedMovie = MutableStateFlow<MovieEntity?>(null)
    val detailedMovie: StateFlow<MovieEntity?> = _detailedMovie.asStateFlow()

    /**
     * On-demand rich metadata from the provider (Xtream get_vod_info). Triggered ONLY when a movie
     * is explicitly opened for full details, to protect the provider from browsing traffic.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val providerMeta: StateFlow<tv.own.owntv.core.database.entity.ProviderMetadataEntity?> = _detailedMovie
        .mapLatest { movie ->
            if (movie == null) null
            else movieRepository.getProviderMetadata(movie)
        }
        .stateIn(viewModelScope, whileShown, null)

    /**
     * On-demand TMDB enrichment for the focused movie (plan §7.2: detail screens resolve lazily). Debounced
     * so scrolling fast doesn't fire a lookup per card; cached in Room so a second focus is instant. Null
     * when enrichment is off or no confident match — the UI then shows pure provider data (§7.1).
     */
    /** Bumped by [refetchMovieMeta] to force the focused movie's TMDB resolve to re-run after clearing its cache. */
    private val _metaRefreshTick = MutableStateFlow(0L)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val selectedMovieMeta: StateFlow<MovieMeta?> = combine(_selectedMovie, _metaRefreshTick) { m, tick -> m to tick }
        .distinctUntilChanged { a, b -> a.first?.id == b.first?.id && a.second == b.second }
        // 700 ms, not 350: sustained D-pad scrolling was firing a lookup per card it passed over, which
        // made browsing the single biggest source of metadata traffic. At 700 ms a scroll produces one
        // lookup when the user actually settles on something.
        .debounce(tv.own.owntv.core.metadata.MetadataRepository.FOCUS_DEBOUNCE_MS)
        .mapLatest { (m, _) ->
            if (m == null) null
            else MovieMeta(m.id, runCatching { metadata.resolveMovie(m, allowNetwork = false) }.getOrNull())
        }
        .stateIn(viewModelScope, whileShown, null)

    /** TMDB metadata tagged with the movie id it was resolved for, so the UI never shows stale meta on a
     *  different card during the debounce window. [cache] is null while resolving or on no match. */
    data class MovieMeta(val movieId: Long, val cache: tv.own.owntv.core.database.entity.MetadataCacheEntity?)

    /** Source mode (plan §4.1) — the detail pane uses it to flip provider/TMDB field precedence. */
    val metadataMode: StateFlow<tv.own.owntv.core.metadata.MetadataMode> = settings.metadataMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), tv.own.owntv.core.metadata.MetadataMode.PROVIDER_PLUS_TMDB)

    // Observable so the player HUD's favorite toggle can reflect/act on the movie being played.
    private val _playingMovie = MutableStateFlow<MovieEntity?>(null)
    val playingMovie: StateFlow<MovieEntity?> = _playingMovie.asStateFlow()

    /**
     * What we handed the player, pinned at [play] time — the only thing a resume position may be
     * written against.
     *
     * Progress used to be matched by comparing the player's current URL against the movie's stored
     * `streamUrl`, and the profile was read at save time. Both were wrong: a Stalker playback URL is
     * minted per play and never equals the stored cmd, so those movies never saved a position at all;
     * and switching profile mid-film wrote the position into the *new* profile's Continue Watching.
     */
    private data class PlayingRef(val movie: MovieEntity, val profileId: Long, val contentKey: String?)

    private var playingRef: PlayingRef? = null

    init {
        // Periodically persist resume position for the movie currently playing. This is the crash
        // backstop; the real saves happen on pause (below) and on leaving the player.
        viewModelScope.launch {
            while (isActive) {
                delay(10_000)
                saveProgressNow()
            }
        }
        // Save on pause too — otherwise pausing and walking away loses up to 10s, and everything
        // since the last tick if the app is killed while paused.
        viewModelScope.launch {
            var wasPlaying = false
            player.isPlaying.collect { playing ->
                if (wasPlaying && !playing) saveProgressNow()
                wasPlaying = playing
            }
        }
    }

    /**
     * Phase 10N: the profile is changing. What it was watching is saved first (see [saveBeforeProfileChange]); then
     * the film, the open details and the focused card go. LiveViewModel stops the player.
     */
    private fun endForProfileChange() {
        playJob?.cancel()
        versionsJob?.cancel()
        choosingVersion?.cancel()
        playingRef = null
        _playingMovie.value = null
        _detailedMovie.value = null
        _selectedMovie.value = null
        _versions.value = null
        _moveState.value = null
        subtitleController.clear()
        // Phase 10O Stage 6A: nothing the previous profile selected stays selected; the next one gets its own.
        if (::selection.isInitialized) selection.onProfileChange() else _selected.value = LiveKey.All
    }

    init {
        transitions.onChange(viewModelScope, save = ::saveBeforeProfileChange, clear = ::endForProfileChange)
    }

    val railItems: StateFlow<List<LiveRailItem>> = ctx
        .currentOnly(owner = { it.profileId }, none = defaultRail) { c ->
            if (c.profileId < 0) flowOf(defaultRail)
            else combine(
                categoryDao.observe(c.sourceIds, MediaType.MOVIE),
                customize.observe(c.profileId, MediaType.MOVIE),
                sortMode,
                profileDao.observeById(c.profileId),
            ) { cats, cust, sort, profile ->
                // A–Z also sorts the category folders (custom categories included); manually moved
                // categories stay pinned first. Custom categories ride the SAME customization keys,
                // so renames/hides/reorders apply to them with no extra code (#87).
                val kids = profile?.isKids != false
                val visibleCats = if (kids) cats.filterNot { tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(it.name) } else cats
                val visibleCustoms = if (kids) cust.customCategories.filterNot { tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(it.name) } else cust.customCategories
                val folders = visibleCats.applyCustomizationsWithCustoms(cust, visibleCustoms, alphaRest = sort == SettingsRepository.SortMode.ALPHA)
                defaultRail + folders.map { e ->
                    LiveRailItem(
                        key = e.categoryId?.let { LiveKey.Folder(it) } ?: LiveKey.Custom(e.customId!!),
                        title = e.displayName,
                    )
                }
            }
        }
        .stateIn(viewModelScope, whileShown, defaultRail)

    /**
     * Phase 10O Stage 6A (CHILD-FOLDER-COUNT-001): the key the screen shows, lists and counts — the selection only
     * while the active profile may open it (see [effectiveKey]) and its rail lists it, else All. Label, list and count
     * therefore always describe the same, authorized category.
     */
    val selectedKey: StateFlow<LiveKey> = combine(_selected, rules, railItems) { key, r, rail ->
        effectiveKey(key, r).let { e -> if ((e is LiveKey.Folder || e is LiveKey.Custom) && rail.none { it.key == e }) LiveKey.All else e }
    }.stateIn(viewModelScope, whileShown, LiveKey.All)

    val movies: Flow<PagingData<MovieEntity>> = combine(
        _selected, rules, _search.map { it.trim() }.debounce(300).distinctUntilChanged(), effectiveSort, _listRefresh,
    ) { key, rules, query, sort, refresh -> Args(key, rules, query, sort, refresh) }
        // Rebuild the pager when a folder gains/loses manual order (C3): the fast-path plain
        // PagingSource doesn't observe content_order, so the switch must recreate it.
        .combine(orderedContexts) { p, _ -> p }
        .currentPages(owner = { it.rules?.profileId }) { args ->
            val rules = args.rules ?: return@currentPages flowOf()
            val sort = args.sort ?: return@currentPages flowOf() // default sort not known yet: list nothing, no flash
            val c = Ctx(rules.profileId, rules.sourceIds)
            // Phase 10O Stage 6A: a folder or custom category the active profile may not open is never queried.
            val key = effectiveKey(args.key, rules)
            // Hidden items/categories are filtered on each fresh PagingData inside the pager chain —
            // a customization change re-creates the pager (same pattern as Live TV).
            Pager(PagingConfig(pageSize = 60, prefetchDistance = 30, initialLoadSize = 90, maxSize = 300)) {
                // Phase 9C: a grid holds its refresh during a sync only while no category is hidden (see pagingSource).
                pagingSource(key, c, args.query, sort, coalesceDuringSync = rules.hiddenCategoryIds.isEmpty())
            }.flow.map { paging ->
                val cust = rules.customizations
                val movedFrom = cust.movedFromOrigin
                if (cust.hiddenItems.isEmpty() && cust.itemNames.isEmpty() && rules.hiddenCategoryIds.isEmpty() && movedFrom.isEmpty()) paging
                else paging.filter { m ->
                    CustomizeKeys.movie(m) !in cust.hiddenItems &&
                        (m.categoryId == null || m.categoryId !in rules.hiddenCategoryIds) &&
                        // Moved-out items leave ONLY their origin folder (they stay in All/search).
                        (movedFrom[CustomizeKeys.movie(m)]?.let { origin ->
                            key !is LiveKey.Folder || origin != folderContextKeys.value[key.id]
                        } ?: true)
                }.map { m ->
                    // Bulk-renamed titles (Customize items screen) show here like Live TV does.
                    cust.itemNames[CustomizeKeys.movie(m)]?.let { m.copy(name = it) } ?: m
                }
            }
        }
        .cachedIn(viewModelScope)

    private data class Args(
        val key: LiveKey,
        val rules: SectionRules?,
        val query: String,
        val sort: SettingsRepository.SortMode?,
        val refresh: Int,
    )

    val count: StateFlow<Int> = combine(selectedKey, rules) { key, rules -> key to rules }
        .currentOnly(owner = { it.second?.profileId }, none = 0) { (key, rules) ->
            if (rules == null) flowOf(0)
            // C2: cap live COUNT re-runs during bulk sync
            else countFlow(effectiveKey(key, rules), rules).throttleLatest()
        }
        .stateIn(viewModelScope, whileShown, 0)

    val favoriteIds: StateFlow<Set<Long>> = ctx
        .currentOnly(owner = { it.profileId }, none = emptyList()) { favoriteDao.observeFavoriteIds(it.profileId, MediaType.MOVIE) }
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Resume/watched progress for the visible movies, keyed by movie id — drives the ✓ tick and the
     *  in-progress bar on posters/list rows. Only started/finished movies have a row, so this is small. */
    val movieProgress: StateFlow<Map<Long, PlaybackProgressEntity>> = ctx
        .currentOnly(owner = { it.profileId }, none = emptyList()) { c ->
            if (c.profileId < 0) flowOf(emptyList()) else progressDao.observeMovieProgress(c.profileId)
        }
        .map { list -> list.associateBy { it.itemId } }
        .stateIn(viewModelScope, whileShown, emptyMap())

    val selectedProgress: StateFlow<PlaybackProgressEntity?> = combine(_selectedMovie, ctx) { m, c -> m to c }
        .flatMapLatest { (m, c) ->
            if (m == null) flowOf(null) else progressDao.observe(c.profileId, MediaType.MOVIE, m.id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun select(key: LiveKey) { if (::selection.isInitialized) selection.choose(key) else _selected.value = key }
    fun setSearchQuery(query: String) { _search.value = query }
    fun onMovieFocused(movie: MovieEntity) { _selectedMovie.value = movie }
    fun openMovieDetails(movie: MovieEntity) { _detailedMovie.value = movie }

    /** Phase 10O Stage 6B-4: the Continue chip on a finished film opens its details page. */
    suspend fun openMovieDetailsById(movieId: Long): Boolean {
        val epoch = transitions.epoch
        val movie = movieDao.getById(movieId) ?: return false
        if (epoch != transitions.epoch) return false
        openMovieDetails(movie)
        return true
    }
    fun closeMovieDetails() { _detailedMovie.value = null }

    /**
     * Manual "Refetch TMDB details" (plan §11.2 U5a): clear this movie's cached match/details (incl. a 7-day
     * negative cache) and re-trigger [resolveMovie] for the focused movie via the meta-refresh tick.
     */
    fun refetchMovieMeta(movie: MovieEntity) {
        viewModelScope.launch {
            runCatching { metadata.clearMovie(movie) }
            _metaRefreshTick.value++
        }
    }

    /**
     * Prefill for the "Set TMDB name" dialog (plan §11.2 U5b): the saved override if any, else the cleaned
     * provider title. [hasOverride] drives the dialog's Clear button.
     */
    data class TmdbNamePrefill(val title: String, val year: Int?, val hasOverride: Boolean)

    suspend fun movieTmdbNamePrefill(movie: MovieEntity): TmdbNamePrefill {
        metadata.movieOverride(movie)?.let { return TmdbNamePrefill(it.title, it.year, hasOverride = true) }
        val norm = tv.own.owntv.core.metadata.TitleNormalizer.normalize(movie.name)
        return TmdbNamePrefill(norm.query, movie.year ?: norm.year, hasOverride = false)
    }

    /** Save the hand-typed override and force a re-resolve under the new query (plan §11.2 U5b). */
    fun setMovieTmdbName(movie: MovieEntity, title: String, year: Int?) {
        viewModelScope.launch {
            runCatching { metadata.setMovieOverride(movie, title, year) }
            _metaRefreshTick.value++
        }
    }

    /** Remove the override and re-resolve with the cleaned provider title (plan §11.2 U5b). */
    fun clearMovieTmdbName(movie: MovieEntity) {
        viewModelScope.launch {
            runCatching { metadata.clearMovieOverride(movie) }
            _metaRefreshTick.value++
        }
    }

    /** The user's resume preference (Always / Ask / Never) — the screen drives the prompt. */
    val resumeMode: StateFlow<SettingsRepository.ResumeMode> = settings.resumeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.ResumeMode.ASK)

    /** Saved resume position for [movie] (0 when none) — used by the screen to decide the prompt. */
    suspend fun savedPositionMs(movie: MovieEntity): Long =
        currentProfileId()?.let { progressDao.get(it, MediaType.MOVIE, movie.id)?.positionMs ?: 0 } ?: 0

    /** Global "External player" toggle — screens must NOT open the fullscreen in-app player when on
     *  (mounting it spins up an mpv instance even though play() branched to the external app). */
    val externalPlayerOn: StateFlow<Boolean> = settings.externalPlayerMovies
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Stalker movies resolve to a real URL at play time; anything else returns streamUrl as-is.
     *  Null = resolve failed (portal/auth error) — the caller should not start playback. */
    private suspend fun resolvedUrlOrNull(movie: MovieEntity): String? {
        val source = sourceDao.getById(movie.sourceId)
        if (!streamUrlResolver.needsResolve(source)) return movie.streamUrl
        return try {
            streamUrlResolver.resolve(source!!, movie.streamUrl, vod = true)
        } catch (e: Exception) {
            SafeLog.w(TAG, "stalker resolve failed movieId=${movie.id}", e)
            null
        }
    }

    /** Phase B: long-press "Play with external player" — always external, regardless of the global toggle. */
    fun playExternal(movie: MovieEntity) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            // BUG-047: the active profile, its hidden/Kids rules and its playlists, read now; fails closed.
            val pid = playbackAccess.authorizeMovie(movieDao.getById(movie.id)) ?: return@launch
            SafeLog.d(TAG, "playExternal movieId=${movie.id}")
            val url = resolvedUrlOrNull(movie) ?: return@launch
            val userAgent = sourceDao.getById(movie.sourceId)?.userAgent
            if (!playbackAccess.stillActive(pid)) return@launch // profile switched during the lookup
            if (epoch != transitions.epoch) return@launch // also when it switched back; last, with nothing to wait for after it
            externalPlayerLauncher.launch(
                url = url,
                title = movie.name,
                userAgent = userAgent,
                httpHeaders = movie.httpHeaders,
            )
            runCatching {
                historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.MOVIE, itemId = movie.id))
            }.onFailure { t -> SafeLog.w(TAG, "external play history record failed movieId=${movie.id} profile=$pid", t) }
        }
    }

    /** BUG-015: the one movie start in flight; a newer press supersedes it (it never starts the older title). */
    private var playJob: kotlinx.coroutines.Job? = null

    fun play(movie: MovieEntity, startPositionMs: Long = 0) = playAskedAt(transitions.epoch, movie, startPositionMs)

    /** [play], asked for while [epoch] was current: nothing starts if the profile changed since, away and back included. */
    private fun playAskedAt(epoch: Int, movie: MovieEntity, startPositionMs: Long) {
        if (epoch != transitions.epoch) return
        playJob?.cancel()
        playJob = viewModelScope.launch {
            // BUG-047: the active profile, its hidden/Kids rules and its playlists, read now; fails closed.
            val pid = playbackAccess.authorizeMovie(movieDao.getById(movie.id)) ?: return@launch
            // External player (global toggle): hand the stream URL to an external app and skip the
            // in-app engine entirely. History is still recorded (recently-watched); resume position
            // and the playing-movie HUD/progress tick are intentionally not — the external app owns
            // playback and OwnTV can't observe it.
            // #115 — a protected item cannot go to an external player: no standard intent extra
            // carries a licence URL, so the other app would open it and fail on the first segment.
            // Play it here instead, where the licence request can actually be made.
            if (settings.externalPlayerMovies.first() && movie.drmConfig == null) {
                SafeLog.d(TAG, "play movieId=${movie.id} -> external player")
                val url = resolvedUrlOrNull(movie) ?: return@launch
                val userAgent = sourceDao.getById(movie.sourceId)?.userAgent
                if (!playbackAccess.stillActive(pid)) return@launch // profile switched during the lookup
                if (epoch != transitions.epoch) return@launch // also when it switched back
                externalPlayerLauncher.launch(
                    url = url,
                    title = movie.name,
                    userAgent = userAgent,
                    httpHeaders = movie.httpHeaders,
                )
                runCatching {
                    historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.MOVIE, itemId = movie.id))
                }.onFailure { t -> SafeLog.w(TAG, "external play history record failed movieId=${movie.id} profile=$pid", t) }
                return@launch
            }
            val source = sourceDao.getById(movie.sourceId)
            val sourceUa = source?.userAgent
            // Stalker: mint the playable URL right before playback (create_link, type=vod). The stored
            // streamUrl stays the cmd — it's the item's identity (engine pins, downloads, history).
            var pending: Int? = null
            val playUrl = if (streamUrlResolver.needsResolve(source)) {
                // BUG-015: the spinner shows while the portal answers (it was an empty player), a failure says so
                // with the existing stream-link error (it was silent), and a lookup the customer has since left
                // or replaced never starts.
                val token = player.beginPendingStart().also { pending = it }
                try {
                    streamUrlResolver.resolve(source!!, movie.streamUrl, vod = true)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    player.endPendingStart(token)
                    throw e
                } catch (e: Exception) {
                    tv.own.owntv.core.diagnostics.SafeLog.w(TAG, "stalker resolve failed movieId=${movie.id}", e)
                    // BUG-015 follow-up: Retry runs this same start again: a fresh lookup, the profile re-checked
                    // (BUG-047), the same film and version, the same start position. Nothing is erased on failure.
                    player.failPendingStart(token, tv.own.owntv.player.PlaybackFailure.StreamLink) { play(movie, startPositionMs) }
                    return@launch
                }
            } else {
                movie.streamUrl
            }
            if (pending?.let { player.isPendingStartCurrent(it) } == false) return@launch // left or replaced meanwhile
            // A stale press: the profile changed while the link was being minted. Nothing starts for it.
            if (!playbackAccess.stillActive(pid) || epoch != transitions.epoch) {
                pending?.let { player.endPendingStart(it) }
                return@launch
            }
            SafeLog.d(TAG, "play movieId=${movie.id} profile=$pid startPositionMs=$startPositionMs")
            val pinKey = tv.own.owntv.core.player.enginePinKey(movie.sourceId, "MOVIE", movie.remoteId)
            player.play(
                playUrl,
                title = movie.name,
                year = movie.year?.toString(),
                isLive = false,
                startPositionMs = startPositionMs,
                userAgent = sourceUa,
                httpHeaders = movie.httpHeaders,
                drmConfig = movie.drmConfig,
                // P6 — engine pins key on this, not on playUrl (a Stalker playUrl is minted per play).
                contentKey = pinKey,
                // F12 — a Stalker create_link URL dies before a long film ends; give the player a way to
                // mint a fresh one instead of retrying the expired link. Null for M3U/Xtream, which also
                // clears any provider the previous item left on the player.
                reconnectProvider = if (streamUrlResolver.needsResolve(source)) {
                    tv.own.owntv.core.stalker.ReconnectUrlProvider {
                        runCatching { streamUrlResolver.resolve(source!!, movie.streamUrl, vod = true) }
                            .onFailure { SafeLog.w(TAG, "stalker VOD reconnect resolve failed movieId=${movie.id}", it) }
                            .getOrNull()
                    }
                } else null,
            )
            _playingMovie.value = movie
            playingRef = PlayingRef(movie, pid, pinKey)
            // Enable the player's OpenSubtitles search for this movie (subtitle plan §4). tmdbId is
            // resolved from the metadata cache when available (review R7) for a stronger match.
            val tmdbId = runCatching { metadata.resolveMovie(movie)?.tmdbId?.toLong() }.getOrNull()
            if (epoch == transitions.epoch) subtitleController.setMovie(pid, movie, tmdbId)
            runCatching {
                historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.MOVIE, itemId = movie.id))
            }.onFailure { t ->
                SafeLog.w(TAG, "play history record failed movieId=${movie.id} profile=$pid", t)
            }
        }
    }

    fun playById(movieId: Long, startPositionMs: Long = 0) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            val movie = movieDao.getById(movieId) ?: return@launch
            playAskedAt(epoch, movie, startPositionMs)
        }
    }

    suspend fun playByIdAsync(movieId: Long, startPositionMs: Long = 0): Boolean {
        val epoch = transitions.epoch
        val movie = movieDao.getById(movieId) ?: return false
        if (epoch != transitions.epoch) return false
        playAskedAt(epoch, movie, startPositionMs)
        return true
    }

    // ---- Alternate versions (4.6.1): the same film as 1080p / 4K / Dolby Vision / another language ----

    private val _versions = MutableStateFlow<tv.own.owntv.features.versions.VersionsUi?>(null)

    /**
     * The versions of the film whose details are open: loading, then ready (two or more options, or
     * none for a film with one version). Watch waits while it is loading — see
     * [tv.own.owntv.features.versions.watchAction] — so a quick OK can never skip the picker.
     */
    val versions: StateFlow<tv.own.owntv.features.versions.VersionsUi?> = _versions.asStateFlow()
    private var versionsJob: kotlinx.coroutines.Job? = null
    private var choosingVersion: kotlinx.coroutines.Job? = null

    /**
     * Look up [movie]'s versions for the details page (one indexed query, profile-scoped — see
     * VersionRepository). A film with one version ends ready with no options, and Watch plays it exactly
     * as before. A lookup already running for this film is left alone (no duplicate query); a failed or
     * slow one ([VERSION_LOOKUP_TIMEOUT_MS]) ends as one version, so Watch is never stuck.
     */
    fun loadVersions(movie: MovieEntity) {
        if (versionsJob?.isActive == true && _versions.value?.itemId == movie.id) return
        versionsJob?.cancel()
        _versions.value = tv.own.owntv.features.versions.VersionsUi.loading(movie.id)
        val epoch = transitions.epoch
        versionsJob = viewModelScope.launch {
            val ui = kotlinx.coroutines.withTimeoutOrNull(VERSION_LOOKUP_TIMEOUT_MS) {
                runCatching { buildVersions(movie) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; SafeLog.w(TAG, "version lookup failed movieId=${movie.id}", it) }
                    .getOrNull()
            }
            if (epoch != transitions.epoch) return@launch // the profile changed meanwhile
            _versions.value = ui ?: tv.own.owntv.features.versions.VersionsUi.single(movie.id)
        }
    }

    /**
     * Ask AI's Watch now: the versions of [movieId] for the same version picker the details page uses (profile-scoped,
     * only versions in this customer's playlists). Null for a film with one version or a failed or slow lookup — the
     * card then plays as before. Shares no state with the details page.
     */
    suspend fun versionsFor(movieId: Long): tv.own.owntv.features.versions.VersionsUi? {
        val movie = movieDao.getById(movieId) ?: return null
        return kotlinx.coroutines.withTimeoutOrNull(VERSION_LOOKUP_TIMEOUT_MS) {
            runCatching { buildVersions(movie) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; SafeLog.w(TAG, "ask ai version lookup failed movieId=$movieId", it) }
                .getOrNull()
        }?.takeIf { it.hasChoice }
    }

    private suspend fun buildVersions(movie: MovieEntity): tv.own.owntv.features.versions.VersionsUi {
        val found = versionRepository.movieVersions(movie)
        if (found.size < 2) return tv.own.owntv.features.versions.VersionsUi.single(movie.id)
        val pid = currentProfileId()
        val caps = deviceVideo.caps
        val onExo = tv.own.owntv.features.versions.VersionOptions.startsOnExo(settings.vodEnginePreference.first())
        val favorites = favoriteIds.value
        val playlistNames = found.map { it.row.sourceId }.distinct().associateWith { sourceDao.getById(it)?.name }
        val options = found.map { v ->
            val progress = pid?.let { progressDao.get(it, MediaType.MOVIE, v.row.id) }
            tv.own.owntv.features.versions.VersionOptions.option(
                version = v,
                playlistName = playlistNames[v.row.sourceId],
                caps = caps,
                startsOnExo = onExo,
                positionMs = progress?.positionMs ?: 0,
                durationMs = progress?.durationMs ?: 0,
                completed = progress?.let { isMovieCompleted(it) } == true,
                progressUpdatedAt = progress?.updatedAt ?: 0,
                isFavorite = v.row.id in favorites,
            )
        }
        val titleKey = tv.own.owntv.features.versions.VersionOptions.titleKey(found)
        val remembered = pid?.let { settings.versionChoice(it, titleKey) }
        return tv.own.owntv.features.versions.VersionsUi(
            itemId = movie.id,
            ready = true,
            titleKey = titleKey,
            options = options,
            initialIndex = tv.own.owntv.features.versions.VersionChoice.initialIndex(options, remembered),
        )
    }

    /**
     * The customer picked [option] in the version picker. Remembers it for this profile and title, then
     * hands [onPlan] the film and where it starts ([VersionChoice.startPlan]); the screen plays it
     * through [play] — the one movie playback path. A second call while one is being prepared is ignored,
     * so a double OK never starts two sessions.
     */
    fun chooseVersion(
        ui: tv.own.owntv.features.versions.VersionsUi,
        option: tv.own.owntv.features.versions.VersionOption,
        onPlan: (MovieEntity, tv.own.owntv.features.versions.VersionChoice.StartPlan) -> Unit,
    ) {
        if (choosingVersion?.isActive == true) return
        val epoch = transitions.epoch
        choosingVersion = viewModelScope.launch {
            val movie = movieDao.getById(option.itemId) ?: return@launch
            val pid = currentProfileId()
            if (epoch != transitions.epoch) return@launch // chosen by the previous profile
            pid?.let { runCatching { settings.setVersionChoice(it, ui.titleKey, option.key) } }
            if (epoch != transitions.epoch) return@launch
            val durationMs = option.durationMs.takeIf { it > 0 } ?: movie.durationSecs?.takeIf { it > 0 }?.let { it * 1000L }
            onPlan(movie, tv.own.owntv.features.versions.VersionChoice.startPlan(option, durationMs, ui.options))
        }
    }

    /**
     * Play [movie] from its own saved position (unless finished) through [play] — what Search uses, so
     * a film started there saves progress, keeps history and reconnects exactly like one started here.
     */
    fun playWithSavedPosition(movie: MovieEntity) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            // BUG-011: the Resume setting applies here too. Search has no resume question of its own, so "Ask"
            // resumes as it always did here; "Never" now starts at 0, and a finished film starts at 0.
            val mode = settings.resumeMode.first().let { if (it == SettingsRepository.ResumeMode.ASK) SettingsRepository.ResumeMode.AUTO else it }
            val start = when (val plan = tv.own.owntv.core.player.ResumeStart.plan(mode, movie.id, savedProgress(movie))) {
                is tv.own.owntv.core.player.ResumeStart.Plan.Play -> plan.startMs
                is tv.own.owntv.core.player.ResumeStart.Plan.Ask -> plan.positionMs
            }
            playAskedAt(epoch, movie, start)
        }
    }

    private suspend fun savedProgress(movie: MovieEntity): PlaybackProgressEntity? =
        currentProfileId()?.let { progressDao.get(it, MediaType.MOVIE, movie.id) }

    /**
     * BUG-011: where Watch starts [movie] — Settings → Resume (Always / Ask / Never), a finished film from the start,
     * and only this film's own progress. The screen asks the resume question for [ResumeStart.Plan.Ask].
     */
    suspend fun startPlan(movie: MovieEntity): tv.own.owntv.core.player.ResumeStart.Plan =
        tv.own.owntv.core.player.ResumeStart.plan(settings.resumeMode.first(), movie.id, savedProgress(movie))

    /** BUG-011: the Resume setting applied to a version picker's own start point. */
    suspend fun startPlanAt(positionMs: Long): tv.own.owntv.core.player.ResumeStart.Plan =
        tv.own.owntv.core.player.ResumeStart.forPosition(settings.resumeMode.first(), positionMs)

    /**
     * BUG-014: whether starting [movie] plays in the app (so the screen opens the full-screen player) or goes to the
     * external player. A protected (DRM) title always plays here, whatever the setting — before, the screen read
     * the setting alone and a DRM film played with no player on screen.
     */
    fun opensInApp(movie: MovieEntity): Boolean = !externalPlayerOn.value || movie.drmConfig != null

    /** [opensInApp] for a start by id (Home rails, Continue Watching). */
    suspend fun opensInAppById(movieId: Long): Boolean =
        !externalPlayerOn.value || movieDao.getById(movieId)?.drmConfig != null

    /** Download states for the currently visible movies, keyed by movie id. */
    val downloadStates: StateFlow<Map<Long, DownloadEntity>> = ctx
        .flatMapLatest { c -> if (c.profileId < 0) flowOf(emptyList()) else downloadManager.observe(c.profileId) }
        .map { list -> list.filter { it.mediaType == MediaType.MOVIE }.associateBy { it.itemId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    fun download(movie: MovieEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, movie.categoryId, profileDao, categoryDao)) return@launch
            downloadManager.enqueue(
                profileId = pid,
                mediaType = MediaType.MOVIE,
                itemId = movie.id,
                title = movie.name,
                posterUrl = movie.posterUrl,
                streamUrl = movie.streamUrl,
                relativeDir = "Movies",
                fileName = "${StorageAccess.sanitize(movie.name)}.${movie.containerExt ?: StorageAccess.extOf(movie.streamUrl)}",
            )
        }
    }

    /** Downloaded OpenSubtitles subtitles for this movie (long-press "Delete subtitles" popup, §11). */
    suspend fun downloadedSubtitles(movie: MovieEntity): List<tv.own.owntv.core.database.dao.LinkedSubtitle> =
        subtitleController.downloadsForMovie(movie)

    fun deleteSubtitle(cacheId: Long) {
        viewModelScope.launch { subtitleController.deleteCached(cacheId) }
    }

    fun toggleFavorite(movie: MovieEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            if (favoriteIds.value.contains(movie.id)) favoriteDao.remove(pid, MediaType.MOVIE, movie.id)
            else favoriteDao.add(FavoriteEntity(profileId = pid, mediaType = MediaType.MOVIE, itemId = movie.id))
            refreshList() // the Favorites category uses a manual PagingSource — force a rebuild
        }
    }

    /** ≥95% of duration watched = completed (mirrors SeriesViewModel.isEpisodeCompleted). */
    fun isMovieCompleted(p: PlaybackProgressEntity): Boolean =
        p.durationMs > 0 && p.positionMs >= (p.durationMs * 0.95f).toLong()

    /** Mark a movie as watched (shows ✓) without playing it — same synthetic 1ms/1ms sentinel trick used
     *  for episodes (satisfies the ≥95% completed rule while keeping Play restarting from ~0). */
    fun markMovieWatched(movie: MovieEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            progressDao.save(
                PlaybackProgressEntity(profileId = pid, mediaType = MediaType.MOVIE, itemId = movie.id, positionMs = 1L, durationMs = 1L),
            )
            refreshWatchNext(pid) // BUG-036
        }
    }

    /** Mark a movie as unwatched — clears its resume position (removes the ✓ and any progress bar). */
    fun markMovieUnwatched(movie: MovieEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            progressDao.clear(pid, MediaType.MOVIE, movie.id)
            refreshWatchNext(pid) // BUG-036
        }
    }

    /**
     * True while the player still holds the movie [ref] was pinned for. Matches on the stable engine
     * pin key; rows with no `remoteId` have no such key and fall back to the stream URL, which for
     * those rows is exactly as stable as it always was (see `enginePinKey`).
     */
    private fun playerIsOn(ref: PlayingRef): Boolean =
        if (ref.contentKey != null) player.currentMediaContentKey == ref.contentKey
        else player.currentMediaUrl != null && player.currentMediaUrl == ref.movie.streamUrl

    /** Phase 10O Stage 6B-4: the film this view model started, if the player is still on it (its details page). */
    fun movieOnPlayer(): MovieEntity? = playingRef?.takeIf { !player.isLiveContent && playerIsOn(it) }?.movie

    /** The movie we started and its position and length, if the player is still on it. */
    private fun watchedNow(): Triple<PlayingRef, Long, Long>? {
        val ref = playingRef ?: return null
        if (player.isLiveContent || !playerIsOn(ref)) return null
        // Only a title that genuinely started has a position of its own; until then the player may
        // still hold the previous title's values, which must never become this title's resume point.
        val (pos, dur) = player.persistableVodProgress() ?: return null
        return Triple(ref, pos, dur)
    }

    /**
     * Phase 10N: the last position, saved for the profile that was watching, whichever one is active by the time it is
     * written. Only its saved place: nothing is published to the TV's home screen for a profile that has been left.
     */
    private fun saveBeforeProfileChange() {
        val (ref, pos, dur) = watchedNow() ?: return
        viewModelScope.launch {
            runCatching {
                progressDao.save(
                    PlaybackProgressEntity(profileId = ref.profileId, mediaType = MediaType.MOVIE, itemId = ref.movie.id, positionMs = pos, durationMs = dur),
                )
            }.onFailure { t -> SafeLog.w(TAG, "saveProgressNow progress save failed movieId=${ref.movie.id} profile=${ref.profileId}", t) }
        }
    }

    /** Persist the resume position if the player is still on the movie we started. */
    fun saveProgressNow() {
        val (ref, pos, dur) = watchedNow() ?: return
        val m = ref.movie
        viewModelScope.launch {
            // The position belongs to the profile that started playback. If the user switched
            // profiles mid-film, drop it rather than writing it into the new profile's list.
            val pid = currentProfileId() ?: return@launch
            if (pid != ref.profileId) return@launch
            SafeLog.d(TAG, "saveProgressNow movieId=${m.id} profile=$pid positionMs=$pos durationMs=$dur")
            runCatching {
                progressDao.save(
                    PlaybackProgressEntity(profileId = pid, mediaType = MediaType.MOVIE, itemId = m.id, positionMs = pos, durationMs = dur),
                )
            }.onFailure { t ->
                SafeLog.w(TAG, "saveProgressNow progress save failed movieId=${m.id} profile=$pid", t)
            }
            launcherIntegrationRepository.publishMovieProgress(pid, m.id, pos, dur)
        }
    }

    private suspend fun currentProfileId(): Long? {
        return profileDao.existingProfileIdOrNull(settings.activeProfileId.first())
    }

    fun enterMoveMode(movie: MovieEntity, key: LiveKey) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            val contextKey = when (key) {
                is LiveKey.Folder -> folderContextKeys.value[key.id] ?: return@launch
                is LiveKey.Custom -> key.id
                LiveKey.Favorites -> ContentOrderEntity.FAV_CONTEXT
                else -> return@launch
            }
            val items = when (key) {
                is LiveKey.Folder -> movieDao.snapshotByCategoryManual(key.id, pid, contextKey, 5000)
                is LiveKey.Custom -> customCategoryDao.snapshotMovies(pid, key.id, ctx.value.sourceIds.ifEmpty { listOf(-1L) }, 5000)
                LiveKey.Favorites -> movieDao.snapshotFavoritesManual(pid, contextKey, ctx.value.sourceIds.ifEmpty { listOf(-1L) }, 5000)
                LiveKey.History, LiveKey.All -> return@launch
            }
            val idx = items.indexOfFirst { it.id == movie.id }
            if (idx < 0) return@launch
            _moveState.value = MovieMoveState(items, idx, contextKey)
            // Manual order is only visible in playlist order, so Move switches the list to it — but that
            // is a means, not a choice the user made. Remember what they had so Cancel can put it back.
            // Default sort: whether that order was the customer's choice or the automatic default matters to Cancel.
            sortBeforeMove = VodSortBeforeMove(sortMode.value, saved = settings.savedSortMovies.first() != null)
            settings.setSortMovies(SettingsRepository.SortMode.PLAYLIST)
        }
    }

    /** The sort the user was on before [enterMoveMode] switched the list to playlist order. */
    private var sortBeforeMove: VodSortBeforeMove? = null

    fun moveUp() {
        val s = _moveState.value ?: return
        if (s.activeIndex == 0) return
        val list = s.items.toMutableList()
        val i = s.activeIndex
        list[i - 1] = s.items[i]; list[i] = s.items[i - 1]
        _moveState.value = s.copy(items = list, activeIndex = i - 1)
    }

    fun moveDown() {
        val s = _moveState.value ?: return
        if (s.activeIndex == s.items.size - 1) return
        val list = s.items.toMutableList()
        val i = s.activeIndex
        list[i + 1] = s.items[i]; list[i] = s.items[i + 1]
        _moveState.value = s.copy(items = list, activeIndex = i + 1)
    }

    fun commitMove() {
        val s = _moveState.value ?: return
        _moveState.value = null
        sortBeforeMove = null // the new order IS playlist order — staying on it is the point
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            contentOrderDao.replaceContext(
                profileId = pid,
                type = MediaType.MOVIE,
                contextKey = s.contextKey,
                rows = s.items.mapIndexed { i, m ->
                    ContentOrderEntity(profileId = pid, mediaType = MediaType.MOVIE, contextKey = s.contextKey, itemId = m.id, position = i)
                },
            )
        }
    }

    fun cancelMove() {
        _moveState.value = null
        // Cancel means nothing changed — including the sort Move switched away from.
        val previous = sortBeforeMove ?: return
        sortBeforeMove = null
        when (VodSortBeforeMove.onCancel(previous)) {
            VodSortBeforeMove.Restore.CHOICE -> viewModelScope.launch { settings.setSortMovies(previous.mode) }
            VodSortBeforeMove.Restore.AUTOMATIC -> viewModelScope.launch { settings.clearSortMovies() }
            VodSortBeforeMove.Restore.NOTHING -> Unit
        }
    }

    /** Hide the movie from all lists (undo via Settings → Customize Category → Hidden items). */
    fun hideMovie(movie: MovieEntity) {
        if (_selectedMovie.value?.id == movie.id) _selectedMovie.value = null
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.setItemHidden(pid, MediaType.MOVIE, CustomizeKeys.movie(movie), movie.name, true)
            refreshWatchNext(pid) // BUG-036
        }
    }

    fun removeFromHistory(movieId: Long) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            historyDao.remove(pid, MediaType.MOVIE, movieId)
            progressDao.clear(pid, MediaType.MOVIE, movieId)
            refreshWatchNext(pid) // BUG-036
            refreshList() // the History category uses a manual PagingSource — force a rebuild
        }
    }

    /**
     * BUG-036: Android TV's Continue (Watch Next) row was published only from the progress saves, so a film marked
     * watched, removed from history or hidden stayed there until the next sync. Rebuilt from the same rules now.
     */
    private suspend fun refreshWatchNext(profileId: Long) {
        runCatching { launcherIntegrationRepository.refreshProfile(profileId) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; SafeLog.w(TAG, "watch next refresh failed", it) }
    }

    private fun pagingSource(
        key: LiveKey,
        c: Ctx,
        query: String,
        sort: SettingsRepository.SortMode,
        coalesceDuringSync: Boolean,
    ): PagingSource<Int, MovieEntity> {
        val ids = c.sourceIds.ifEmpty { listOf(-1L) }
        val playlist = sort == SettingsRepository.SortMode.PLAYLIST
        val rating = sort == SettingsRepository.SortMode.RATING
        val dateAdded = sort == SettingsRepository.SortMode.DATE_ADDED
        // PERF-014: the grids that read only the catalogue refresh once per sync (see SyncCoalescedPagingSource);
        // Favorites, History, custom categories and manually ordered folders keep Room's own source.
        // Phase 9C: never while this profile hides a category (Kids' adult categories, or the user's own). A sync
        // can move a title the grid already shows into a hidden category; the held page would keep showing it
        // until the sync ended, so those grids keep Room's refresh on every commit. A change to the hidden set
        // itself (a new adult category, a category hidden now) rebuilds the pager at once either way.
        fun <V : Any> catalogOnly(source: PagingSource<Int, V>): PagingSource<Int, V> =
            if (coalesceDuringSync) tv.own.owntv.core.database.SyncCoalescedPagingSource(source) else source
        return if (query.isBlank()) when (key) {
            // Catch-up is a Live TV-only rail (channels have archives, movies don't), but the rail model
            // is shared across all three sections — so it degrades to All here rather than existing.
            LiveKey.All, LiveKey.Catchup -> when {
                rating -> catalogOnly(movieDao.pagingAllRating(ids))
                playlist -> catalogOnly(movieDao.pagingAllOriginal(ids))
                dateAdded -> catalogOnly(movieDao.pagingAllDateAdded(ids))
                else -> catalogOnly(movieDao.pagingAll(ids))
            }
            LiveKey.Favorites -> movieDao.pagingFavoritesManual(c.profileId, ContentOrderEntity.FAV_CONTEXT, ids)
            LiveKey.History -> movieDao.pagingHistory(c.profileId, ids)
            is LiveKey.Custom -> customCategoryDao.pagingMovies(c.profileId, key.id, ids)
            is LiveKey.Folder -> {
                val ctxKey = folderContextKeys.value[key.id] ?: ""
                when {
                    rating -> catalogOnly(movieDao.pagingByCategoryRating(key.id))
                    dateAdded -> catalogOnly(movieDao.pagingByCategoryDateAdded(key.id))
                    // Phase 10O (SERIES-AZ-ORDER-001): A–Z inside a folder is A–Z (it fell through to provider order
                    // since eb31a793). A manual order is shown in Playlist sort only, as in every other section.
                    sort == SettingsRepository.SortMode.ALPHA -> catalogOnly(movieDao.pagingByCategoryAlpha(key.id))
                    // C3 fast path: no manual order in this folder → the plain indexed query has
                    // the identical (sortOrder, name) order without the join-sort.
                    ctxKey !in orderedContexts.value -> catalogOnly(movieDao.pagingByCategory(key.id))
                    else -> movieDao.pagingByCategoryManual(key.id, c.profileId, ctxKey)
                }
            }
        } else when (key) {
            // PERF-012: same rows, order and paging as Room's source, counted without the sort.
            LiveKey.All, LiveKey.Catchup -> catalogOnly(
                searchPaging?.movies(query, ids, dateAdded)
                    ?: if (dateAdded) movieDao.searchAllDateAdded(query, ids) else movieDao.searchAll(query, ids),
            )
            LiveKey.Favorites -> movieDao.searchFavorites(query, c.profileId, ids)
            LiveKey.History -> movieDao.searchHistory(query, c.profileId, ids)
            is LiveKey.Custom -> customCategoryDao.searchMovies(query, c.profileId, key.id, ids)
            is LiveKey.Folder ->
                if (dateAdded) catalogOnly(movieDao.searchInCategoryDateAdded(query, key.id))
                else catalogOnly(movieDao.searchInCategory(query, key.id))
        }
    }

    /**
     * Phase 10O Stage 6A (FAV-COUNT-HIDDEN-001): the rail count, with the same filters as the list — the profile's
     * playlists, its hidden (and for Kids adult) categories, its hidden titles and, for a folder, titles moved out.
     */
    private fun countFlow(key: LiveKey, rules: SectionRules): Flow<Int> {
        val c = Ctx(rules.profileId, rules.sourceIds)
        val ids = c.sourceIds.ifEmpty { listOf(-1L) }
        val hiddenCats = rules.hiddenCategoryIds.toList()
        val byKey: suspend (List<String>) -> List<tv.own.owntv.core.database.dao.HiddenKeyRow> = { keys -> movieDao.rowsByCustomizeKey(ids, keys) }
        return when (key) {
            LiveKey.All, LiveKey.Catchup -> visibleCount(
                if (hiddenCats.isEmpty()) movieDao.countAll(ids) else movieDao.countAllExcluding(ids, hiddenCats),
            ) { hiddenRowsInScope(rules, emptyList(), byKey) { { true } } }
            LiveKey.Favorites -> visibleCount(movieDao.countFavoritesExcluding(c.profileId, ids, hiddenCats)) {
                hiddenRowsInScope(rules, emptyList(), byKey) {
                    val favs = favoriteDao.observeFavoriteIds(c.profileId, MediaType.MOVIE).first().toSet()
                    return@hiddenRowsInScope { row -> row.id in favs }
                }
            }
            LiveKey.History -> visibleCount(movieDao.countHistoryExcluding(c.profileId, ids, hiddenCats)) {
                hiddenRowsInScope(rules, emptyList(), byKey) {
                    val watched = historyDao.itemIdsOnce(c.profileId, MediaType.MOVIE).toSet()
                    return@hiddenRowsInScope { row -> row.id in watched }
                }
            }
            is LiveKey.Custom -> visibleCount(customCategoryDao.countMembersExcluding(c.profileId, MediaType.MOVIE, key.id, ids, hiddenCats)) {
                hiddenRowsInScope(rules, emptyList(), byKey) {
                    val members = customCategoryDao.itemIds(c.profileId, MediaType.MOVIE, key.id).toSet()
                    return@hiddenRowsInScope { row -> row.id in members }
                }
            }
            is LiveKey.Folder -> {
                val folderContext = folderContextKeys.value[key.id]
                val movedOut = folderContext?.let { ctxKey -> rules.customizations.movedFromOrigin.filterValues { it == ctxKey }.keys }.orEmpty()
                visibleCount(movieDao.countByCategory(key.id)) {
                    hiddenRowsInScope(rules, movedOut, byKey) { { row -> row.categoryId == key.id } }
                }
            }
        }
    }

    // Remember the last selected category (Settings → Browsing & lists → "Remember last category —
    // Movies", on by default), per profile (Phase 10O Stage 6A, see SectionSelection). Declared LAST in the class so
    // railItems is already assigned when this init runs. Mirrors LiveViewModel and SeriesViewModel.
    init {
        selection = SectionSelection(
            scope = viewModelScope,
            section = MediaType.MOVIE,
            selected = _selected,
            settings = settings,
            transitions = transitions,
            rules = rules,
            railItems = { railItems },
            remember = settings.rememberCategoryMovies,
        )
        selection.start()
    }

    private companion object {
        /** A version lookup slower than this lets Watch play the opened film directly. */
        const val VERSION_LOOKUP_TIMEOUT_MS = 3_000L
        const val TAG = "OwnTVHome"
        val defaultRail = listOf(
            LiveRailItem(LiveKey.Favorites, icon = OwnTVIcon.FAVORITE),
            LiveRailItem(LiveKey.History, icon = OwnTVIcon.HISTORY),
            LiveRailItem(LiveKey.All),
        )
    }
}
