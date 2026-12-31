@file:OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)

package tv.own.owntv.features.series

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
import kotlinx.coroutines.isActive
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
import tv.own.owntv.core.catalog.VodSortBeforeMove
import tv.own.owntv.core.catalog.VodSortDefaults
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.customize.applyCustomizations
import tv.own.owntv.core.customize.applyCustomizationsWithCustoms
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ContentOrderDao
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.dao.FavoriteDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SeriesSortOrderDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.util.throttleLatest
import tv.own.owntv.core.download.DownloadManager
import tv.own.owntv.core.repository.SeriesRepository
import tv.own.owntv.core.storage.StorageAccess
import tv.own.owntv.features.live.LiveKey
import tv.own.owntv.features.live.SectionSelection
import tv.own.owntv.features.live.effectiveKey
import tv.own.owntv.features.live.hiddenRowsInScope
import tv.own.owntv.features.live.visibleCount
import tv.own.owntv.features.customize.MoveTarget
import tv.own.owntv.features.live.LiveRailItem
import tv.own.owntv.core.profiles.ProfileTransitions
import tv.own.owntv.core.profiles.SectionRules
import tv.own.owntv.core.profiles.currentOnly
import tv.own.owntv.core.profiles.currentPages
import tv.own.owntv.core.profiles.sectionRules
import tv.own.owntv.core.profiles.whileProfileShown
import tv.own.owntv.core.repository.currentProfileSources
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.MediaMeta
import tv.own.owntv.player.OwnTVPlayer
import tv.own.owntv.player.PlaylistItem
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.core.diagnostics.SafeLog

class SeriesViewModel(
    private val seriesDao: SeriesDao,
    private val categoryDao: CategoryDao,
    private val favoriteDao: FavoriteDao,
    private val historyDao: HistoryDao,
    private val progressDao: ProgressDao,
    private val profileDao: ProfileDao,
    private val sourceDao: SourceDao,
    private val seriesRepository: SeriesRepository,
    private val settings: SettingsRepository,
    private val customize: CustomizationStore,
    private val player: OwnTVPlayer,
    private val downloadManager: DownloadManager,
    private val launcherIntegrationRepository: LauncherIntegrationRepository,
    private val contentOrderDao: ContentOrderDao,
    private val customCategoryDao: CustomCategoryDao,
    private val seriesSortOrderDao: SeriesSortOrderDao,
    private val metadata: tv.own.owntv.core.metadata.MetadataRepository,
    private val externalPlayerLauncher: tv.own.owntv.core.player.ExternalPlayerLauncher,
    private val streamUrlResolver: tv.own.owntv.core.stalker.StreamUrlResolver,
    private val subtitleController: tv.own.owntv.core.subtitles.SubtitleController,
    private val versionRepository: tv.own.owntv.core.catalog.versions.VersionRepository,
    private val deviceVideo: tv.own.owntv.core.player.DeviceVideoCapabilities,
    /** PERF-012: the "All" searches with a direct count; absent only in hand-built unit tests (Room's source then). */
    private val searchPaging: tv.own.owntv.core.database.CatalogSearchPaging? = null,
    private val transitions: ProfileTransitions = ProfileTransitions(),
) : ViewModel() {

    data class SeriesMoveState(val items: List<SeriesEntity>, val activeIndex: Int, val contextKey: String)
    private val _moveState = MutableStateFlow<SeriesMoveState?>(null)
    val moveState: StateFlow<SeriesMoveState?> = _moveState.asStateFlow()

    private data class Ctx(val profileId: Long, val sourceIds: List<Long>)
    /** BUG-047: the final playback check (shared content rules, playlist ownership, fail closed). */
    private val playbackAccess = tv.own.owntv.core.content.VodPlaybackAccess(
        settings, profileDao, sourceDao, tv.own.owntv.features.home.HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao),
    )

    // Observe the active profile's sources reactively so adding/removing a playlist refreshes Series
    // immediately (was read once at startup, so a new playlist showed nothing until app restart).
    private val ctx: StateFlow<Ctx> = currentProfileSources(settings, sourceDao)
        .map { aps -> Ctx(aps.profileId, aps.seriesSourceIds) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, Ctx(-1L, emptyList()))

    /** For values that belong to a profile: kept between screens, but never into the next profile (Phase 10N). */
    private val whileShown = whileProfileShown(settings.activeProfileId)

    private val folderContextKeys: StateFlow<Map<Long, String>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) flowOf(emptyMap())
            else categoryDao.observe(c.sourceIds, MediaType.SERIES).map { cats ->
                cats.associateBy({ it.id }, { CustomizeKeys.category(it) })
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Contexts that actually have manual-order rows (C3): only those folders pay the
     *  unindexable content_order join-sort; everything else stays on the plain indexed query. */
    private val orderedContexts: StateFlow<Set<String>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) flowOf(emptySet())
            else contentOrderDao.observeContextKeys(c.profileId, MediaType.SERIES).map { it.toSet() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** This profile's hide/rename/reorder customizations for Series. */
    private val custom: StateFlow<SectionCustomizations> = ctx
        .currentOnly(owner = { it.profileId }, none = SectionCustomizations()) { c ->
            if (c.profileId < 0) flowOf(SectionCustomizations())
            else customize.observe(c.profileId, MediaType.SERIES)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, SectionCustomizations())

    /** The user's custom combined categories with live member counts — the "Move to…" dialog's list. */
    val moveTargets: StateFlow<List<MoveTarget>> = combine(ctx, custom) { c, cust -> c to cust }
        .flatMapLatest { (c, cust) ->
            if (c.profileId < 0 || cust.customCategories.isEmpty()) flowOf(emptyList())
            else customCategoryDao.observeCountsByContexts(
                c.profileId,
                MediaType.SERIES,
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
            customize.createCustomCategory(pid, MediaType.SERIES, name)
        }
    }

    /**
     * Moves (or copies, [keepInOrigin]) one series into a custom category (issue #87). The item is
     * appended at the category's tail (maxPosition + 1). Without [keepInOrigin] the item leaves its
     * origin: a favorite row is deleted, a custom-category membership row is deleted, and a provider
     * folder is marked in movedFromOrigin — the pager chain then drops it from that folder while
     * keeping it in All / search / recent.
     */
    fun moveToCategory(itemKey: String, itemId: Long, originKey: String, targetId: String, keepInOrigin: Boolean) {
        if (targetId == originKey) return
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customCategoryDao.appendItem(pid, MediaType.SERIES, targetId, itemId)
            if (!keepInOrigin) {
                when {
                    originKey == ContentOrderEntity.FAV_CONTEXT -> favoriteDao.remove(pid, MediaType.SERIES, itemId)
                    CustomizeKeys.isCustom(originKey) -> customCategoryDao.deleteItem(pid, MediaType.SERIES, originKey, itemId)
                    else -> customize.setItemMovedFromOrigin(pid, MediaType.SERIES, itemKey, originKey, moved = true)
                }
            }
        }
    }

    /**
     * Category DB ids of this profile's hidden Series categories — so hiding a category hides its
     * series everywhere (All, search, Home rails), not just the rail folder (mirrors Live TV).
     */
    // Phase 10N: null until the profile's own rules have loaded, and then nothing is listed.
    private val rules: StateFlow<SectionRules?> = sectionRules(
        ctx.map { it.profileId to it.sourceIds }, MediaType.SERIES, customize, categoryDao, profileDao,
    ).stateIn(viewModelScope, whileShown, null)

    /**
     * The order the list uses: the customer's saved choice, else the automatic default for this profile's playlists
     * ([VodSortDefaults]: Date added — the series' `last_modified ?: added` — when it can see a dated series, else
     * playlist order). With a saved choice nothing is looked up. Decided once per screen visit (and again on a profile
     * or playlist change), never because a sync wrote while the customer browses. Null until known: the list waits
     * rather than flashing another order first (this used to start as A–Z).
     */
    private val effectiveSort: StateFlow<SettingsRepository.SortMode?> = VodSortDefaults.effectiveSort(
        saved = settings.savedSortSeries,
        rules = rules,
        scopeOf = { it.profileId to it.sourceIds },
        automatic = ::automaticSort,
    ).stateIn(viewModelScope, whileShown, null)

    /** List ordering for the sort chip, the folder rail and Move mode. */
    val sortMode: StateFlow<SettingsRepository.SortMode> = effectiveSort.filterNotNull()
        .stateIn(viewModelScope, whileShown, VodSortDefaults.WHEN_DATED)

    private suspend fun automaticSort(r: SectionRules): SettingsRepository.SortMode = try {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            VodSortDefaults.automatic(
                VodSortDefaults.hasVisibleDatedTitle(
                    hiddenItemCount = r.customizations.hiddenItems.size,
                    rows = { limit ->
                        seriesDao.datedTitles(r.sourceIds.ifEmpty { listOf(-1L) }, VodSortDefaults.hiddenCategoryArg(r.hiddenCategoryIds), limit)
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
            settings.setSortSeries(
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
    // PagingSource. Without this, unfavouriting on the Favorites category leaves the removed series in
    // the paged snapshot, which breaks focus restore (the stale row disposes under focus).
    private val _listRefresh = MutableStateFlow(0)
    private fun refreshList() { _listRefresh.value++ }

    private val _search = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _search.asStateFlow()

    private val _selectedSeries = MutableStateFlow<SeriesEntity?>(null)
    val selectedSeries: StateFlow<SeriesEntity?> = _selectedSeries.asStateFlow()

    /** On-demand TMDB enrichment for the focused series (show-level), tagged with the series id to avoid
     *  stale meta during the debounce. Null when off or no confident match. */
    /** Bumped by [refetchSeriesMeta] to force the focused series' TMDB resolve to re-run after clearing its cache. */
    private val _seriesMetaTick = MutableStateFlow(0L)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val selectedSeriesMeta: StateFlow<SeriesMeta?> = combine(_selectedSeries, _seriesMetaTick) { s, tick -> s to tick }
        .distinctUntilChanged { a, b -> a.first?.id == b.first?.id && a.second == b.second }
        // See MetadataRepository.FOCUS_DEBOUNCE_MS — 700 ms so scrolling past cards costs nothing.
        .debounce(tv.own.owntv.core.metadata.MetadataRepository.FOCUS_DEBOUNCE_MS)
        .mapLatest { (s, _) ->
            if (s == null) null
            else SeriesMeta(s.id, runCatching { metadata.resolveSeries(s, allowNetwork = false) }.getOrNull())
        }
        .stateIn(viewModelScope, whileShown, null)

    data class SeriesMeta(val seriesId: Long, val cache: tv.own.owntv.core.database.entity.MetadataCacheEntity?)

    /** Source mode (plan §4.1) — the pane/details use it to flip provider/TMDB precedence. */
    val metadataMode: StateFlow<tv.own.owntv.core.metadata.MetadataMode> = settings.metadataMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), tv.own.owntv.core.metadata.MetadataMode.PROVIDER_PLUS_TMDB)

    private val _openedSeries = MutableStateFlow<SeriesEntity?>(null)
    val openedSeries: StateFlow<SeriesEntity?> = _openedSeries.asStateFlow()

    /**
     * Rich metadata for the currently opened series (Xtream info block).
     */
    private val _openedSeriesMeta = MutableStateFlow<tv.own.owntv.core.parser.XtProviderMetadata?>(null)
    val openedSeriesMeta: StateFlow<tv.own.owntv.core.parser.XtProviderMetadata?> = _openedSeriesMeta.asStateFlow()
    /** The show [openedSeriesMeta] was loaded (or is loading) for; null when nothing has asked yet. */
    private var openedMetaSeriesId: Long? = null

    // The series whose episode queue is currently playing — drives the player HUD's favorite toggle
    // (distinct from _openedSeries, which tracks the browse/detail selection).
    private val _playingSeries = MutableStateFlow<SeriesEntity?>(null)
    val playingSeries: StateFlow<SeriesEntity?> = _playingSeries.asStateFlow()

    // --- Download status for poster-panel strips (display-only) ---

    /** Active episode-download rows keyed by episode id — for the focused-episode strip. */
    val episodeDownloadStates: StateFlow<Map<Long, DownloadEntity>> = ctx
        .flatMapLatest { c -> if (c.profileId < 0) flowOf(emptyList()) else downloadManager.observe(c.profileId) }
        .map { list -> list.filter { it.mediaType == MediaType.EPISODE }.associateBy { it.itemId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** All episode downloads for the grid-selected series (entire-series aggregate strip). */
    val selectedSeriesDownloads: StateFlow<List<DownloadEntity>> = _selectedSeries
        .flatMapLatest { s -> if (s == null) flowOf(emptyList()) else downloadManager.observeForSeries(s.id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** All episode downloads for the opened series (aggregate strip inside the episode view). */
    val openedSeriesDownloads: StateFlow<List<DownloadEntity>> = _openedSeries
        .flatMapLatest { s -> if (s == null) flowOf(emptyList()) else downloadManager.observeForSeries(s.id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _selectedSeason = MutableStateFlow(1)
    val selectedSeason: StateFlow<Int> = _selectedSeason.asStateFlow()

    private val _lastPlayedEpisodeId = MutableStateFlow<Long?>(null)
    val lastPlayedEpisodeId: StateFlow<Long?> = _lastPlayedEpisodeId.asStateFlow()

    private val _episodesLoading = MutableStateFlow(false)
    val episodesLoading: StateFlow<Boolean> = _episodesLoading.asStateFlow()

    /**
     * The queue item the player is actually on, pinned when it starts playing — the only thing a
     * resume position may be written against.
     *
     * Progress used to be matched by searching the *opened* series' episode list for the player's
     * current URL, and the profile was read at save time. Both were wrong: open a different series
     * while an episode plays and the match silently stopped saving, a Stalker episode URL is minted
     * per play and never matched at all, and switching profile mid-episode wrote the position into
     * the new profile's Continue Watching.
     */
    private data class PlayingEpisodeRef(val episode: EpisodeEntity, val profileId: Long, val contentKey: String?)

    private var playingEpisodeRef: PlayingEpisodeRef? = null

    init {
        // Periodically persist the playing episode's resume position (same cadence as movies).
        // Episodes were previously *read* on play but never saved — resume never actually worked.
        // This is the crash backstop; the real saves are on pause and on leaving the player.
        viewModelScope.launch {
            while (isActive) {
                delay(10_000)
                saveEpisodeProgressNow()
            }
        }
        // Save on pause too — pausing and walking away otherwise loses up to 10s, and everything
        // since the last tick if the app is killed while paused.
        viewModelScope.launch {
            var wasPlaying = false
            player.isPlaying.collect { playing ->
                if (wasPlaying && !playing) saveEpisodeProgressNow()
                wasPlaying = playing
            }
        }
        // Auto-play continuation across seasons: the player advances within a season itself, then signals
        // here when a season's last episode finishes so we can start the next season's first episode.
        viewModelScope.launch {
            player.queueEnded.collect { continueToNextSeason() }
        }
        // BUG-037: a customer's Next / Previous saves the outgoing episode first (its position is still readable).
        player.beforeQueueStep = { saveEpisodeProgressNow() }
        // In-season advance (auto-next / HUD prev-next) happens inside the player — re-point the
        // subtitle context at the NEW episode (subtitle plan Phase 5), else a subtitle search or §9
        // restore mid-episode-2 would still target episode 1. Index into the queue this VM submitted.
        viewModelScope.launch {
            player.queueItemChanged.collect { index ->
                val q = playingQueue ?: return@collect
                val ep = q.episodes.getOrNull(index) ?: return@collect
                // The auto-advanced episode is now the one progress is saved against. No flush of the
                // outgoing one here: the player already loaded the new item, so its position has been
                // reset and saving now would overwrite a finished episode with ~0.
                playingEpisodeRef = PlayingEpisodeRef(
                    ep, q.profileId, tv.own.owntv.core.player.enginePinKey(q.show.sourceId, "EPISODE", ep.remoteId),
                )
                subtitleController.setEpisode(q.profileId, q.show, ep, q.parentTmdbId)
            }
        }
    }

    /** The episode queue currently loaded into the player, for mapping its index signals back to
     *  episodes (subtitle context on auto-advance). Replaced on every [playEpisodeQueue]. */
    private data class PlayingQueue(
        val show: SeriesEntity,
        val episodes: List<EpisodeEntity>,
        val profileId: Long,
        val parentTmdbId: Long?,
    )

    private var playingQueue: PlayingQueue? = null

    /** BUG-013: the one next-season start in flight, so a repeated end signal never starts two. */
    private var seasonRollJob: kotlinx.coroutines.Job? = null

    /**
     * A season's last episode finished with auto-play on — start the next season's first episode, if any.
     *
     * BUG-013: the finished episode is the one the player is actually on ([playingEpisodeRef], re-pinned on every
     * in-season advance) in the queue this view model submitted ([playingQueue]). Before, it was matched by stream
     * URL within whichever series page was open, so Stalker (URLs minted per play), another open series and the mini
     * player never continued; and only season n+1 counted, so a gap (1, 2, 4) stopped. The episode list is read
     * fresh (newly added episodes count, deleted ones do not), within the same series row (a 4K version's queue
     * never continues into the 1080p version), and the start still goes through [playEpisodeQueue] and its BUG-047
     * check. Nothing happens once the customer has left or something else plays.
     */
    private fun continueToNextSeason() {
        // Phase 10O Stage 6B-4: an end this view model cannot continue is the end of the title; the player leaves for
        // the details page (it ignores the call when another item has started since the signal).
        val ref = playingEpisodeRef ?: return player.finishAfterQueueEnded()
        val queue = playingQueue ?: return player.finishAfterQueueEnded()
        if (ref.episode.seriesId != queue.show.id || !playerIsOn(ref)) return
        val epoch = transitions.epoch
        seasonRollJob?.cancel()
        seasonRollJob = viewModelScope.launch {
            val all = runCatching { seriesDao.episodesBySeriesOnce(queue.show.id) }.getOrElse { t ->
                if (t is kotlinx.coroutines.CancellationException) throw t
                SafeLog.w(TAG, "next season lookup failed seriesId=${queue.show.id}", t)
                emptyList()
            }
            val nextEpisode = EpisodeQueues.nextSeasonFirst(all, ref.episode)
            if (nextEpisode == null) { // the series is finished
                if (playingEpisodeRef === ref && playerIsOn(ref)) player.finishAfterQueueEnded()
                return@launch
            }
            if (playingEpisodeRef !== ref || !playerIsOn(ref)) return@launch // left, or another title started meanwhile
            playQueueAskedAt(epoch, queue.show, EpisodeQueues.seasonQueue(all, nextEpisode), nextEpisode, 0, openPage = false)
        }
    }

    /**
     * True while the player still holds the episode [ref] was pinned for. Matches on the stable engine
     * pin key; rows with no `remoteId` have no such key and fall back to the stream URL, which for
     * those rows is exactly as stable as it always was (see `enginePinKey`).
     */
    private fun playerIsOn(ref: PlayingEpisodeRef): Boolean =
        if (ref.contentKey != null) player.currentMediaContentKey == ref.contentKey
        else player.currentMediaUrl != null && player.currentMediaUrl == ref.episode.streamUrl

    /** Phase 10O Stage 6B-4: the series of the episode the player is on, if this view model started it (its details page). */
    fun seriesOnPlayer(): SeriesEntity? {
        val ref = playingEpisodeRef ?: return null
        val queue = playingQueue ?: return null
        if (player.isLiveContent || !playerIsOn(ref) || ref.episode.seriesId != queue.show.id) return null
        return queue.show
    }

    /** The episode the player is on and its position and length. */
    private fun watchedNow(): Triple<PlayingEpisodeRef, Long, Long>? {
        val ref = playingEpisodeRef ?: return null
        if (player.isLiveContent || !playerIsOn(ref)) return null
        // Only a title that genuinely started has a position of its own; until then the player may
        // still hold the previous title's values, which must never become this title's resume point.
        val (pos, dur) = player.persistableVodProgress() ?: return null
        return Triple(ref, pos, dur)
    }

    /** Phase 10N: as for movies: the last position, saved for the profile that was watching, and published nowhere. */
    private fun saveBeforeProfileChange() {
        val (ref, pos, dur) = watchedNow() ?: return
        viewModelScope.launch {
            runCatching {
                progressDao.save(
                    PlaybackProgressEntity(profileId = ref.profileId, mediaType = MediaType.EPISODE, itemId = ref.episode.id, positionMs = pos, durationMs = dur),
                )
            }.onFailure { t -> SafeLog.w(TAG, "saveEpisodeProgressNow progress save failed episodeId=${ref.episode.id} profile=${ref.profileId}", t) }
        }
    }

    /** Saves the position of the episode the player is actually on — including one the player itself
     *  switched to via prev/next or auto-advance, which re-pins the ref in [init]. */
    fun saveEpisodeProgressNow() {
        val (ref, pos, dur) = watchedNow() ?: return
        val ep = ref.episode
        viewModelScope.launch {
            // The position belongs to the profile that started playback. If the user switched
            // profiles mid-episode, drop it rather than writing it into the new profile's list.
            val pid = currentProfileId() ?: return@launch
            if (pid != ref.profileId) return@launch
            SafeLog.d(TAG, "saveEpisodeProgressNow episodeId=${ep.id} profile=$pid positionMs=$pos durationMs=$dur")
            runCatching {
                progressDao.save(
                    PlaybackProgressEntity(profileId = pid, mediaType = MediaType.EPISODE, itemId = ep.id, positionMs = pos, durationMs = dur),
                )
            }.onFailure { t ->
                SafeLog.w(TAG, "saveEpisodeProgressNow progress save failed episodeId=${ep.id} profile=$pid", t)
            }
            if (watchNextRestoreCheckedFor !== ref) { // BUG-036: once per start, before this episode is published
                watchNextRestoreCheckedFor = ref
                restoreWatchNextOnPlay(pid, ep.seriesId)
            }
            launcherIntegrationRepository.publishEpisodeProgress(pid, ep.id, pos, dur)
        }
    }

    val railItems: StateFlow<List<LiveRailItem>> = ctx
        .currentOnly(owner = { it.profileId }, none = defaultRail) { c ->
            if (c.profileId < 0) flowOf(defaultRail)
            else combine(
                categoryDao.observe(c.sourceIds, MediaType.SERIES),
                customize.observe(c.profileId, MediaType.SERIES),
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

    val series: Flow<PagingData<SeriesEntity>> = combine(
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
                else paging.filter { s ->
                    CustomizeKeys.series(s) !in cust.hiddenItems &&
                        (s.categoryId == null || s.categoryId !in rules.hiddenCategoryIds) &&
                        // Moved-out items leave ONLY their origin folder (they stay in All/search).
                        (movedFrom[CustomizeKeys.series(s)]?.let { origin ->
                            key !is LiveKey.Folder || origin != folderContextKeys.value[key.id]
                        } ?: true)
                }.map { s ->
                    // Bulk-renamed titles (Customize items screen) show here like Live TV does.
                    cust.itemNames[CustomizeKeys.series(s)]?.let { s.copy(name = it) } ?: s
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
        .currentOnly(owner = { it.profileId }, none = emptyList()) { favoriteDao.observeFavoriteIds(it.profileId, MediaType.SERIES) }
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val episodes: StateFlow<List<EpisodeEntity>> = _openedSeries
        .currentOnly(owner = { it?.id }, none = emptyList()) { s -> if (s == null) flowOf(emptyList()) else seriesDao.episodesBySeries(s.id) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Per-episode resume progress for the open series (keyed by episode id). Reactive so the UI's watched
     *  indicators, season counts, "Hide watched" filter, and "Next up" card update the instant a position
     *  is saved — no manual refresh needed. Re-seeds when the profile or open series changes. */
    val episodeProgress: StateFlow<Map<Long, PlaybackProgressEntity>> =
        combine(ctx, _openedSeries) { c, s -> c to s }
            .currentOnly(owner = { (c, s) -> c.profileId to s?.id }, none = emptyList()) { (c, s) ->
                if (c.profileId < 0 || s == null) flowOf(emptyList())
                else progressDao.observeSeriesEpisodeProgress(c.profileId, s.id)
            }
            .map { list -> list.associateBy { it.itemId } }
            .stateIn(viewModelScope, whileShown, emptyMap())

    /** Episode ids in the open series that have been watched to ≥95% — drives ✓ marks, season "x/y" counts,
     *  and the "Hide watched" filter. */
    val completedEpisodeIds: StateFlow<Set<Long>> = episodeProgress
        .map { prog -> prog.values.filter { isEpisodeCompleted(it) }.map { it.itemId }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** The episode to surface as the "Next up" Play card: the last-watched one if still in progress (resume),
     *  the first episode after a completed one, the first episode when nothing's been watched yet, or null
     *  once the whole series is finished (card hides). Mirrors LauncherRecommendationPlanner's CONTINUE/NEXT
     *  logic (threshold 0.95). */
    val nextUpEpisodeId: StateFlow<Long?> = combine(episodes, episodeProgress) { eps, prog ->
        if (eps.isEmpty()) null
        else {
            val ordered = eps.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
            val lastWatched = prog.values.maxByOrNull { it.updatedAt }
            when {
                lastWatched == null -> ordered.first().id
                isEpisodeCompleted(lastWatched) -> {
                    val idx = ordered.indexOfFirst { it.id == lastWatched.itemId }
                    if (idx in 0 until ordered.size - 1) ordered[idx + 1].id else null
                }
                else -> ordered.firstOrNull { it.id == lastWatched.itemId }?.id
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** "Hide watched" toggle for the episode list (off by default). */
    private val _hideWatched = MutableStateFlow(false)
    val hideWatched: StateFlow<Boolean> = _hideWatched.asStateFlow()
    fun setHideWatched(value: Boolean) { _hideWatched.value = value }

    /** ≥95% of duration watched = completed (mirrors LauncherRecommendationPlanner.isCompleted). */
    private fun isEpisodeCompleted(p: PlaybackProgressEntity): Boolean =
        p.durationMs > 0 && p.positionMs >= (p.durationMs * 0.95f).toLong()

    /** Mark an episode as watched (shows ✓) without playing it. A 1ms/1ms sentinel satisfies the ≥95%
     *  completed rule while keeping Play restarting from ~0 (NOT the end) — a real positionMs=durationMs
     *  would make AUTO/ASK resume jump to the credits. Replaces any existing resume position; the fresh
     *  updatedAt also re-orders "next up" past it. Reactive, so the ✓ appears immediately. */
    fun markEpisodeWatched(episode: EpisodeEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            progressDao.save(
                PlaybackProgressEntity(profileId = pid, mediaType = MediaType.EPISODE, itemId = episode.id, positionMs = 1L, durationMs = 1L),
            )
            refreshWatchNext(pid) // BUG-036
        }
    }

    /** Mark an episode as unwatched — clears its resume position (removes the ✓ and any progress bar). */
    fun markEpisodeUnwatched(episode: EpisodeEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            progressDao.clear(pid, MediaType.EPISODE, episode.id)
            refreshWatchNext(pid) // BUG-036
        }
    }

    fun select(key: LiveKey) { if (::selection.isInitialized) selection.choose(key) else _selected.value = key }
    fun setSearchQuery(query: String) { _search.value = query }
    fun onSeriesFocused(s: SeriesEntity) { _selectedSeries.value = s }

    /**
     * Manual "Refetch TMDB details" (plan §11.2 U5a): clear this series' cached match/details (incl. a 7-day
     * negative cache) and re-trigger [metadata.resolveSeries] for the focused series via the series meta tick.
     */
    fun refetchSeriesMeta(series: SeriesEntity) {
        viewModelScope.launch {
            runCatching { metadata.clearSeries(series) }
            _seriesMetaTick.value++
        }
    }

    /**
     * Prefill for the "Set TMDB name" dialog (plan §11.2 U5b): the saved override if any, else the cleaned
     * provider title. [hasOverride] drives the dialog's Clear button. Episodes inherit the series match, so
     * the override lives at the series level (no separate episode override).
     */
    data class TmdbNamePrefill(val title: String, val year: Int?, val hasOverride: Boolean)

    suspend fun seriesTmdbNamePrefill(series: SeriesEntity): TmdbNamePrefill {
        metadata.seriesOverride(series)?.let { return TmdbNamePrefill(it.title, it.year, hasOverride = true) }
        val norm = tv.own.owntv.core.metadata.TitleNormalizer.normalize(series.name)
        return TmdbNamePrefill(norm.query, series.year ?: norm.year, hasOverride = false)
    }

    /** Save the hand-typed override and force a re-resolve under the new query (plan §11.2 U5b). */
    fun setSeriesTmdbName(series: SeriesEntity, title: String, year: Int?) {
        viewModelScope.launch {
            runCatching { metadata.setSeriesOverride(series, title, year) }
            _seriesMetaTick.value++
        }
    }

    /** Remove the override and re-resolve with the cleaned provider title (plan §11.2 U5b). */
    fun clearSeriesTmdbName(series: SeriesEntity) {
        viewModelScope.launch {
            runCatching { metadata.clearSeriesOverride(series) }
            _seriesMetaTick.value++
        }
    }

    /**
     * Season/episode order for the OPEN series (the "Sorting" popup). Per profile and per series,
     * backed by [SeriesSortOrderDao]; a show the user never changed reports [SeriesOrder.DEFAULT].
     *
     * PRESENTATION ONLY — playback (autoplay next episode) always runs in episode-number order.
     */
    data class SeriesOrder(val seasonsDescending: Boolean = false, val episodesDescending: Boolean = false) {
        companion object { val DEFAULT = SeriesOrder() }
    }

    val seriesOrder: StateFlow<SeriesOrder> = combine(ctx, _openedSeries) { c, s -> c.profileId to s }
        .flatMapLatest { (profileId, show) ->
            if (show == null || profileId < 0) flowOf(SeriesOrder.DEFAULT)
            else seriesSortOrderDao.observe(profileId, show.id).map { row ->
                if (row == null) SeriesOrder.DEFAULT
                else SeriesOrder(row.seasonsDescending, row.episodesDescending)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SeriesOrder.DEFAULT)

    /** Applied immediately from the popup; writes one upserted row for the open series. */
    fun setSeriesOrder(seasonsDescending: Boolean, episodesDescending: Boolean) {
        val show = _openedSeries.value ?: return
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            seriesSortOrderDao.setOrder(pid, show.id, seasonsDescending, episodesDescending)
        }
    }

    fun selectSeason(season: Int) { _selectedSeason.value = season }

    // --- Episode enrichment (U3): the focused episode's TMDB still/plot/rating for the right detail pane ---
    private val _selectedEpisode = MutableStateFlow<EpisodeEntity?>(null)
    val selectedEpisode: StateFlow<EpisodeEntity?> = _selectedEpisode.asStateFlow()
    fun onEpisodeFocused(ep: EpisodeEntity) { _selectedEpisode.value = ep }

    /**
     * Manual "Refetch TMDB details" (plan §11.2 U5a): clear this episode's cache AND its show's match (so an
     * episode whose show was negative-cached also recovers), then re-trigger [metadata.resolveEpisode] for the
     * focused episode via the episode meta tick.
     */
    fun refetchEpisodeMeta(series: SeriesEntity, episode: EpisodeEntity) {
        viewModelScope.launch {
            runCatching { metadata.clearEpisode(series, episode) }
            _episodeMetaTick.value++
        }
    }

    /** TMDB metadata for the focused episode, tagged with its id to avoid stale meta during the debounce.
     *  Resolved lazily against the currently opened show. */
    /** Bumped by [refetchEpisodeMeta] to force the focused episode's TMDB resolve to re-run after clearing its cache. */
    private val _episodeMetaTick = MutableStateFlow(0L)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val selectedEpisodeMeta: StateFlow<EpisodeMeta?> = combine(_selectedEpisode, _episodeMetaTick) { ep, tick -> ep to tick }
        .distinctUntilChanged { a, b -> a.first?.id == b.first?.id && a.second == b.second }
        // See MetadataRepository.FOCUS_DEBOUNCE_MS — episode lists are the fastest thing to scroll.
        .debounce(tv.own.owntv.core.metadata.MetadataRepository.FOCUS_DEBOUNCE_MS)
        .mapLatest { (ep, _) ->
            val show = _openedSeries.value
            if (ep == null || show == null) null
            else EpisodeMeta(ep.id, runCatching { metadata.resolveEpisode(show, ep) }.getOrNull())
        }
        .stateIn(viewModelScope, whileShown, null)

    data class EpisodeMeta(val episodeId: Long, val cache: tv.own.owntv.core.database.entity.MetadataCacheEntity?)

    /** Whether the episode area draws as text rows or a wall of stills. Global, see SettingsRepository. */
    val episodeViewMode: StateFlow<SettingsRepository.VodViewMode> = settings.episodeViewMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.VodViewMode.LIST)

    fun setEpisodeViewMode(mode: SettingsRepository.VodViewMode) {
        viewModelScope.launch { settings.setEpisodeViewMode(mode) }
    }

    /**
     * TMDB rows for EVERY episode of the active season, keyed by local episode id — the grid needs all
     * of them at once, unlike the list which only ever shows the focused episode's still.
     *
     * Only collected in grid mode, and only after [GRID_DWELL_MS]: opening a show and immediately
     * pressing Back should cost nothing, and leaving cancels the fetch outright because `mapLatest`
     * tears down the previous coroutine. One request covers the whole season (see
     * `MetadataRepository.resolveSeasonEpisodes`).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val seasonEpisodeMeta: StateFlow<Map<Long, tv.own.owntv.core.database.entity.MetadataCacheEntity>> =
        combine(_openedSeries, _selectedSeason, episodes, _episodeMetaTick) { show, season, eps, _ ->
            if (show == null) {
                null
            } else {
                // Mirror the screen's own fallback: a show whose seasons start at 0 or 2 displays its
                // first season, and fetching the requested-but-absent season would leave the grid blank.
                val available = eps.map { it.seasonNumber }.distinct().sorted()
                val active = if (available.contains(season)) season else available.firstOrNull() ?: season
                show to eps.filter { it.seasonNumber == active }
            }
        }
            .distinctUntilChanged { a, b ->
                a?.first?.id == b?.first?.id && a?.second?.map { it.id } == b?.second?.map { it.id }
            }
            .flatMapLatest { pair ->
                kotlinx.coroutines.flow.flow {
                    if (pair == null || pair.second.isEmpty()) {
                        emit(emptyMap())
                        return@flow
                    }
                    // 1. Whatever is already cached, immediately. Coming back to a season you have
                    //    already opened must not blank the tiles while a timer runs — that reads as
                    //    the pictures reloading, which is what the dwell used to cause on EVERY switch.
                    val cached = runCatching { metadata.cachedSeasonEpisodes(pair.first, pair.second) }
                        .getOrDefault(emptyMap())
                    emit(cached)
                    // 2. Nothing more to do when the season is already complete — no timer, no request.
                    if (cached.size >= pair.second.size) return@flow
                    // 3. Only an INCOMPLETE season waits out the dwell before going to the network, so
                    //    a show opened by accident still costs nothing.
                    kotlinx.coroutines.delay(GRID_DWELL_MS)
                    emit(
                        runCatching { metadata.resolveSeasonEpisodes(pair.first, pair.second) }
                            .getOrDefault(cached),
                    )
                }
            }
            .stateIn(viewModelScope, whileShown, emptyMap())

    /**
     * Phase 10N: the profile is changing. What it was watching is saved first (see [saveBeforeProfileChange]); then
     * the queue, the open series page and the focused items go. LiveViewModel stops the player.
     */
    private fun endForProfileChange() {
        seasonRollJob?.cancel()
        seriesVersionsJob?.cancel()
        choosingEpisodeVersion?.cancel()
        playingEpisodeRef = null
        playingQueue = null
        _playingSeries.value = null
        closeSeries()
        foundVersions = emptyList()
        _seriesVersions.value = null
        _versionNotice.value = null
        _openedSeriesMeta.value = null
        openedMetaSeriesId = null
        _episodesLoading.value = false
        _lastPlayedEpisodeId.value = null
        _selectedSeason.value = 1
        _selectedEpisode.value = null
        _selectedSeries.value = null
        _moveState.value = null
        subtitleController.clear()
        // Phase 10O Stage 6A: nothing the previous profile selected stays selected; the next one gets its own.
        if (::selection.isInitialized) selection.onProfileChange() else _selected.value = LiveKey.All
    }

    init {
        transitions.onChange(viewModelScope, save = ::saveBeforeProfileChange, clear = ::endForProfileChange)
    }

    fun openSeries(s: SeriesEntity) {
        switchingVersion?.cancel()
        closeEpisodeVersions()
        loadSeriesVersions(s)
        _openedSeries.value = s
        _selectedSeason.value = 1 // reset season when opening a different show
        _lastPlayedEpisodeId.value = null
        _openedSeriesMeta.value = null
        openedMetaSeriesId = s.id
        SafeLog.d(TAG, "openSeries seriesId=${s.id} profile=${ctx.value.profileId}")
        val epoch = transitions.epoch
        viewModelScope.launch {
            _episodesLoading.value = true
            val info = seriesRepository.loadEpisodesWithInfo(s)
            if (epoch != transitions.epoch) return@launch // opened by the previous profile
            _openedSeriesMeta.value = info
            // Jump to where you left off: seed the last-watched episode (and its season) from saved progress
            // BEFORE clearing loading, so the screen's focus effect lands on it instead of episode 1 (#22).
            val eps = seriesDao.episodesBySeries(s.id).first()
            val lastEp = progressDao.lastWatchedEpisodeId(ctx.value.profileId, s.id)
                ?.let { id -> eps.firstOrNull { it.id == id } }
            if (epoch != transitions.epoch) return@launch
            if (lastEp != null) {
                _selectedSeason.value = lastEp.seasonNumber
                _lastPlayedEpisodeId.value = lastEp.id
            }
            _episodesLoading.value = false
        }
    }

    fun openSeriesById(seriesId: Long) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            val show = seriesDao.getSeriesById(seriesId) ?: return@launch
            if (epoch == transitions.epoch) openSeries(show)
        }
    }

    fun playFromHome(seriesId: Long, episodeId: Long, startPositionMs: Long = 0) {
        viewModelScope.launch {
            playFromHomeAsync(seriesId, episodeId, startPositionMs)
        }
    }

    suspend fun playFromHomeAsync(seriesId: Long, episodeId: Long, startPositionMs: Long = 0): Boolean {
        val epoch = transitions.epoch
        val episode = seriesDao.getEpisodeById(episodeId) ?: return false
        val showId = if (seriesId > 0) seriesId else episode.seriesId
        val show = seriesDao.getSeriesById(showId) ?: return false
        if (episode.seriesId != show.id) return false
        // BUG-047: the same final check as every other episode start (playEpisodeQueue re-checks too).
        playbackAccess.authorizeSeries(show) ?: return false
        // The same call the catalog path makes; its info block (plot, trailer, cast) was dropped here
        // before RC4, so a show opened from Keep Watching had no plot or trailer.
        val info = seriesRepository.loadEpisodesWithInfo(show)
        val queue = seriesDao.episodesBySeries(show.id).first()
        if (queue.isEmpty() || epoch != transitions.epoch) return false
        // A fresh look-up, as opening the show from the catalog does (RC4: Keep Watching never looked).
        loadSeriesVersions(show)
        playQueueAskedAt(epoch, show, queue, episode, startPositionMs, openPage = true) {
            _openedSeriesMeta.value = info
            openedMetaSeriesId = show.id
        }
        return true
    }

    /**
     * Fill in what the series page needs however the show was opened (catalog, Search, Keep Watching,
     * the launcher): its versions and its cached info block. Each is fetched only when nothing has
     * already asked for it for this show, and the info comes from the cache alone, never the provider.
     */
    fun ensureSeriesDetails(show: SeriesEntity) {
        if (_openedSeries.value?.id != show.id) return
        if (_seriesVersions.value?.itemId != show.id) loadSeriesVersions(show)
        if (openedMetaSeriesId == show.id) return
        openedMetaSeriesId = show.id
        viewModelScope.launch {
            val info = runCatching { seriesRepository.cachedInfo(show) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; SafeLog.w(TAG, "cached series info failed seriesId=${show.id}", it) }
                .getOrNull()
            // Only if the show is still open and nothing newer filled it in meanwhile.
            if (info != null && _openedSeries.value?.id == show.id && openedMetaSeriesId == show.id && _openedSeriesMeta.value == null) {
                _openedSeriesMeta.value = info
            }
        }
    }

    fun closeSeries() {
        switchingVersion?.cancel()
        closeEpisodeVersions()
        _openedSeries.value = null
    }

    // ---- Alternate versions (4.6.1 stage 3): the same show as 1080p / 4K / Dolby Vision / another language ----

    private val _seriesVersions = MutableStateFlow<tv.own.owntv.features.versions.VersionsUi?>(null)

    /** The open show's versions: loading, then ready (two or more options, or none for one version). */
    val seriesVersions: StateFlow<tv.own.owntv.features.versions.VersionsUi?> = _seriesVersions.asStateFlow()

    /** The raw lookup behind [seriesVersions], for finding an episode in the other versions. */
    private var foundVersions: List<tv.own.owntv.core.catalog.versions.ContentVersion> = emptyList()
    private var seriesVersionsJob: kotlinx.coroutines.Job? = null
    private var switchingVersion: kotlinx.coroutines.Job? = null

    enum class VersionNotice {
        /** Switched version; the focused episode is not (or not safely) in it. */
        EPISODE_NOT_IN_VERSION,
        /** The chosen version's episodes could not be loaded; the previous version stays open. */
        SWITCH_FAILED,
    }

    private val _versionNotice = MutableStateFlow<VersionNotice?>(null)
    val versionNotice: StateFlow<VersionNotice?> = _versionNotice.asStateFlow()
    fun consumeVersionNotice() { _versionNotice.value = null }

    /**
     * Look up [show]'s versions (one indexed query, profile-scoped — VersionRepository applies the
     * profile's playlists, hidden and Kids rules). A show with one version ends ready with no options:
     * the page looks exactly as before.
     */
    fun loadSeriesVersions(show: SeriesEntity) {
        if (seriesVersionsJob?.isActive == true && _seriesVersions.value?.itemId == show.id) return
        seriesVersionsJob?.cancel()
        foundVersions = emptyList()
        _seriesVersions.value = tv.own.owntv.features.versions.VersionsUi.loading(show.id)
        val epoch = transitions.epoch
        seriesVersionsJob = viewModelScope.launch {
            val ui = kotlinx.coroutines.withTimeoutOrNull(VERSION_LOOKUP_TIMEOUT_MS) {
                runCatching { buildSeriesVersions(show) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; SafeLog.w(TAG, "series version lookup failed seriesId=${show.id}", it) }
                    .getOrNull()
            }
            if (epoch != transitions.epoch) return@launch // asked for by the previous profile
            _seriesVersions.value = ui ?: tv.own.owntv.features.versions.VersionsUi.single(show.id)
        }
    }

    /**
     * Ask AI's Open series: the versions of [seriesId] for the version picker (profile-scoped). Null for one version or
     * a failed or slow lookup. Leaves the open series page's own version state alone, and marks no version "current".
     */
    suspend fun versionsFor(seriesId: Long): tv.own.owntv.features.versions.VersionsUi? {
        val show = seriesDao.getSeriesById(seriesId) ?: return null
        return kotlinx.coroutines.withTimeoutOrNull(VERSION_LOOKUP_TIMEOUT_MS) {
            runCatching { buildSeriesVersions(show, forAskAi = true) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; SafeLog.w(TAG, "ask ai series version lookup failed seriesId=$seriesId", it) }
                .getOrNull()
        }?.takeIf { it.hasChoice }
    }

    private suspend fun buildSeriesVersions(show: SeriesEntity, forAskAi: Boolean = false): tv.own.owntv.features.versions.VersionsUi {
        val found = versionRepository.seriesVersions(show)
        if (found.size < 2) return tv.own.owntv.features.versions.VersionsUi.single(show.id)
        val pid = currentProfileId()
        val caps = deviceVideo.caps
        val onExo = tv.own.owntv.features.versions.VersionOptions.startsOnExo(settings.vodEnginePreference.first())
        val favorites = favoriteIds.value
        val names = playlistNames(found)
        val options = found.map { v ->
            tv.own.owntv.features.versions.VersionOptions.option(
                version = v, playlistName = names[v.row.sourceId], caps = caps, startsOnExo = onExo,
                isFavorite = v.row.id in favorites, isCurrent = !forAskAi && v.row.id == show.id,
            )
        }
        val titleKey = tv.own.owntv.features.versions.VersionOptions.titleKey(found)
        val remembered = pid?.let { settings.versionChoice(it, titleKey, series = true) }
        if (!forAskAi) foundVersions = found
        return tv.own.owntv.features.versions.VersionsUi(
            itemId = show.id, ready = true, titleKey = titleKey, options = options,
            initialIndex = tv.own.owntv.features.versions.VersionChoice.initialIndex(options, remembered),
        )
    }

    private suspend fun playlistNames(found: List<tv.own.owntv.core.catalog.versions.ContentVersion>): Map<Long, String?> =
        found.map { it.row.sourceId }.distinct().associateWith { sourceDao.getById(it)?.name }

    /** A version's episodes and info block: the episode cache when fresh (no provider call), else one fetch. */
    private class VersionEpisodes(
        val show: SeriesEntity,
        val info: tv.own.owntv.core.parser.XtProviderMetadata?,
        val episodes: List<EpisodeEntity>,
        val index: Map<tv.own.owntv.core.catalog.versions.EpisodeMatcher.Key, EpisodeEntity>,
    )

    /** Null when the version has no episodes to offer — the provider was unreachable or the request was cut off. */
    private suspend fun versionEpisodes(show: SeriesEntity): VersionEpisodes? {
        val info = runCatching { seriesRepository.loadEpisodesWithInfo(show) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrNull()
        // The repository swallows a cut-off request; a cancelled caller must still stop here.
        kotlinx.coroutines.yield()
        val episodes = seriesDao.episodesBySeriesOnce(show.id)
        if (episodes.isEmpty()) return null
        val type = sourceDao.getById(show.sourceId)?.type
        return VersionEpisodes(show, info, episodes, tv.own.owntv.core.catalog.versions.EpisodeMatcher.trustedIndex(episodes, type, show.name))
    }

    private suspend fun trustedIndexOf(show: SeriesEntity, episodes: List<EpisodeEntity>) =
        tv.own.owntv.core.catalog.versions.EpisodeMatcher.trustedIndex(episodes, sourceDao.getById(show.sourceId)?.type, show.name)

    /**
     * Open [option]'s version of the show in place of the current one, keeping the customer's place
     * ([EpisodeMatcher.carry]): the same episode when it is certainly in the other version, else the
     * same season. Remembered per profile and title. If the other version's episodes cannot be loaded
     * the current version stays open ([VersionNotice.SWITCH_FAILED]). A second press while switching is
     * ignored; opening another show cancels it.
     */
    fun switchSeriesVersion(ui: tv.own.owntv.features.versions.VersionsUi, option: tv.own.owntv.features.versions.VersionOption, focused: EpisodeEntity?) {
        if (option.isCurrent || switchingVersion?.isActive == true) return
        val from = _openedSeries.value ?: return
        val fromSeason = _selectedSeason.value
        val epoch = transitions.epoch
        switchingVersion = viewModelScope.launch {
            val target = seriesDao.getSeriesById(option.itemId) ?: return@launch
            val pid = currentProfileId() ?: return@launch
            if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, target.categoryId, profileDao, categoryDao)) return@launch
            _episodesLoading.value = true
            try {
                val loaded = versionEpisodes(target)
                if (_openedSeries.value?.id != from.id) return@launch // the customer moved on meanwhile
                if (loaded == null) {
                    _versionNotice.value = VersionNotice.SWITCH_FAILED
                    return@launch
                }
                runCatching { settings.setVersionChoice(pid, ui.titleKey, option.key, series = true) }
                val fromEpisodes = seriesDao.episodesBySeriesOnce(from.id)
                val carry = tv.own.owntv.core.catalog.versions.EpisodeMatcher.carry(
                    focused?.takeIf { it.seriesId == from.id }, fromSeason, trustedIndexOf(from, fromEpisodes), loaded.episodes, loaded.index,
                )
                val focusId = carry.episodeId
                    ?: progressDao.lastWatchedEpisodeId(pid, target.id)?.takeIf { id -> carry.episodeLost.not() && loaded.episodes.any { it.id == id } }
                if (epoch != transitions.epoch) return@launch // chosen by the previous profile
                adoptVersion(target, loaded.info, carry.season, focusId)
                if (carry.episodeLost) _versionNotice.value = VersionNotice.EPISODE_NOT_IN_VERSION
            } finally {
                // Cancelled because another show opened: that show's own load owns the spinner now.
                if (isActive) _episodesLoading.value = false
            }
        }
    }

    /** Show [target] as the open series, on [season] with [focusEpisodeId] as the place to land. */
    private fun adoptVersion(target: SeriesEntity, info: tv.own.owntv.core.parser.XtProviderMetadata?, season: Int, focusEpisodeId: Long?) {
        closeEpisodeVersions()
        _openedSeries.value = target
        _openedSeriesMeta.value = info
        openedMetaSeriesId = target.id
        _selectedSeason.value = season
        _lastPlayedEpisodeId.value = focusEpisodeId
        _selectedEpisode.value = null
        loadSeriesVersions(target)
    }

    // ---- One episode in the other versions ("Other versions" on an episode) ----

    private val _episodeVersions = MutableStateFlow<tv.own.owntv.features.versions.VersionsUi?>(null)

    /** [episode]'s counterpart in each version of the open show: loading, then ready. itemId = the episode. */
    val episodeVersions: StateFlow<tv.own.owntv.features.versions.VersionsUi?> = _episodeVersions.asStateFlow()
    private var episodeVersionsJob: kotlinx.coroutines.Job? = null
    private var choosingEpisodeVersion: kotlinx.coroutines.Job? = null

    /**
     * Find [episode] in every version of the open show, by season and episode number only (provider ids
     * are never assumed to match). Each version's episodes come from the cache when fresh. A version
     * without the episode, with numbering that cannot be trusted, or whose episodes did not load is
     * listed with the reason, never hidden.
     */
    fun loadEpisodeVersions(episode: EpisodeEntity) {
        val show = _openedSeries.value ?: return
        val found = foundVersions
        if (episode.seriesId != show.id || _seriesVersions.value?.itemId != show.id || found.size < 2) return
        if (episodeVersionsJob?.isActive == true && _episodeVersions.value?.itemId == episode.id) return
        episodeVersionsJob?.cancel()
        _episodeVersions.value = tv.own.owntv.features.versions.VersionsUi.loading(episode.id)
        val epoch = transitions.epoch
        episodeVersionsJob = viewModelScope.launch {
            val ui = runCatching { buildEpisodeVersions(show, episode, found) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; SafeLog.w(TAG, "episode version lookup failed episodeId=${episode.id}", it) }
                .getOrNull()
            if (epoch != transitions.epoch) return@launch // asked for by the previous profile
            _episodeVersions.value = ui ?: tv.own.owntv.features.versions.VersionsUi.single(episode.id)
        }
    }

    /** Close the episode's version list; a lookup still running is cancelled. */
    fun closeEpisodeVersions() {
        episodeVersionsJob?.cancel()
        _episodeVersions.value = null
    }

    private suspend fun buildEpisodeVersions(
        show: SeriesEntity,
        episode: EpisodeEntity,
        found: List<tv.own.owntv.core.catalog.versions.ContentVersion>,
    ): tv.own.owntv.features.versions.VersionsUi {
        val pid = currentProfileId()
        val caps = deviceVideo.caps
        val onExo = tv.own.owntv.features.versions.VersionOptions.startsOnExo(settings.vodEnginePreference.first())
        val names = playlistNames(found)
        val fromEpisodes = seriesDao.episodesBySeriesOnce(show.id)
        val fromIndex = trustedIndexOf(show, fromEpisodes)
        val options = found.map { v ->
            fun row(itemId: Long, progress: PlaybackProgressEntity?, durationSecs: Int?, unavailable: tv.own.owntv.features.versions.VersionOption.Unavailable?, current: Boolean) =
                tv.own.owntv.features.versions.VersionOptions.option(
                    version = v, playlistName = names[v.row.sourceId], caps = caps, startsOnExo = onExo, itemId = itemId,
                    positionMs = progress?.positionMs ?: 0,
                    durationMs = progress?.durationMs?.takeIf { it > 0 } ?: durationSecs?.takeIf { it > 0 }?.let { it * 1000L } ?: 0,
                    completed = progress?.let { isEpisodeCompleted(it) } == true,
                    progressUpdatedAt = progress?.updatedAt ?: 0,
                    unavailable = unavailable, isCurrent = current,
                )
            if (v.row.id == show.id) {
                return@map row(episode.id, pid?.let { progressDao.get(it, MediaType.EPISODE, episode.id) }, episode.durationSecs, null, current = true)
            }
            val other = seriesDao.getSeriesById(v.row.id)?.let { versionEpisodes(it) }
                ?: return@map row(v.row.id, null, null, tv.own.owntv.features.versions.VersionOption.Unavailable.NOT_LOADED, current = false)
            when (val m = tv.own.owntv.core.catalog.versions.EpisodeMatcher.match(episode, fromIndex, other.episodes, other.index)) {
                is tv.own.owntv.core.catalog.versions.EpisodeMatcher.Match.Found ->
                    row(m.episode.id, pid?.let { progressDao.get(it, MediaType.EPISODE, m.episode.id) }, m.episode.durationSecs, null, current = false)
                tv.own.owntv.core.catalog.versions.EpisodeMatcher.Match.Missing ->
                    row(v.row.id, null, null, tv.own.owntv.features.versions.VersionOption.Unavailable.MISSING, current = false)
                tv.own.owntv.core.catalog.versions.EpisodeMatcher.Match.Unmatched ->
                    row(v.row.id, null, null, tv.own.owntv.features.versions.VersionOption.Unavailable.UNMATCHED, current = false)
            }
        }
        val titleKey = tv.own.owntv.features.versions.VersionOptions.titleKey(found)
        val remembered = pid?.let { settings.versionChoice(it, titleKey, series = true) }
        return tv.own.owntv.features.versions.VersionsUi(
            itemId = episode.id, ready = true, titleKey = titleKey, options = options,
            initialIndex = tv.own.owntv.features.versions.VersionChoice.initialIndex(options, remembered),
        )
    }

    /**
     * The customer picked [option] for an episode. Its version becomes the open one (so Next and the
     * next season continue there), the choice is remembered, and [onPlan] gets the episode and where it
     * starts ([VersionChoice.startPlan]: its own unfinished progress, or an offer to resume at the other
     * version's point when both durations are known and match). Progress then saves to the chosen
     * episode only; the original keeps its own. A second OK while preparing is ignored.
     */
    fun chooseEpisodeVersion(
        ui: tv.own.owntv.features.versions.VersionsUi,
        option: tv.own.owntv.features.versions.VersionOption,
        onPlan: (SeriesEntity, EpisodeEntity, tv.own.owntv.features.versions.VersionChoice.StartPlan) -> Unit,
    ) {
        if (option.unavailable != null || choosingEpisodeVersion?.isActive == true) return
        val epoch = transitions.epoch
        choosingEpisodeVersion = viewModelScope.launch {
            val episode = seriesDao.getEpisodeById(option.itemId) ?: return@launch
            val show = seriesDao.getSeriesById(episode.seriesId) ?: return@launch
            val pid = currentProfileId() ?: return@launch
            if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, show.categoryId, profileDao, categoryDao)) return@launch
            val durationMs = option.durationMs.takeIf { it > 0 } ?: episode.durationSecs?.takeIf { it > 0 }?.let { it * 1000L }
            val plan = tv.own.owntv.features.versions.VersionChoice.startPlan(option, durationMs, ui.options)
            if (!option.isCurrent) {
                runCatching { settings.setVersionChoice(pid, ui.titleKey, option.key, series = true) }
                val info = runCatching { seriesRepository.loadEpisodesWithInfo(show) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrNull()
                if (epoch != transitions.epoch) return@launch // chosen by the previous profile
                adoptVersion(show, info, episode.seasonNumber, episode.id)
            } else {
                if (epoch != transitions.epoch) return@launch
                closeEpisodeVersions()
            }
            onPlan(show, episode, plan)
        }
    }

    /** Play [episode] of [show] with its season from the database — not from the open list, which may still be another version's. */
    fun playEpisodeOf(show: SeriesEntity, episode: EpisodeEntity, startPositionMs: Long) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            val queue = EpisodeQueues.seasonQueue(seriesDao.episodesBySeriesOnce(show.id), episode).ifEmpty { listOf(episode) }
            playQueueAskedAt(epoch, show, queue, episode, startPositionMs, openPage = true)
        }
    }

    /** The user's resume preference (Always / Ask / Never) — the screen drives the prompt. */
    val resumeMode: StateFlow<SettingsRepository.ResumeMode> = settings.resumeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.ResumeMode.ASK)

    /**
     * BUG-012: where Play starts [episode] — Settings → Resume (Always / Ask / Never), a watched episode (including Mark
     * watched) from the start, and only this episode's own progress. Before, "Always" started at 0:00 and a watched
     * episode asked "Resume at 0:00".
     */
    suspend fun startPlan(episode: EpisodeEntity): tv.own.owntv.core.player.ResumeStart.Plan {
        val progress = currentProfileId()?.let { progressDao.get(it, MediaType.EPISODE, episode.id) }
        return tv.own.owntv.core.player.ResumeStart.plan(settings.resumeMode.first(), episode.id, progress)
    }

    /** The context menu's "Play" (resume intent): the saved place unless the episode is finished. */
    suspend fun resumePositionMs(episode: EpisodeEntity): Long {
        val progress = currentProfileId()?.let { progressDao.get(it, MediaType.EPISODE, episode.id) }
        return when (val plan = tv.own.owntv.core.player.ResumeStart.plan(SettingsRepository.ResumeMode.AUTO, episode.id, progress)) {
            is tv.own.owntv.core.player.ResumeStart.Plan.Play -> plan.startMs
            is tv.own.owntv.core.player.ResumeStart.Plan.Ask -> plan.positionMs
        }
    }

    /** BUG-012: the Resume setting applied to a version picker's own start point. */
    suspend fun startPlanAt(positionMs: Long): tv.own.owntv.core.player.ResumeStart.Plan =
        tv.own.owntv.core.player.ResumeStart.forPosition(settings.resumeMode.first(), positionMs)

    /**
     * BUG-014: whether starting [episode] plays in the app (so the screen opens the full-screen player) or goes to the
     * external player. A protected (DRM) episode always plays here. Before, Series always opened the in-app player,
     * which sat idle (with an extra mpv instance) behind the external app.
     */
    fun opensInApp(episode: EpisodeEntity): Boolean = !externalPlayerOn.value || episode.drmConfig != null

    /** [opensInApp] for a start by id (Home rails, Continue Watching). */
    suspend fun opensInAppByEpisodeId(episodeId: Long): Boolean =
        !externalPlayerOn.value || seriesDao.getEpisodeById(episodeId)?.drmConfig != null

    /** Saved resume position for [episode] (0 when none) — used by the screen to decide the prompt. */
    suspend fun savedPositionMs(episode: EpisodeEntity): Long =
        currentProfileId()?.let { progressDao.get(it, MediaType.EPISODE, episode.id)?.positionMs ?: 0 } ?: 0

    /** Global "External player" toggle — screens must NOT open the fullscreen in-app player when on
     *  (mounting it spins up an mpv instance even though playback branched to the external app). */
    val externalPlayerOn: StateFlow<Boolean> = settings.externalPlayerSeries
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Phase B: long-press "Play with external player" — always external, regardless of the global toggle. */
    /** Stalker episodes resolve to a real URL at play time (create_link, series=<ep>); anything else
     *  returns streamUrl as-is. Null = resolve failed — the caller should not start playback. */
    private suspend fun resolvedEpisodeUrlOrNull(episode: EpisodeEntity): String? {
        val show = seriesDao.getSeriesById(episode.seriesId)
        val source = show?.let { sourceDao.getById(it.sourceId) }
        if (!streamUrlResolver.needsResolve(source)) return episode.streamUrl
        return try {
            streamUrlResolver.resolve(source!!, episode.streamUrl, vod = true, episode = episode.episodeNumber)
        } catch (e: Exception) {
            tv.own.owntv.core.diagnostics.SafeLog.w(TAG, "stalker resolve failed episodeId=${episode.id}", e)
            null
        }
    }

    /** The source User-Agent behind an episode — the external player needs it as an intent extra. */
    private suspend fun episodeSourceUa(episode: EpisodeEntity): String? =
        seriesDao.getSeriesById(episode.seriesId)?.let { sourceDao.getById(it.sourceId) }?.userAgent

    fun playEpisodeExternal(episode: EpisodeEntity) {
        val epoch = transitions.epoch
        _lastPlayedEpisodeId.value = episode.id
        viewModelScope.launch {
            val show = seriesDao.getSeriesById(episode.seriesId) ?: return@launch
            // BUG-047: the active profile, its hidden/Kids rules and its playlists, read now; fails closed.
            val pid = playbackAccess.authorizeSeries(show) ?: return@launch
            SafeLog.d(TAG, "playEpisodeExternal episodeId=${episode.id}")
            val url = resolvedEpisodeUrlOrNull(episode) ?: return@launch
            val userAgent = episodeSourceUa(episode)
            if (!playbackAccess.stillActive(pid)) return@launch // profile switched during the lookup
            if (epoch != transitions.epoch) return@launch // also when it switched back; last, with nothing to wait for after it
            val handedOff = externalPlayerLauncher.launch(
                url = url,
                title = episode.name.takeIf { it.isNotBlank() },
                subtitle = show.name,
                userAgent = userAgent,
                httpHeaders = episode.httpHeaders,
            )
            if (handedOff) restoreWatchNextOnPlay(pid, show.id) // BUG-036: the furthest the app can see playback go
            runCatching {
                historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.EPISODE, itemId = episode.id))
            }.onFailure { t -> SafeLog.w(TAG, "external play episode history record failed episodeId=${episode.id} profile=$pid", t) }
            runCatching {
                historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.SERIES, itemId = episode.seriesId))
            }.onFailure { t -> SafeLog.w(TAG, "external play series history record failed seriesId=${episode.seriesId} profile=$pid", t) }
        }
    }

    fun playEpisode(episode: EpisodeEntity, startPositionMs: Long = 0) {
        val show = _openedSeries.value ?: return
        val seasonEpisodes = EpisodeQueues.seasonQueue(episodes.value, episode)
        // The open show just changed (another version) and its episode list has not caught up yet:
        // build the queue from the database instead of from the previous version's list.
        if (show.id != episode.seriesId || seasonEpisodes.none { it.id == episode.id }) {
            val epoch = transitions.epoch
            viewModelScope.launch {
                val owner = if (show.id == episode.seriesId) show else seriesDao.getSeriesById(episode.seriesId) ?: return@launch
                val queue = EpisodeQueues.seasonQueue(seriesDao.episodesBySeriesOnce(owner.id), episode).ifEmpty { listOf(episode) }
                playQueueAskedAt(epoch, owner, queue, episode, startPositionMs, openPage = true)
            }
            return
        }
        playEpisodeQueue(show, seasonEpisodes, episode, startPositionMs)
    }

    fun playEpisodeQueue(
        show: SeriesEntity,
        queue: List<EpisodeEntity>,
        episode: EpisodeEntity,
        startPositionMs: Long = 0,
        /** False for the automatic next-season start: the details page the customer is browsing stays as it is. */
        openPage: Boolean = true,
    ) = playQueueAskedAt(transitions.epoch, show, queue, episode, startPositionMs, openPage)

    /** The show being played, and its details page (with [onPageOpened] for its info) when [openPage]. */
    private fun showPlaying(show: SeriesEntity, episode: EpisodeEntity, openPage: Boolean, onPageOpened: () -> Unit) {
        _playingSeries.value = show
        if (!openPage) {
            if (_openedSeries.value?.id == show.id) _lastPlayedEpisodeId.value = episode.id
            return
        }
        if (_openedSeries.value?.id != show.id) {
            // Another show: drop the previous one's info and pickers so its plot never shows here.
            switchingVersion?.cancel()
            closeEpisodeVersions()
            _openedSeriesMeta.value = null
            openedMetaSeriesId = null
        }
        _openedSeries.value = show
        _lastPlayedEpisodeId.value = episode.id
        onPageOpened()
    }

    /**
     * [playEpisodeQueue], asked for while [epoch] was current: nothing starts if the profile changed since, away and
     * back included. Phase 10N: the details page opens only once the show is allowed; a refused episode left it open.
     */
    private fun playQueueAskedAt(
        epoch: Int,
        show: SeriesEntity,
        queue: List<EpisodeEntity>,
        episode: EpisodeEntity,
        startPositionMs: Long,
        openPage: Boolean,
        onPageOpened: () -> Unit = {},
    ) {
        viewModelScope.launch {
            // BUG-047: the active profile, its hidden/Kids rules and its playlists, read now from the stored show;
            // the episode must belong to it. Fails closed (no resolvable profile, no rules, another playlist).
            if (episode.seriesId != show.id) return@launch
            val pid = playbackAccess.authorizeSeries(seriesDao.getSeriesById(show.id)) ?: return@launch
            if (epoch != transitions.epoch) return@launch // asked for by the previous profile
            showPlaying(show, episode, openPage, onPageOpened)
            // External player (global toggle): launch only the selected episode (external players are
            // single-item — no prev/next queue). History is still recorded; resume position and the
            // in-app HUD/progress tick are not, since OwnTV can't observe the external app.
            // #115 — a protected item cannot go to an external player: no standard intent extra
            // carries a licence URL, so the other app would open it and fail on the first segment.
            // Play it here instead, where the licence request can actually be made.
            if (settings.externalPlayerSeries.first() && episode.drmConfig == null) {
                SafeLog.d(TAG, "playEpisodeQueue seriesId=${show.id} episodeId=${episode.id} -> external player")
                val url = resolvedEpisodeUrlOrNull(episode) ?: return@launch
                val userAgent = sourceDao.getById(show.sourceId)?.userAgent
                if (!playbackAccess.stillActive(pid)) return@launch // profile switched during the lookup
                if (epoch != transitions.epoch) return@launch // also when it switched back
                val handedOff = externalPlayerLauncher.launch(
                    url = url,
                    title = episode.name.takeIf { it.isNotBlank() },
                    subtitle = show.name,
                    userAgent = userAgent,
                    httpHeaders = episode.httpHeaders,
                )
                if (handedOff) restoreWatchNextOnPlay(pid, show.id) // BUG-036: the furthest the app can see playback go
                runCatching {
                    historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.EPISODE, itemId = episode.id))
                }.onFailure { t -> SafeLog.w(TAG, "external play episode history record failed episodeId=${episode.id} profile=$pid", t) }
                runCatching {
                    historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.SERIES, itemId = episode.seriesId))
                }.onFailure { t -> SafeLog.w(TAG, "external play series history record failed seriesId=${episode.seriesId} profile=$pid", t) }
                return@launch
            }
            val startIndex = queue.indexOfFirst { it.id == episode.id }.coerceAtLeast(0)
            SafeLog.d(TAG, "playEpisodeQueue seriesId=${show.id} episodeId=${episode.id} profile=$pid queue=${queue.size} startIndex=$startIndex startPositionMs=$startPositionMs")
            val source = sourceDao.getById(show.sourceId)
            val sourceUa = source?.userAgent
            // Stalker (D-2): every queue item resolves its playable URL right before IT loads — the
            // stored streamUrl is the season cmd (shared by the whole season), and the per-episode
            // create_link URL is short-lived, so next/prev/autoplay must each mint a fresh one.
            val needsResolve = streamUrlResolver.needsResolve(source)
            if (epoch != transitions.epoch) return@launch // the profile changed during the reads above
            playingEpisodeRef = PlayingEpisodeRef(
                episode, pid, tv.own.owntv.core.player.enginePinKey(show.sourceId, "EPISODE", episode.remoteId),
            )
            player.playEpisodes(
                items = queue.map { ep ->
                    PlaylistItem(
                        url = ep.streamUrl,
                        meta = MediaMeta(
                            title = ep.name.takeIf { it.isNotBlank() },
                            subtitle = show.name,
                            seasonNumber = ep.seasonNumber,
                            episodeNumber = ep.episodeNumber,
                            // P6 — engine pins key on this, not on the URL: for Stalker the queue's
                            // stored URL is the shared season cmd and the played URL is minted per item.
                            contentKey = tv.own.owntv.core.player.enginePinKey(show.sourceId, "EPISODE", ep.remoteId),
                            // Series audio memory: every episode of this series (any season) shares the profile's
                            // remembered audio language for it, on this playlist.
                            audioScope = tv.own.owntv.core.player.SeriesAudioScope.of(pid, show.sourceId, show.remoteId),
                        ),
                        resolveUrl = if (needsResolve && source != null) {
                            { streamUrlResolver.resolve(source, ep.streamUrl, vod = true, episode = ep.episodeNumber) }
                        } else null,
                        httpHeaders = ep.httpHeaders,
                        drmConfig = ep.drmConfig,
                    )
                },
                startIndex = startIndex,
                startPositionMs = startPositionMs,
                userAgent = sourceUa,
            )
            // Enable the player's OpenSubtitles search for this episode (subtitle plan §4). The parent
            // series' TMDB id gives the strongest episode match (review R7) when metadata is available.
            val parentTmdbId = runCatching { metadata.resolveSeries(show)?.tmdbId?.toLong() }.getOrNull()
            if (epoch == transitions.epoch) {
                subtitleController.setEpisode(pid, show, episode, parentTmdbId)
                // Remember the queue so player-driven advances re-point the context (Phase 5, init).
                playingQueue = PlayingQueue(show, queue, pid, parentTmdbId)
            }
            runCatching {
                historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.EPISODE, itemId = episode.id))
            }.onFailure { t ->
                SafeLog.w(TAG, "playEpisodeQueue episode history record failed episodeId=${episode.id} profile=$pid", t)
            }
            runCatching {
                historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.SERIES, itemId = episode.seriesId))
            }.onFailure { t ->
                SafeLog.w(TAG, "playEpisodeQueue series history record failed seriesId=${episode.seriesId} profile=$pid", t)
            }
        }
    }

    /** Downloaded OpenSubtitles subtitles for an episode (long-press "Delete subtitles" popup, §11).
     *  Uses the currently open series as the parent show for the content key. */
    suspend fun downloadedSubtitles(episode: EpisodeEntity): List<tv.own.owntv.core.database.dao.LinkedSubtitle> {
        val show = _openedSeries.value ?: return emptyList()
        return subtitleController.downloadsForEpisode(show, episode)
    }

    fun deleteSubtitle(cacheId: Long) {
        viewModelScope.launch { subtitleController.deleteCached(cacheId) }
    }

    private suspend fun currentProfileId(): Long? {
        return profileDao.existingProfileIdOrNull(settings.activeProfileId.first())
    }

    /** Download states for the open show's episodes, keyed by episode id. */
    val episodeDownloads: StateFlow<Map<Long, DownloadEntity>> = ctx
        .flatMapLatest { c -> if (c.profileId < 0) flowOf(emptyList()) else downloadManager.observe(c.profileId) }
        .map { list -> list.filter { it.mediaType == MediaType.EPISODE }.associateBy { it.itemId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    fun downloadEpisode(episode: EpisodeEntity) {
        val show = _openedSeries.value
        val showDir = StorageAccess.sanitize(show?.name ?: "Series")
        val ext = episode.containerExt ?: StorageAccess.extOf(episode.streamUrl)
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            val actualShow = show ?: seriesDao.getSeriesById(episode.seriesId)
            if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, actualShow?.categoryId, profileDao, categoryDao)) return@launch
            downloadManager.enqueue(
                profileId = pid,
                mediaType = MediaType.EPISODE,
                itemId = episode.id,
                title = episode.name.takeIf { it.isNotBlank() } ?: show?.name.orEmpty(),
                posterUrl = show?.posterUrl,
                streamUrl = episode.streamUrl,
                relativeDir = "Series/$showDir/Season ${episode.seasonNumber}",
                fileName = "${StorageAccess.sanitize(episode.name.ifBlank { "episode-${episode.episodeNumber}" })}.$ext",
            )
        }
    }

    fun downloadSeries(series: SeriesEntity) {
        val showDir = StorageAccess.sanitize(series.name)
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, series.categoryId, profileDao, categoryDao)) return@launch
            seriesDao.episodesBySeries(series.id).first().forEach { ep ->
                val ext = ep.containerExt ?: StorageAccess.extOf(ep.streamUrl)
                downloadManager.enqueue(
                    profileId = pid,
                    mediaType = MediaType.EPISODE,
                    itemId = ep.id,
                    title = ep.name.takeIf { it.isNotBlank() } ?: series.name,
                    posterUrl = series.posterUrl,
                    streamUrl = ep.streamUrl,
                    relativeDir = "Series/$showDir/Season ${ep.seasonNumber}",
                    fileName = "${StorageAccess.sanitize(ep.name.ifBlank { "episode-${ep.episodeNumber}" })}.$ext",
                )
            }
        }
    }

    fun toggleFavorite(s: SeriesEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            if (favoriteIds.value.contains(s.id)) favoriteDao.remove(pid, MediaType.SERIES, s.id)
            else favoriteDao.add(FavoriteEntity(profileId = pid, mediaType = MediaType.SERIES, itemId = s.id))
            refreshList() // the Favorites category uses a manual PagingSource — force a rebuild
        }
    }

    fun enterMoveMode(series: SeriesEntity, key: LiveKey) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            val contextKey = when (key) {
                is LiveKey.Folder -> folderContextKeys.value[key.id] ?: return@launch
                is LiveKey.Custom -> key.id
                LiveKey.Favorites -> ContentOrderEntity.FAV_CONTEXT
                else -> return@launch
            }
            val items = when (key) {
                is LiveKey.Folder -> seriesDao.snapshotByCategoryManual(key.id, pid, contextKey, 5000)
                is LiveKey.Custom -> customCategoryDao.snapshotSeries(pid, key.id, ctx.value.sourceIds.ifEmpty { listOf(-1L) }, 5000)
                LiveKey.Favorites -> seriesDao.snapshotFavoritesManual(pid, contextKey, ctx.value.sourceIds.ifEmpty { listOf(-1L) }, 5000)
                LiveKey.History, LiveKey.All -> return@launch
            }
            val idx = items.indexOfFirst { it.id == series.id }
            if (idx < 0) return@launch
            _moveState.value = SeriesMoveState(items, idx, contextKey)
            // Manual order is only visible in playlist order, so Move switches the list to it — but that
            // is a means, not a choice the user made. Remember what they had so Cancel can put it back.
            // Default sort: whether that order was the customer's choice or the automatic default matters to Cancel.
            sortBeforeMove = VodSortBeforeMove(sortMode.value, saved = settings.savedSortSeries.first() != null)
            settings.setSortSeries(SettingsRepository.SortMode.PLAYLIST)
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
                type = MediaType.SERIES,
                contextKey = s.contextKey,
                rows = s.items.mapIndexed { i, ser ->
                    ContentOrderEntity(profileId = pid, mediaType = MediaType.SERIES, contextKey = s.contextKey, itemId = ser.id, position = i)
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
            VodSortBeforeMove.Restore.CHOICE -> viewModelScope.launch { settings.setSortSeries(previous.mode) }
            VodSortBeforeMove.Restore.AUTOMATIC -> viewModelScope.launch { settings.clearSortSeries() }
            VodSortBeforeMove.Restore.NOTHING -> Unit
        }
    }

    /** Hide the series from all lists (undo via Settings → Customize Category → Hidden items). */
    fun hideSeries(series: SeriesEntity) {
        if (_selectedSeries.value?.id == series.id) _selectedSeries.value = null
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.setItemHidden(pid, MediaType.SERIES, CustomizeKeys.series(series), series.name, true)
            refreshWatchNext(pid) // BUG-036
        }
    }

    fun removeFromHistory(seriesId: Long) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            val removed = try {
                historyDao.remove(pid, MediaType.SERIES, seriesId)
                true
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                SafeLog.w(TAG, "remove from history failed seriesId=$seriesId profile=$pid", e)
                false
            }
            if (!removed) return@launch // nothing changed: the series does not leave Watch Next either
            // BUG-036 (approved): the series also leaves Android TV's Watch Next for this profile. Every episode
            // position, resume point and watched state is kept (nothing in progress is touched); watching the series
            // again brings it back ([restoreWatchNextOnPlay]).
            seriesDao.getSeriesById(seriesId)?.let { show ->
                try {
                    val profiles = profileDao.getAllOnce().map { it.id }.toSet()
                    val sources = sourceDao.getAllOnce().map { it.id }.toSet()
                    settings.removeSeriesFromWatchNext(pid, show, profiles, sources)
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (e: Exception) {
                    SafeLog.w(TAG, "watch next removal not saved seriesId=$seriesId", e)
                }
            }
            refreshWatchNext(pid)
            refreshList() // the History category uses a manual PagingSource — force a rebuild
        }
    }

    /** BUG-036: the start whose first genuine save already checked for a removed series. */
    private var watchNextRestoreCheckedFor: PlayingEpisodeRef? = null

    /**
     * BUG-036: the customer watches a series again: an authorised start ([playEpisodeQueue] checks the profile's
     * rules first) that genuinely played (in-app: the first progress save, which exists only once the player has
     * picture, sound or an opened paused start; external app: a player took the hand-off). The series comes back to
     * Watch Next under its usual rules. Opening details, a trailer, a failed or refused start, a catalog refresh or a
     * restart never get here.
     */
    private suspend fun restoreWatchNextOnPlay(profileId: Long, seriesId: Long) {
        val show = seriesDao.getSeriesById(seriesId) ?: return
        val restored = try {
            settings.restoreSeriesToWatchNext(profileId, show)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            SafeLog.w(TAG, "watch next restore failed seriesId=$seriesId", e)
            false
        }
        if (restored) refreshWatchNext(profileId)
    }

    /** BUG-036: rebuild Android TV's Continue (Watch Next) row from the same rules after a library action. */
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
    ): PagingSource<Int, SeriesEntity> {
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
            // Catch-up is a Live TV-only rail (channels have archives, series don't), but the rail model
            // is shared across all three sections — so it degrades to All here rather than existing.
            LiveKey.All, LiveKey.Catchup -> when {
                rating -> catalogOnly(seriesDao.pagingAllRating(ids))
                playlist -> catalogOnly(seriesDao.pagingAllOriginal(ids))
                dateAdded -> catalogOnly(seriesDao.pagingAllDateAdded(ids))
                else -> catalogOnly(seriesDao.pagingAll(ids))
            }
            LiveKey.Favorites -> seriesDao.pagingFavoritesManual(c.profileId, ContentOrderEntity.FAV_CONTEXT, ids)
            LiveKey.History -> seriesDao.pagingHistory(c.profileId, ids)
            is LiveKey.Custom -> customCategoryDao.pagingSeries(c.profileId, key.id, ids)
            is LiveKey.Folder -> {
                val ctxKey = folderContextKeys.value[key.id] ?: ""
                when {
                    rating -> catalogOnly(seriesDao.pagingByCategoryRating(key.id))
                    dateAdded -> catalogOnly(seriesDao.pagingByCategoryDateAdded(key.id))
                    // Phase 10O (SERIES-AZ-ORDER-001): A–Z inside a folder is A–Z (it fell through to provider order
                    // since eb31a793). A manual order is shown in Playlist sort only, as in every other section.
                    sort == SettingsRepository.SortMode.ALPHA -> catalogOnly(seriesDao.pagingByCategoryAlpha(key.id))
                    // C3 fast path: no manual order in this folder → the plain indexed query has
                    // the identical (sortOrder, name) order without the join-sort.
                    ctxKey !in orderedContexts.value -> catalogOnly(seriesDao.pagingByCategory(key.id))
                    else -> seriesDao.pagingByCategoryManual(key.id, c.profileId, ctxKey)
                }
            }
        } else when (key) {
            // PERF-012: same rows, order and paging as Room's source, counted without the sort.
            LiveKey.All, LiveKey.Catchup -> catalogOnly(
                searchPaging?.series(query, ids, dateAdded)
                    ?: if (dateAdded) seriesDao.searchAllDateAdded(query, ids) else seriesDao.searchAll(query, ids),
            )
            LiveKey.Favorites -> seriesDao.searchFavorites(query, c.profileId, ids)
            LiveKey.History -> seriesDao.searchHistory(query, c.profileId, ids)
            is LiveKey.Custom -> customCategoryDao.searchSeries(query, c.profileId, key.id, ids)
            is LiveKey.Folder ->
                if (dateAdded) catalogOnly(seriesDao.searchInCategoryDateAdded(query, key.id))
                else catalogOnly(seriesDao.searchInCategory(query, key.id))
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
        val byKey: suspend (List<String>) -> List<tv.own.owntv.core.database.dao.HiddenKeyRow> = { keys -> seriesDao.rowsByCustomizeKey(ids, keys) }
        return when (key) {
            LiveKey.All, LiveKey.Catchup -> visibleCount(
                if (hiddenCats.isEmpty()) seriesDao.countAll(ids) else seriesDao.countAllExcluding(ids, hiddenCats),
            ) { hiddenRowsInScope(rules, emptyList(), byKey) { { true } } }
            LiveKey.Favorites -> visibleCount(seriesDao.countFavoritesExcluding(c.profileId, ids, hiddenCats)) {
                hiddenRowsInScope(rules, emptyList(), byKey) {
                    val favs = favoriteDao.observeFavoriteIds(c.profileId, MediaType.SERIES).first().toSet()
                    return@hiddenRowsInScope { row -> row.id in favs }
                }
            }
            LiveKey.History -> visibleCount(seriesDao.countHistoryExcluding(c.profileId, ids, hiddenCats)) {
                hiddenRowsInScope(rules, emptyList(), byKey) {
                    val watched = historyDao.itemIdsOnce(c.profileId, MediaType.SERIES).toSet()
                    return@hiddenRowsInScope { row -> row.id in watched }
                }
            }
            is LiveKey.Custom -> visibleCount(customCategoryDao.countMembersExcluding(c.profileId, MediaType.SERIES, key.id, ids, hiddenCats)) {
                hiddenRowsInScope(rules, emptyList(), byKey) {
                    val members = customCategoryDao.itemIds(c.profileId, MediaType.SERIES, key.id).toSet()
                    return@hiddenRowsInScope { row -> row.id in members }
                }
            }
            is LiveKey.Folder -> {
                val folderContext = folderContextKeys.value[key.id]
                val movedOut = folderContext?.let { ctxKey -> rules.customizations.movedFromOrigin.filterValues { it == ctxKey }.keys }.orEmpty()
                visibleCount(seriesDao.countByCategory(key.id)) {
                    hiddenRowsInScope(rules, movedOut, byKey) { { row -> row.categoryId == key.id } }
                }
            }
        }
    }

    // Remember the last selected category (Settings → Browsing & lists → "Remember last category —
    // Series", on by default), per profile (Phase 10O Stage 6A, see SectionSelection). Declared LAST in the class so
    // railItems is already assigned when this init runs. Mirrors LiveViewModel and MovieViewModel.
    init {
        selection = SectionSelection(
            scope = viewModelScope,
            section = MediaType.SERIES,
            selected = _selected,
            settings = settings,
            transitions = transitions,
            rules = rules,
            railItems = { railItems },
            remember = settings.rememberCategorySeries,
        )
        selection.start()
    }

    private companion object {
        const val TAG = "OwnTVHome"

        /** A version lookup slower than this leaves the page as a one-version show. */
        const val VERSION_LOOKUP_TIMEOUT_MS = 3_000L

        /**
         * How long the user must stay on a season before the grid fetches its stills. Longer than the
         * 700 ms focus debounce because this fires on *entering* a show rather than on scrolling, and a
         * show opened by accident is backed out of well inside a second. Deliberately not longer: at a
         * few seconds the grid sits empty long enough to look broken, and the user backs out and
         * re-enters — which costs more requests than it saves.
         */
        const val GRID_DWELL_MS = 1_000L
        val defaultRail = listOf(
            LiveRailItem(LiveKey.Favorites, icon = OwnTVIcon.FAVORITE),
            LiveRailItem(LiveKey.History, icon = OwnTVIcon.HISTORY),
            LiveRailItem(LiveKey.All),
        )
    }
}
