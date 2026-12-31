package tv.own.owntv.features.home

import androidx.compose.runtime.Immutable

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.own.owntv.core.content.AdultContentPolicy
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ChannelWithWatchedAt
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.TrendingDao
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.profiles.ProfileTransitions
import tv.own.owntv.core.profiles.currentOnly
import tv.own.owntv.core.profiles.whileProfileShown
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.MetadataCacheEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.TrendingItemEntity
import tv.own.owntv.core.launcher.LauncherContinuationItem
import tv.own.owntv.core.launcher.LauncherContinuationKind
import tv.own.owntv.core.launcher.LauncherRecommendationPlanner
import tv.own.owntv.core.launcher.LauncherWatchNextType
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.metadata.MetadataImages
import tv.own.owntv.core.metadata.MetadataRepository
import tv.own.owntv.core.repository.MovieRepository
import tv.own.owntv.core.repository.SeriesRepository
import tv.own.owntv.core.repository.activeSourceIds
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.HeroPreviewEngine
import tv.own.owntv.core.trending.TrendingMatcher
import tv.own.owntv.BuildConfig
import tv.own.owntv.core.diagnostics.SafeLog

sealed interface HeroItem {
    val streamUrl: String
    val seekToMs: Long
    val positionMs: Long
    val durationMs: Long
    val watchNextType: LauncherWatchNextType
    val lastEngagementAt: Long

    /** Playlist this item came from — used to give the preview the same source-wide User-Agent the
     *  player uses. */
    val sourceId: Long

    /** This item's own `Key: Value` request headers (M3U), or null. Same reason as [sourceId]. */
    val httpHeaders: String?

    data class MovieHero(
        val movie: MovieEntity,
        val item: LauncherContinuationItem,
    ) : HeroItem {
        override val sourceId: Long = movie.sourceId
        override val httpHeaders: String? = movie.httpHeaders
        override val streamUrl: String = movie.streamUrl
        override val seekToMs: Long = (item.positionMs - 10_000L).coerceAtLeast(0L)
        override val positionMs: Long = item.positionMs
        override val durationMs: Long = item.durationMs
        override val watchNextType: LauncherWatchNextType = item.watchNextType
        override val lastEngagementAt: Long = item.lastEngagementAt
    }

    data class SeriesHero(
        val series: SeriesEntity,
        val episode: EpisodeEntity,
        val item: LauncherContinuationItem,
    ) : HeroItem {
        override val sourceId: Long = series.sourceId // episodes hang off the series, which owns the source
        override val httpHeaders: String? = episode.httpHeaders
        override val streamUrl: String = episode.streamUrl
        override val seekToMs: Long = if (item.watchNextType == LauncherWatchNextType.NEXT) {
            0L
        } else {
            (item.positionMs - 10_000L).coerceAtLeast(0L)
        }
        override val positionMs: Long = item.positionMs
        override val durationMs: Long = item.durationMs
        override val watchNextType: LauncherWatchNextType = item.watchNextType
        override val lastEngagementAt: Long = item.lastEngagementAt
    }

    data class LiveHero(
        val channel: ChannelEntity,
        val watchedAt: Long,
    ) : HeroItem {
        override val sourceId: Long = channel.sourceId
        override val httpHeaders: String? = channel.httpHeaders
        override val streamUrl: String = channel.streamUrl
        override val seekToMs: Long = 0L
        override val positionMs: Long = 0L
        override val durationMs: Long = 0L
        override val watchNextType: LauncherWatchNextType = LauncherWatchNextType.CONTINUE
        override val lastEngagementAt: Long = watchedAt
    }

    data class TrailerHero(
        val itemId: Long,
        val type: tv.own.owntv.core.model.MediaType,
        val title: String,
        val youtubeVideoId: String? = null,
        val posterUrl: String? = null,
        val backdropUrl: String? = null,
        val plot: String? = null,
        val rating: Double? = null,
        val year: Int? = null,
        val durationSecs: Int? = null,
        override val sourceId: Long,
        override val streamUrl: String, // will be empty if youtubeVideoId is set
        override val httpHeaders: String? = null,
    ) : HeroItem {
        override val seekToMs: Long = 0L
        override val positionMs: Long = 0L
        override val durationMs: Long = 0L
        override val watchNextType: LauncherWatchNextType = LauncherWatchNextType.CONTINUE
        override val lastEngagementAt: Long = 0L
    }
}

@Immutable
data class HomeHeroMetadata(
    val backdropUrl: String? = null,
    val logoUrl: String? = null,
    val plot: String? = null,
)

@Immutable
sealed interface TrendingHomeItem {
    val snapshot: TrendingItemEntity
    val stableKey: String get() = "${snapshot.mediaType.name}:${snapshot.tmdbId}"

    data class Movie(
        override val snapshot: TrendingItemEntity,
        val movie: MovieEntity,
    ) : TrendingHomeItem

    data class Series(
        override val snapshot: TrendingItemEntity,
        val series: SeriesEntity,
    ) : TrendingHomeItem
}

@Immutable
data class TrendingDetailsMetadata(
    val cache: MetadataCacheEntity?,
    val tmdbWins: Boolean,
)

@Immutable
sealed interface SubscriptionWarningState {
    data class ExpiringInDays(val days: Int) : SubscriptionWarningState
    data object ExpiringTomorrow : SubscriptionWarningState
    data object ExpiringToday : SubscriptionWarningState
    data object Expired : SubscriptionWarningState
}

@Immutable
data class HomeUiState(
    val trendingItems: List<TrendingHomeItem> = emptyList(),
    val activeTrendingIndex: Int = 0,
    val trendingPreferredLanguage: String = "EN",
    val trendingSeasonCounts: Map<Long, Int> = emptyMap(),
    val heroItems: List<HeroItem> = emptyList(),
    val activeHeroIndex: Int = 0,
    val topRatedMovies: List<MovieEntity> = emptyList(),
    val topRatedSeries: List<SeriesEntity> = emptyList(),
    val recentMovies: List<MovieEntity> = emptyList(),
    val recentSeries: List<SeriesEntity> = emptyList(),
    val continueMovies: List<LauncherContinuationItem> = emptyList(),
    val continueSeries: List<LauncherContinuationItem> = emptyList(),
    val heroMetadata: Map<String, HomeHeroMetadata> = emptyMap(),
    val continuationArtwork: Map<String, String> = emptyMap(),
    val recentLive: List<ChannelEntity> = emptyList(),
    val favoriteLive: List<ChannelEntity> = emptyList(),
    val config: HomeConfig = HomeConfig(),
    val recentGuide: GuideSliceState = GuideSliceState(),
    val favoriteGuide: GuideSliceState = GuideSliceState(),
    val subscriptionWarning: SubscriptionWarningState? = null,
    /** BUG-018: the profile these rails were built for; -1 before the first load (and after a profile switch). */
    val profileId: Long = -1L,
    /**
     * True until the first [HomeViewModel.loadHomeData] completes. Home's queries are profile-scoped and
     * already indexed, but on a cold boot their first reads come off slow eMMC (pages not yet in the OS
     * page cache) — that's the ~half-second gap between the shell painting and `home-data`. While that
     * runs we render a skeleton so the landing screen paints its *structure* instantly instead of flashing
     * the empty state (which looks wrong for a user who does have history). Flips to false the moment real
     * data publishes, and stays false thereafter (refreshes don't re-skeleton).
     */
    val isLoading: Boolean = true,
)

@Immutable
data class GuideSliceState(
    val channels: List<ChannelEntity> = emptyList(),
    val programmes: Map<Long, List<EpgProgrammeEntity>> = emptyMap(),
    val windowStart: Long = 0L,
    val windowEnd: Long = 0L,
    val now: Long = 0L,
) {
    val hasContent: Boolean
        get() = channels.isNotEmpty()
}

/** What the shared top-bar Continue chip points at (Batch 7). */
enum class ContinueKind { LIVE, MOVIE, EPISODE }
/** DETAILS (Phase 10O Stage 6B-4): the title was finished (the 95 % rule); the chip opens its details page instead of
 *  resuming at the very end, which was a black screen. */
enum class ContinueAction { RESUME, PLAY, NEXT_UP, LAST_CHANNEL, DETAILS }

/** A single resumable target: semantic action and display name. */
@Immutable
data class ContinueTarget(
    val kind: ContinueKind,
    /** Display name (movie/series/channel). */
    val name: String,
    val action: ContinueAction,
    val channelId: Long = -1L,
    val movieId: Long = -1L,
    val seriesId: Long = -1L,
    val episodeId: Long = -1L,
    val positionMs: Long = 0L,
)

/** Phase 10O Stage 6B-4: what the Continue chip does with a title's saved place. */
object ContinueActions {
    fun of(positionMs: Long, durationMs: Long, unstarted: ContinueAction): ContinueAction = when {
        tv.own.owntv.core.player.ResumeStart.isCompleted(positionMs, durationMs) -> ContinueAction.DETAILS
        positionMs > 0 -> ContinueAction.RESUME
        else -> unstarted
    }
}

private const val SLICE_WINDOW_MS = 360 * 60_000L
private const val RECENT_LIVE_ROW_LIMIT = 20
private const val RECENT_ROW_LIMIT = 20
/** Candidates per source (top rated / recently added / watched) scored for the Top 10 rails. */
private const val TOP_CANDIDATES = 50

class HomeViewModel(
    private val planner: LauncherRecommendationPlanner,
    private val movieDao: MovieDao,
    private val seriesDao: SeriesDao,
    private val channelDao: ChannelDao,
    private val categoryDao: CategoryDao,
    private val customize: CustomizationStore,
    private val sourceDao: SourceDao,
    private val settings: SettingsRepository,
    private val profileDao: ProfileDao,
    private val heroPreviewEngine: HeroPreviewEngine,
    private val epgSourceStore: EpgSourceStore,
    private val epgDao: EpgDao,
    private val historyDao: tv.own.owntv.core.database.dao.HistoryDao,
    private val progressDao: tv.own.owntv.core.database.dao.ProgressDao,
    private val metadata: MetadataRepository,
    private val trendingDao: TrendingDao,
    private val providerMetadataDao: tv.own.owntv.core.database.dao.ProviderMetadataDao,
    private val movieRepository: MovieRepository,
    private val seriesRepository: SeriesRepository,
    private val catalogChanges: tv.own.owntv.core.database.CatalogChangeSignal,
    private val transitions: ProfileTransitions = ProfileTransitions(),
) : ViewModel() {
    /** PERF-008: the Top-10 rails, reused until an input changes (see [HomeTop10Cache]). */
    private val top10Cache = HomeTop10Cache<Pair<List<MovieEntity>, List<SeriesEntity>>>()

    /** BUG-018: the one place Home's hidden, Kids and adult rules come from (see [HomeContentRules]). */
    private val contentRules = HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao)

    /** PERF-009: titles whose provider info Home has already asked for in this session (see [HomeProviderLookups]). */
    private val providerLookups = HomeProviderLookups()

    /**
     * Trailer Stage 1: resolved trailers this session (per profile, playlist and title), cleared on any profile or rule
     * change. Declared before the init blocks below, which clear it.
     */
    private val trailerResolver = HomeTrailerResolver(lookups = providerLookups)

    private suspend fun getDynamicTopMovies(profileId: Long, sourceIds: List<Long>, rules: HomeContentRules): List<MovieEntity> {
        if (sourceIds.isEmpty()) return emptyList()
        val excluded = { m: MovieEntity -> !rules.allowsMovieInDiscovery(m) }
        val topRated = AdultContentPolicy.fillRail(TOP_CANDIDATES, excluded) { offset, n -> movieDao.topRated(sourceIds, n, offset) }
        val recentlyAdded = AdultContentPolicy.fillRail(TOP_CANDIDATES, excluded) { offset, n -> movieDao.recentlyAdded(sourceIds, n, offset) }
        // Watched titles stay in the history; a hidden, restricted or adult one is only kept out of this rail.
        val watched = movieDao.recentlyWatchedSnapshot(profileId, sourceIds, TOP_CANDIDATES).filterNot(excluded)
        val watchedIds = watched.map { it.id }.toSet()
        val candidates = (topRated + recentlyAdded + watched).distinctBy { it.id }

        val now = System.currentTimeMillis()
        return candidates.map { movie ->
            val rating = movie.rating ?: 0.0
            val ratingScore = if (rating > 0.0) rating * 1.2 else 6.0
            
            val addedAt = movie.addedAt ?: 0L
            val ageDays = if (addedAt > 0L) (now - addedAt).coerceAtLeast(0L) / 86_400_000.0 else 30.0
            val freshnessScore = maxOf(0.0, 4.0 * (1.0 - (ageDays / 30.0)))

            val engagementScore = if (movie.id in watchedIds) 3.0 else 0.0

            val totalScore = ratingScore + freshnessScore + engagementScore
            Triple(movie, totalScore, addedAt)
        }
        .sortedWith(compareByDescending<Triple<MovieEntity, Double, Long>> { it.second }
            .thenByDescending { it.third }
            .thenByDescending { it.first.id })
        .map { it.first }
        // BUG-038: one card per film; the best-ranked version stays.
        .let { ranked -> HomeRailVersions.firstOfEachTitle(ranked, { it.titleSignature }, { it.parsedYear }) }
        .take(10)
    }

    private suspend fun getDynamicTopSeries(profileId: Long, sourceIds: List<Long>, rules: HomeContentRules): List<SeriesEntity> {
        if (sourceIds.isEmpty()) return emptyList()
        val excluded = { s: SeriesEntity -> !rules.allowsSeriesInDiscovery(s) }
        val topRated = AdultContentPolicy.fillRail(TOP_CANDIDATES, excluded) { offset, n -> seriesDao.topRated(sourceIds, n, offset) }
        val recentlyAdded = AdultContentPolicy.fillRail(TOP_CANDIDATES, excluded) { offset, n -> seriesDao.recentlyAdded(sourceIds, n, offset) }
        val watched = seriesDao.recentlyWatchedSnapshot(profileId, sourceIds, TOP_CANDIDATES).filterNot(excluded)
        val watchedIds = watched.map { it.id }.toSet()
        val candidates = (topRated + recentlyAdded + watched).distinctBy { it.id }

        val now = System.currentTimeMillis()
        return candidates.map { series ->
            val rating = series.rating ?: 0.0
            val ratingScore = if (rating > 0.0) rating * 1.2 else 6.0
            
            val addedAt = series.addedAt ?: 0L
            val ageDays = if (addedAt > 0L) (now - addedAt).coerceAtLeast(0L) / 86_400_000.0 else 30.0
            val freshnessScore = maxOf(0.0, 4.0 * (1.0 - (ageDays / 30.0)))

            val engagementScore = if (series.id in watchedIds) 3.0 else 0.0

            val totalScore = ratingScore + freshnessScore + engagementScore
            Triple(series, totalScore, addedAt)
        }
        .sortedWith(compareByDescending<Triple<SeriesEntity, Double, Long>> { it.second }
            .thenByDescending { it.third }
            .thenByDescending { it.first.id })
        .map { it.first }
        // BUG-038: one card per series; the best-ranked version stays.
        .let { ranked -> HomeRailVersions.firstOfEachTitle(ranked, { it.titleSignature }, { it.parsedYear }) }
        .take(10)
    }
    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private val promotionRepository = tv.own.owntv.core.promotions.HomePromotionRepository()
    private val _promotions = MutableStateFlow<List<tv.own.owntv.core.promotions.HomePromotion>>(emptyList())
    val promotions: StateFlow<List<tv.own.owntv.core.promotions.HomePromotion>> = _promotions.asStateFlow()

    init {
        // Room invalidates this after the worker atomically replaces a snapshot, so Home updates even
        // when the user stays on the screen throughout a background post-sync refresh.
        viewModelScope.launch {
            trendingDao.observeAllItems().collect {
                currentProfileId()?.let { profileId -> launchLoad(profileId) }
            }
        }
        // Phase 10N: the reset below waits for the new profile's rules, so the previous profile's rails stayed until
        // those had loaded. This one waits for nothing. The preview stops even before the new profile is stored.
        viewModelScope.launch {
            settings.activeProfileId.collect { pid ->
                val shown = _uiState.value.profileId
                if (shown != -1L && shown != pid) {
                    loadJob?.cancel()
                    _uiState.value = HomeUiState()
                }
                // Trailer Stage 1: no trailer resolved for the previous profile is offered to this one.
                trailerResolver.clear()
            }
        }
        transitions.onChange(viewModelScope, clear = ::stopPreview)
        // BUG-018: a profile switch drops the previous profile's rails at once (they are never shown under the
        // new profile while its load runs), and a change to the active profile's hidden or Kids rules reloads
        // Home even while it stays on screen. Every click is checked against the rules again regardless.
        viewModelScope.launch {
            var lastProfile: Long? = null
            settings.activeProfileId
                .flatMapLatest { pid -> if (pid < 0) flowOf(pid to null) else restrictionInputs(pid).map { pid to it } }
                .distinctUntilChanged()
                .collect { (pid, _) ->
                    // Trailer Stage 1: a hidden title, a Kids change or a playlist change drops every resolved trailer.
                    trailerResolver.clear()
                    val shown = _uiState.value.profileId
                    if (shown != -1L && shown != pid) {
                        loadJob?.cancel()
                        _uiState.value = HomeUiState()
                    }
                    if (lastProfile == pid) currentProfileId()?.let { launchLoad(it) }
                    lastProfile = pid
                }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val list = promotionRepository.fetchEligiblePromotions()
            _promotions.value = list
            SafeLog.d("HomeViewModel", "HOME_PROMO: viewmodel_received=${list.size}")
        }
    }

    // --- Batch 7: the single most-recent resumable item, for the shared top-bar Continue chip. ---
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val continueTarget: StateFlow<ContinueTarget?> = settings.activeProfileId.distinctUntilChanged()
        .currentOnly(owner = { it }, none = null as ContinueTarget?) { pid ->
            if (pid < 0) flowOf(null)
            else historyDao.observeMostRecent(pid).map { h -> h?.let { resolveContinue(pid, it) } }
        }
        .stateIn(viewModelScope, whileProfileShown(settings.activeProfileId), null)

    private fun continueAction(p: tv.own.owntv.core.database.entity.PlaybackProgressEntity?, unstarted: ContinueAction): ContinueAction =
        ContinueActions.of(p?.positionMs ?: 0L, p?.durationMs ?: 0L, unstarted)

    private suspend fun resolveContinue(
        pid: Long,
        h: tv.own.owntv.core.database.entity.WatchHistoryEntity,
    ): ContinueTarget? = when (h.mediaType) {
        MediaType.MOVIE -> movieDao.getById(h.itemId)?.let { m ->
            if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, m.categoryId, profileDao, categoryDao)) return@let null
            if (contentRules.forProfile(pid)?.allowsMovie(m) != true) return@let null
            val p = progressDao.get(pid, MediaType.MOVIE, m.id)
            val pos = p?.positionMs ?: 0L
            val action = continueAction(p, ContinueAction.PLAY)
            ContinueTarget(ContinueKind.MOVIE, m.name, action, movieId = m.id, positionMs = if (action == ContinueAction.RESUME) pos else 0L)
        }
        MediaType.EPISODE -> seriesDao.getEpisodeById(h.itemId)?.let { ep ->
            seriesDao.getSeriesById(ep.seriesId)?.let { s ->
                if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, s.categoryId, profileDao, categoryDao)) return@let null
                if (contentRules.forProfile(pid)?.allowsSeries(s) != true) return@let null
                val p = progressDao.get(pid, MediaType.EPISODE, ep.id)
                val pos = p?.positionMs ?: 0L
                val action = continueAction(p, ContinueAction.NEXT_UP)
                ContinueTarget(ContinueKind.EPISODE, s.name, action, seriesId = ep.seriesId, episodeId = ep.id, positionMs = if (action == ContinueAction.RESUME) pos else 0L)
            }
        }
        MediaType.LIVE -> channelDao.getById(h.itemId)?.let { c ->
            if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, c.categoryId, profileDao, categoryDao)) return@let null
            if (contentRules.forProfile(pid)?.allowsChannel(c) != true) return@let null
            ContinueTarget(ContinueKind.LIVE, c.name, ContinueAction.LAST_CHANNEL, channelId = c.id)
        }
        else -> null
    }

    private val _heroFocused = MutableStateFlow(false)
    private val _previewEnabled = MutableStateFlow(true)
    private val _lastHeroInteractionMs = MutableStateFlow(0L)
    private val resolvingHeroKeys = mutableSetOf<String>()


    /** PERF-008: the Home load in flight; a newer one replaces it, so an older result never lands last. */
    private var loadJob: kotlinx.coroutines.Job? = null
    private val resolvingContinuationArtworkKeys = mutableSetOf<String>()

    val lastHeroInteractionMs: StateFlow<Long> = _lastHeroInteractionMs.asStateFlow()

    /** D2 (Trailer Stage 1): see [HomeAutoPreview.previewActive] — no longer tied to Keep Watching having items. */
    val isPreviewActive: StateFlow<Boolean> = combine(_heroFocused, _previewEnabled) { focused, enabled ->
        HomeAutoPreview.previewActive(focused, enabled)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setPreviewEnabled(enabled: Boolean) {
        _previewEnabled.value = enabled
    }

    fun setHeroFocused(focused: Boolean) {
        _heroFocused.value = focused
    }

    fun navigateHero(index: Int) {
        val items = _uiState.value.heroItems
        if (index !in items.indices) return
        _uiState.value = _uiState.value.copy(activeHeroIndex = index)
    }

    fun navigateTrending(index: Int) {
        val items = _uiState.value.trendingItems
        if (index !in items.indices) return
        _uiState.value = _uiState.value.copy(activeTrendingIndex = index)
    }

    /** Re-resolve the exact saved provider row immediately before an action in case a sync replaced it. */
    suspend fun revalidateTrendingItem(item: TrendingHomeItem): TrendingHomeItem? = withContext(Dispatchers.IO) {
        // BUG-018: and against the active profile's rules as they are now (a stale card never opens).
        val rules = activeRules() ?: return@withContext null
        when (item) {
            is TrendingHomeItem.Movie -> movieDao.getById(item.movie.id)
                ?.takeIf { it.sourceId == item.snapshot.sourceId && rules.allowsMovieInDiscovery(it) }
                ?.let { item.copy(movie = it) }
            is TrendingHomeItem.Series -> seriesDao.getSeriesById(item.series.id)
                ?.takeIf { it.sourceId == item.snapshot.sourceId && rules.allowsSeriesInDiscovery(it) }
                ?.let { item.copy(series = it) }
        }
    }

    /**
     * BUG-018: the action-time checks behind every Home card. Each re-reads the title and the ACTIVE profile's
     * rules from the database, so a card left on screen after a profile switch, a hide, a Kids change or a
     * sync that moved the title cannot open or play it. Null (or false) means refused; unknown rules refuse.
     */
    suspend fun allowedMovie(movieId: Long): MovieEntity? = withContext(Dispatchers.IO) {
        val rules = activeRules() ?: return@withContext null
        movieDao.getById(movieId)?.takeIf { rules.allowsMovie(it) && it.sourceId in activeIds(rules.profileId, MediaType.MOVIE) }
    }

    suspend fun allowedSeries(seriesId: Long): SeriesEntity? = withContext(Dispatchers.IO) {
        val rules = activeRules() ?: return@withContext null
        seriesDao.getSeriesById(seriesId)?.takeIf { rules.allowsSeries(it) && it.sourceId in activeIds(rules.profileId, MediaType.SERIES) }
    }

    suspend fun allowsEpisode(episodeId: Long): Boolean = withContext(Dispatchers.IO) {
        val rules = activeRules() ?: return@withContext false
        val show = seriesDao.getEpisodeById(episodeId)?.let { seriesDao.getSeriesById(it.seriesId) } ?: return@withContext false
        rules.allowsSeries(show) && show.sourceId in activeIds(rules.profileId, MediaType.SERIES)
    }

    suspend fun allowedChannel(channelId: Long): ChannelEntity? = withContext(Dispatchers.IO) {
        val rules = activeRules() ?: return@withContext null
        channelDao.getById(channelId)?.takeIf { rules.allowsChannel(it) && it.sourceId in activeIds(rules.profileId, MediaType.LIVE) }
    }

    /** The zap list handed to Live TV with a Home channel: only channels the active profile may play. */
    suspend fun allowedChannels(channels: List<ChannelEntity>): List<ChannelEntity> = withContext(Dispatchers.IO) {
        val rules = activeRules() ?: return@withContext emptyList()
        val ids = activeIds(rules.profileId, MediaType.LIVE)
        channels.filter { rules.allowsChannel(it) && it.sourceId in ids }
    }

    private suspend fun activeRules(): HomeContentRules? = currentProfileId()?.let { contentRules.forProfile(it) }

    private suspend fun activeIds(profileId: Long, type: MediaType): Set<Long> =
        activeSourceIds(settings, sourceDao, profileId, type).toSet()

    /** Whether [hero]'s title may still be previewed by the active profile (re-read, as for a click). */
    private suspend fun heroAllowed(hero: HeroItem): Boolean = when (hero) {
        is HeroItem.MovieHero -> allowedMovie(hero.movie.id) != null
        is HeroItem.SeriesHero -> allowedSeries(hero.series.id) != null
        is HeroItem.LiveHero -> allowedChannel(hero.channel.id) != null
        is HeroItem.TrailerHero -> if (hero.type == MediaType.MOVIE) allowedMovie(hero.itemId) != null else allowedSeries(hero.itemId) != null
    }

    /** The active profile's hidden and Kids settings: a change to any of them reloads Home. */
    private fun restrictionInputs(profileId: Long) = combine(
        customize.observe(profileId, MediaType.LIVE),
        customize.observe(profileId, MediaType.MOVIE),
        customize.observe(profileId, MediaType.SERIES),
        profileDao.observeById(profileId),
    ) { live, movie, series, profile ->
        listOf(
            live.hiddenItems.keys, live.hiddenCategories,
            movie.hiddenItems.keys, movie.hiddenCategories,
            series.hiddenItems.keys, series.hiddenCategories,
            profile?.isKids,
        )
    }

    /** Load the same full cached TMDB payload used by Movies/Series details, using Trending's exact id. */
    suspend fun resolveTrendingDetails(item: TrendingHomeItem): TrendingDetailsMetadata = withContext(Dispatchers.IO) {
        val config = settings.metadataConfig()
        val cache = when (item) {
            is TrendingHomeItem.Movie -> metadata.resolveKnownMovie(item.movie, item.snapshot.tmdbId)
            is TrendingHomeItem.Series -> metadata.resolveKnownSeries(item.series, item.snapshot.tmdbId)
        }
        TrendingDetailsMetadata(cache = cache, tmdbWins = config.mode.tmdbWins)
    }

    fun onHeroUserNavigate(index: Int) {
        _lastHeroInteractionMs.value = System.currentTimeMillis()
        navigateHero(index)
        resolveHeroMetadata(index)
    }

    fun resolveSeriesContinuationArtwork(item: LauncherContinuationItem) {
        if (item.kind != LauncherContinuationKind.EPISODE) return
        if (_uiState.value.continuationArtwork.containsKey(item.stableKey)) return
        if (!resolvingContinuationArtworkKeys.add(item.stableKey)) return

        viewModelScope.launch {
            try {
                delay(250)
                val art = withContext(Dispatchers.IO) { seriesContinuationArtwork(item) } ?: return@launch
                _uiState.value = _uiState.value.copy(
                    continuationArtwork = _uiState.value.continuationArtwork + (item.stableKey to art),
                )
            } finally {
                resolvingContinuationArtworkKeys.remove(item.stableKey)
            }
        }
    }

    fun stopPreview() {
        heroPreviewEngine.stop()
    }

    /**
     * Start the hero preview for [hero] with the SAME request identity the player would use: the
     * playlist's User-Agent plus the item's own headers. Without them a source that needs a custom UA or
     * a Referer had a home screen that 403'd on every preview while the item itself played fine.
     */
    suspend fun startPreview(hero: HeroItem) {
        if (hero is HeroItem.TrailerHero) {
            if (!hero.youtubeVideoId.isNullOrBlank() || hero.streamUrl.isBlank()) return
        }
        // BUG-018: never preview a title the active profile may no longer see.
        if (!heroAllowed(hero)) return
        val ua = withContext(Dispatchers.IO) {
            runCatching { sourceDao.getById(hero.sourceId)?.userAgent }.getOrNull()
        }
        if (BuildConfig.DEBUG) {
            SafeLog.d("HomePreview", "player prepare: title=${(hero as? HeroItem.TrailerHero)?.title} url=${tv.own.owntv.core.network.HttpClient.redactUrl(hero.streamUrl)}")
        }
        heroPreviewEngine.play(hero.streamUrl, hero.seekToMs, ua, hero.httpHeaders)
    }

    suspend fun resolveTrailerHero(item: Any): HeroItem? = withContext(Dispatchers.IO) {
        val type: MediaType
        val id: Long
        val name: String
        val poster: String?
        val backdrop: String?
        val plot: String?
        val rating: Double?
        val year: Int?
        val sourceId: Long
        val remoteId: String?

        // BUG-018: a dwell on a card left over from before a rule change resolves no trailer or artwork.
        val allowed = when (item) {
            is MovieEntity -> allowedMovie(item.id) != null
            is SeriesEntity -> allowedSeries(item.id) != null
            else -> false
        }
        if (!allowed) return@withContext null

        when (item) {
            is MovieEntity -> {
                type = MediaType.MOVIE
                id = item.id
                name = item.name
                poster = item.posterUrl
                backdrop = item.backdropUrl
                plot = item.plot
                rating = item.rating
                year = item.year
                sourceId = item.sourceId
                remoteId = item.remoteId
            }
            is SeriesEntity -> {
                type = MediaType.SERIES
                id = item.id
                name = item.name
                poster = item.posterUrl
                backdrop = item.backdropUrl
                plot = item.plot
                rating = item.rating
                year = item.year
                sourceId = item.sourceId
                remoteId = item.remoteId
            }
            else -> return@withContext null
        }

        val typeKey = if (type == MediaType.MOVIE) "movie" else "series"
        val lookupKey = if (!remoteId.isNullOrBlank()) "$typeKey:$sourceId:$remoteId" else "$typeKey:$sourceId:$id"
        val profileId = currentProfileId() ?: return@withContext null
        val title = HomeTrailerResolver.Title(
            key = HomeTrailerCache.Key(profileId, type, sourceId, remoteId?.takeIf { it.isNotBlank() } ?: "id:$id"),
            lookupKey = lookupKey,
        )

        // Trailer Stage 1: this session's cache, then the stored provider info, then stored TMDB data, and only when
        // none has a trailer the provider (PERF-009: once per title per session; Phase 9B: only an answer ends the
        // lookups for a title). A series whose trailer is already stored no longer downloads its whole episode list.
        val source = trailerResolver.resolve(
            title,
            object : HomeTrailerResolver.Reads {
                override suspend fun allowed(): Boolean = when (item) {
                    is MovieEntity -> allowedMovie(item.id) != null
                    is SeriesEntity -> allowedSeries(item.id) != null
                    else -> false
                }

                override suspend fun cachedProvider(): HomeTrailerResolver.Provider? =
                    providerMetadataDao.getMetadata(lookupKey)?.let { HomeTrailerResolver.Provider(it.trailer, it.durationSecs) }

                override suspend fun cachedTmdbTrailer(): String? = try {
                    when (item) {
                        is MovieEntity -> metadata.resolveMovie(item, allowNetwork = false)?.trailerKey
                        is SeriesEntity -> metadata.resolveSeries(item, allowNetwork = false)?.trailerKey
                        else -> null
                    }
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    null
                }

                override suspend fun fetchProvider(): HomeTrailerResolver.Fetch = when (item) {
                    is MovieEntity -> movieRepository.getProviderMetadata(item).let {
                        HomeTrailerResolver.Fetch(
                            it?.let { m -> HomeTrailerResolver.Provider(m.trailer, m.durationSecs) },
                            answered = it != null && !movieRepository.isStale(it),
                        )
                    }
                    is SeriesEntity -> {
                        val answered = seriesRepository.loadEpisodesWithInfo(item) != null
                        HomeTrailerResolver.Fetch(
                            providerMetadataDao.getMetadata(lookupKey)?.let { HomeTrailerResolver.Provider(it.trailer, it.durationSecs) },
                            answered = answered,
                        )
                    }
                    else -> HomeTrailerResolver.Fetch(null, answered = false)
                }

                override fun epoch(): Int = transitions.epoch
            },
            trace = HomeTrailerTrace::event,
        ) ?: return@withContext null

        // Always return a TrailerHero so the card can expand and show artwork even without a trailer.
        return@withContext HeroItem.TrailerHero(
            itemId = id,
            type = type,
            title = name,
            youtubeVideoId = source.youtubeId,
            posterUrl = poster,
            backdropUrl = backdrop,
            plot = plot,
            rating = rating,
            year = year,
            durationSecs = source.durationSecs,
            sourceId = sourceId,
            streamUrl = source.streamUrl.orEmpty(),
        )
    }

    /**
     * Reload Home. PERF-008: returning to Home ([force] false) reuses the Top-10 rails while nothing they are
     * built from has changed; a manual refresh ([force] true) recomputes them as before.
     */
    fun refresh(force: Boolean = false) {
        if (force) top10Cache.invalidate()
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            launchLoad(pid)
        }
    }

    /**
     * PERF-008: one Home load at a time. Returning to Home and a post-sync snapshot change each started a full
     * load, both ran at once, and whichever finished last overwrote the other — possibly the older data.
     * A new load now cancels the one in flight (its result is dropped at the hand-back to Main).
     */
    private fun launchLoad(profileId: Long) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch { loadHomeData(profileId) }
    }

    private suspend fun loadHomeData(profileId: Long) {
        val previous = _uiState.value
        val state = withContext(Dispatchers.IO) {
            // PERF-008: read before any input, so a write landing after this point can never be cached as current.
            val catalogVersion = catalogChanges.version()
            val config = settings.homeConfig(profileId).first()
            val metadataConfig = settings.metadataConfig()
            val preferredLanguage = metadataConfig.resolvedLanguage.substringBefore('-').ifBlank { "en" }.uppercase()
            // Active-playlist filter + per-section enabledScope: Home rails never show Off sections.
            val liveIds = activeSourceIds(settings, sourceDao, profileId, MediaType.LIVE).toSet()
            val movieIds = activeSourceIds(settings, sourceDao, profileId, MediaType.MOVIE).toSet()
            val seriesIds = activeSourceIds(settings, sourceDao, profileId, MediaType.SERIES).toSet()
            // BUG-018: hidden titles, hidden categories and Kids restrictions apply to EVERY rail, and adult
            // (X-rated) provider categories never surface on the discovery rails, for any profile. Read fresh
            // for this load; when they cannot be read, Home shows nothing (fail closed).
            val rules = contentRules.forProfile(profileId)
                ?: return@withContext HomeUiState(config = config, profileId = profileId, isLoading = false)
            val trending = buildTrendingItems(
                movieSourceIds = movieIds,
                seriesSourceIds = seriesIds,
                rules = rules,
                sourceOrder = (movieIds + seriesIds).distinct().toList(),
                metadataEnabled = metadataConfig.enabled,
                preferredLanguage = preferredLanguage,
            )
            val trendingSeriesIds = trending.filterIsInstance<TrendingHomeItem.Series>().map { it.series.id }
            val trendingSeasonCounts = if (trendingSeriesIds.isEmpty()) emptyMap() else {
                seriesDao.storedSeasonCounts(trendingSeriesIds).associate { it.seriesId to it.seasonCount }
            }

            // PERF-008: keyed by the profile and everything the ranking reads (hidden and Kids-restricted
            // categories included), plus the catalogue version.
            val top10Key = HomeTop10Cache.Key(
                profileId = profileId,
                inputs = listOf(movieIds, seriesIds, rules),
                catalogVersion = catalogVersion,
            )
            val (cachedTopMovies, cachedTopSeries) = top10Cache.getOrCompute(top10Key) {
                Pair(
                    getDynamicTopMovies(profileId, movieIds.toList(), rules),
                    getDynamicTopSeries(profileId, seriesIds.toList(), rules),
                )
            }
            // BUG-018: a cached ranking is re-read and re-checked on every load (two small queries), so it can
            // never show a title this load's rules refuse — even inside Room's change-notice window.
            val topMovies = HomeTop10Cache.revalidate(cachedTopMovies, { it.id }, { ids -> movieDao.getByIds(ids) }) {
                it.sourceId in movieIds && rules.allowsMovieInDiscovery(it)
            }
            val topSeries = HomeTop10Cache.revalidate(cachedTopSeries, { it.id }, { ids -> seriesDao.getSeriesByIds(ids) }) {
                it.sourceId in seriesIds && rules.allowsSeriesInDiscovery(it)
            }
            // Filled past refused items, so the rail still holds RECENT_ROW_LIMIT titles when enough exist.
            // BUG-038: and past later versions of a title already shown (the newest version stays); the rules are
            // checked first, so a refused version never takes an allowed one's place.
            val recentMovieTitles = HomeRailVersions.Seen<MovieEntity>({ it.titleSignature }, { it.parsedYear })
            val recentMovies = if (movieIds.isEmpty()) emptyList() else AdultContentPolicy.fillRail(
                RECENT_ROW_LIMIT, { m: MovieEntity -> !rules.allowsMovieInDiscovery(m) || recentMovieTitles.repeats(m) },
            ) { offset, n -> movieDao.recentlyAdded(movieIds.toList(), n, offset) }
            val recentSeriesTitles = HomeRailVersions.Seen<SeriesEntity>({ it.titleSignature }, { it.parsedYear })
            val recentSeries = if (seriesIds.isEmpty()) emptyList() else AdultContentPolicy.fillRail(
                RECENT_ROW_LIMIT, { s: SeriesEntity -> !rules.allowsSeriesInDiscovery(s) || recentSeriesTitles.repeats(s) },
            ) { offset, n -> seriesDao.recentlyAdded(seriesIds.toList(), n, offset) }

            val allItems = planner.buildContinuationItems(profileId)
            val visibleItems = allItems
                .filter { item ->
                    val sid = continuationSourceId(item) ?: return@filter false
                    when (item.kind) {
                        LauncherContinuationKind.MOVIE -> sid in movieIds
                        LauncherContinuationKind.EPISODE -> sid in seriesIds
                        LauncherContinuationKind.LIVE -> sid in liveIds
                    }
                }
                .filter { isContinuationAllowed(it, rules) }
            // One card per film in EVERY row built from this list (Keep Watching and Continue Watching
            // Movies): when two versions of a title (1080p and 4K, say) are both part-way, only the one
            // watched last stays. Folded only when certainly the same title (same signature and year).
            val items = visibleItems.let { list ->
                val movieRowIds = list.filter { it.kind == LauncherContinuationKind.MOVIE }.map { it.sourceItemId }.distinct()
                if (movieRowIds.size < 2) return@let list
                val rows = movieDao.getByIds(movieRowIds).associateBy { it.id }
                ContinueWatchingFold.fold(
                    list,
                    isMovie = { it.kind == LauncherContinuationKind.MOVIE },
                    lastUsedOf = { it.lastEngagementAt },
                    groupKeyOf = { item ->
                        rows[item.sourceItemId]?.let {
                            tv.own.owntv.core.catalog.versions.VersionMatcher.certainGroupKey(it.titleSignature, it.parsedYear)
                        }
                    },
                )
            }
            val movies = items.filter { it.kind == LauncherContinuationKind.MOVIE }
            val series = items.filter { it.kind == LauncherContinuationKind.EPISODE }
            val liveWithTs = recentlyWatchedLive(profileId, liveIds, filtering = true, RECENT_LIVE_ROW_LIMIT)
                .filter { rules.allowsChannel(it.channel) }
            val live = liveWithTs.map { it.channel }
            val favLive = channelDao.favoritesListAlpha(profileId).first()
                .filter { c -> c.sourceId in liveIds }
                .filter { rules.allowsChannel(it) }
            val heroItems = buildHeroItems(items, liveWithTs, config)
            val recentGuide = if (HomeRow.RECENT_CHANNELS in config.visibleOrder && config.recentLiveMode == HomeLiveRowMode.ON_NOW) {
                buildLiveGuide(profileId, liveIds, live)
            } else {
                GuideSliceState()
            }
            val favoriteGuide = if (HomeRow.FAVORITE_CHANNELS in config.visibleOrder && config.favoriteLiveMode == HomeLiveRowMode.ON_NOW) {
                buildLiveGuide(profileId, liveIds, favLive)
            } else {
                GuideSliceState()
            }

            val defaultId = settings.defaultSourceId.first()
            val relevant = if (defaultId > 0) sourceDao.getById(defaultId)?.let { listOf(it) }.orEmpty()
            else sourceDao.observeForProfile(profileId).first()
            val mostUrgent = relevant.filter { it.expiryMs != null }.minByOrNull { it.expiryMs!! }
            val subscriptionWarning = mostUrgent?.expiryMs?.let { SubscriptionWarningCalculator.calculate(it) }

            HomeUiState(
                trendingItems = trending,
                activeTrendingIndex = previous.activeTrendingIndex.coerceIn(0, (trending.size - 1).coerceAtLeast(0)),
                trendingPreferredLanguage = preferredLanguage,
                trendingSeasonCounts = trendingSeasonCounts,
                heroItems = heroItems,
                // PERF-008: a reload keeps the hero on the card it showed, when that card is still there.
                activeHeroIndex = HomeHeroIndex.keep(previous.heroItems.getOrNull(previous.activeHeroIndex)?.let(::homeHeroKey), heroItems.map(::homeHeroKey)),
                topRatedMovies = topMovies,
                topRatedSeries = topSeries,
                recentMovies = recentMovies,
                recentSeries = recentSeries,
                continueMovies = movies,
                continueSeries = series,
                heroMetadata = previous.heroMetadata.filterKeys { key -> heroItems.any { homeHeroKey(it) == key } },
                continuationArtwork = previous.continuationArtwork.filterKeys { key -> series.any { it.stableKey == key } },
                recentLive = live,
                favoriteLive = favLive,
                config = config,
                recentGuide = recentGuide,
                favoriteGuide = favoriteGuide,
                subscriptionWarning = subscriptionWarning,
                profileId = profileId,
                isLoading = false,
            )
        }
        // BUG-018: a load for a profile that is no longer active is dropped, never shown.
        if (currentProfileId() != profileId) return
        _uiState.value = state
        tv.own.owntv.Perf.stamp("home-data")
    }

    private fun resolveHeroMetadata(index: Int) {
        val item = _uiState.value.heroItems.getOrNull(index) ?: return
        if (item is HeroItem.LiveHero) return

        val key = homeHeroKey(item)
        if (_uiState.value.heroMetadata.containsKey(key)) return
        if (!resolvingHeroKeys.add(key)) return

        viewModelScope.launch {
            try {
                delay(250)
                val current = _uiState.value.heroItems.getOrNull(_uiState.value.activeHeroIndex)
                if (current == null || homeHeroKey(current) != key) return@launch

                val resolved = withContext(Dispatchers.IO) { heroMetadata(item) } ?: return@launch
                _uiState.value = _uiState.value.copy(
                    heroMetadata = _uiState.value.heroMetadata + (key to resolved),
                )
            } finally {
                resolvingHeroKeys.remove(key)
            }
        }
    }

    private suspend fun heroMetadata(item: HeroItem): HomeHeroMetadata? = when (item) {
        is HeroItem.MovieHero -> metadata.resolveMovie(item.movie)?.let { cache ->
            HomeHeroMetadata(
                backdropUrl = MetadataImages.backdrop(cache.backdropPath, size = "w1280"),
                logoUrl = MetadataImages.logo(cache.logoPath),
                plot = cache.overview?.takeIf { it.isNotBlank() },
            )
        }
        is HeroItem.SeriesHero -> {
            val show = metadata.resolveSeries(item.series)
            val episode = if (show?.overview.isNullOrBlank()) metadata.resolveEpisode(item.series, item.episode) else null
            when {
                show != null || episode != null -> HomeHeroMetadata(
                    backdropUrl = MetadataImages.backdrop(show?.backdropPath, size = "w1280")
                        ?: MetadataImages.backdrop(episode?.backdropPath ?: episode?.posterPath, size = "w1280"),
                    logoUrl = MetadataImages.logo(show?.logoPath),
                    plot = show?.overview?.takeIf { it.isNotBlank() } ?: episode?.overview?.takeIf { it.isNotBlank() },
                )
                else -> null
            }
        }
        is HeroItem.LiveHero -> null
        is HeroItem.TrailerHero -> HomeHeroMetadata(
            backdropUrl = item.backdropUrl,
            plot = item.plot,
        )
    }

    private suspend fun seriesContinuationArtwork(item: LauncherContinuationItem): String? {
        val episode = seriesDao.getEpisodeById(item.targetItemId) ?: return null
        val series = seriesDao.getSeriesById(episode.seriesId) ?: return null
        val episodeMeta = metadata.resolveEpisode(series, episode)
        val showMeta = if (episodeMeta == null) metadata.resolveSeries(series) else null
        return MetadataImages.backdrop(episodeMeta?.backdropPath ?: episodeMeta?.posterPath, size = "w780")
            ?: MetadataImages.backdrop(showMeta?.backdropPath, size = "w780")
            ?: series.backdropUrl?.takeIf { it.isNotBlank() }
            ?: series.posterUrl?.takeIf { it.isNotBlank() }
    }

    private suspend fun buildTrendingItems(
        movieSourceIds: Set<Long>,
        seriesSourceIds: Set<Long>,
        rules: HomeContentRules,
        sourceOrder: List<Long>,
        metadataEnabled: Boolean,
        preferredLanguage: String,
    ): List<TrendingHomeItem> {
        if (!metadataEnabled) return emptyList()
        val sourceIds = (movieSourceIds + seriesSourceIds).toList()
        if (sourceIds.isEmpty()) return emptyList()
        val snapshots = trendingDao.getItemsForSources(sourceIds)
        if (snapshots.isEmpty()) return emptyList()

        val movieRows = movieDao.getByIds(snapshots.filter { it.mediaType == MediaType.MOVIE }.map { it.providerItemId })
            .associateBy { it.id }
        val seriesRows = seriesDao.getSeriesByIds(snapshots.filter { it.mediaType == MediaType.SERIES }.map { it.providerItemId })
            .associateBy { it.id }
        val resolved = snapshots.mapNotNull { snapshot ->
            when (snapshot.mediaType) {
                MediaType.MOVIE -> movieRows[snapshot.providerItemId]
                    ?.takeIf { it.sourceId in movieSourceIds && rules.allowsMovieInDiscovery(it) }
                    ?.let { TrendingHomeItem.Movie(snapshot, it) }
                MediaType.SERIES -> seriesRows[snapshot.providerItemId]
                    ?.takeIf { it.sourceId in seriesSourceIds && rules.allowsSeriesInDiscovery(it) }
                    ?.let { TrendingHomeItem.Series(snapshot, it) }
                else -> null
            }
        }
        val sourceRanks = sourceOrder.withIndex().associate { it.value to it.index }
        val deduplicated = resolved
            .groupBy { it.snapshot.mediaType to it.snapshot.tmdbId }
            .values
            .map { variants ->
                variants.minWith(
                    compareBy<TrendingHomeItem> { homeLanguageRank(it.snapshot.providerLanguage, preferredLanguage) }
                        .thenByDescending { homeQualityRank(it.snapshot.advertisedQuality) }
                        .thenBy { sourceRanks[it.snapshot.sourceId] ?: Int.MAX_VALUE }
                        .thenBy { it.snapshot.position },
                )
            }
        val movies = deduplicated.filter { it.snapshot.mediaType == MediaType.MOVIE }
            .sortedBy { it.snapshot.trendingRank }
            .take(TrendingMatcher.MAX_PER_MEDIA_TYPE)
        val series = deduplicated.filter { it.snapshot.mediaType == MediaType.SERIES }
            .sortedBy { it.snapshot.trendingRank }
            .take(TrendingMatcher.MAX_PER_MEDIA_TYPE)
        val seriesTarget = if (movies.size >= 5) 5 else TrendingMatcher.MAX_TOTAL - movies.size
        val selectedSeries = series.take(seriesTarget)
        val selectedMovies = movies.take(TrendingMatcher.MAX_TOTAL - selectedSeries.size)
        val interleaved = buildList {
            for (index in 0 until maxOf(selectedMovies.size, selectedSeries.size)) {
                selectedMovies.getOrNull(index)?.let(::add)
                selectedSeries.getOrNull(index)?.let(::add)
            }
        }.take(TrendingMatcher.MAX_TOTAL)
        return interleaved.takeIf { it.size >= TrendingDao.MIN_ELIGIBLE_ITEMS }.orEmpty()
    }

    private fun homeLanguageRank(language: String?, preferred: String): Int = when {
        language == preferred -> 0
        language == "EN" -> 1
        language == null -> 2
        else -> 3
    }

    private fun homeQualityRank(quality: String?): Int = when (quality) {
        "8K" -> 5
        "4K", "4K UHD" -> 4
        "FHD", "1080p FHD" -> 3
        "HD", "720p HD" -> 2
        "SD" -> 1
        else -> 0
    }

    /** BUG-018: hidden and Kids rules for the history rails (a title that is gone is not shown). */
    private suspend fun isContinuationAllowed(item: LauncherContinuationItem, rules: HomeContentRules): Boolean =
        when (item.kind) {
            LauncherContinuationKind.MOVIE -> movieDao.getById(item.sourceItemId)?.let(rules::allowsMovie) ?: false
            LauncherContinuationKind.EPISODE -> seriesDao.getEpisodeById(item.targetItemId)
                ?.let { ep -> seriesDao.getSeriesById(ep.seriesId) }?.let(rules::allowsSeries) ?: false
            LauncherContinuationKind.LIVE -> channelDao.getById(item.sourceItemId)?.let(rules::allowsChannel) ?: false
        }

    /** The playlist a continuation item belongs to, for the active-playlist filter (null if it's gone). */
    private suspend fun continuationSourceId(item: LauncherContinuationItem): Long? = when (item.kind) {
        LauncherContinuationKind.MOVIE -> movieDao.getById(item.sourceItemId)?.sourceId
        LauncherContinuationKind.EPISODE ->
            seriesDao.getEpisodeById(item.targetItemId)?.let { seriesDao.getSeriesById(it.seriesId)?.sourceId }
        LauncherContinuationKind.LIVE -> channelDao.getById(item.sourceItemId)?.sourceId
    }

    private suspend fun buildHeroItems(
        continuationItems: List<LauncherContinuationItem>,
        liveChannels: List<ChannelWithWatchedAt>,
        config: HomeConfig,
    ): List<HeroItem> {
        data class Candidate(val engagedAt: Long, val resolve: suspend () -> HeroItem?)

        val candidates = mutableListOf<Candidate>()

        continuationItems.forEach { item ->
            when (item.kind) {
                LauncherContinuationKind.MOVIE -> if (config.heroIncludeMovies) {
                    candidates += Candidate(item.lastEngagementAt) {
                        val movie = movieDao.getById(item.sourceItemId) ?: return@Candidate null
                        HeroItem.MovieHero(movie, item)
                    }
                }
                LauncherContinuationKind.EPISODE -> if (config.heroIncludeSeries) {
                    candidates += Candidate(item.lastEngagementAt) {
                        val episode = seriesDao.getEpisodeById(item.targetItemId) ?: return@Candidate null
                        val series = seriesDao.getSeriesById(episode.seriesId) ?: return@Candidate null
                        HeroItem.SeriesHero(series, episode, item)
                    }
                }
                LauncherContinuationKind.LIVE -> Unit
            }
        }

        if (config.heroIncludeLive) {
            liveChannels.forEach { watched ->
                candidates += Candidate(watched.watchedAt) {
                    HeroItem.LiveHero(watched.channel, watched.watchedAt)
                }
            }
        }

        val result = mutableListOf<HeroItem>()
        for (candidate in candidates.sortedByDescending { it.engagedAt }) {
            if (result.size >= 10) break
            candidate.resolve()?.let { result += it }
        }
        return result
    }

    private fun homeHeroKey(item: HeroItem): String = when (item) {
        is HeroItem.MovieHero -> "movie:${item.movie.id}"
        is HeroItem.SeriesHero -> "episode:${item.episode.id}"
        is HeroItem.LiveHero -> "live:${item.channel.id}"
        is HeroItem.TrailerHero -> "trailer:${if (item.type == MediaType.MOVIE) "movie" else "series"}:${item.itemId}"
    }

    private suspend fun recentlyWatchedLive(
        profileId: Long,
        activeIds: Set<Long>,
        filtering: Boolean,
        limit: Int,
    ): List<ChannelWithWatchedAt> =
        if (filtering) {
            channelDao.recentlyWatchedWithTimestampFiltered(profileId, activeIds.toList(), limit).first()
        } else {
            channelDao.recentlyWatchedWithTimestamp(profileId, limit).first()
        }

    private suspend fun buildLiveGuide(
        profileId: Long,
        activeIds: Set<Long>,
        candidates: List<ChannelEntity>,
    ): GuideSliceState = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val windowStart = floorToHalfHour(now)
        val windowEnd = windowStart + SLICE_WINDOW_MS
        val channels = candidates
        if (channels.isEmpty()) return@withContext GuideSliceState(now = now, windowStart = windowStart, windowEnd = windowEnd)

        val epgIds = epgSourceStore.getAll().map { it.id }
        val sourceIds = (activeIds.toList() + epgIds).distinct()
        val customizations = customize.observe(profileId, tv.own.owntv.core.model.MediaType.LIVE).first()
        val programmes = linkedMapOf<Long, List<EpgProgrammeEntity>>()
        // Channels with a guide shift query a moved window and get moved rows back, so the rail's
        // progress bars line up with what's actually on. Grouped, so no shift = one query as before.
        val globalShift = settings.epgOffsetMinutes.first()
        val channelKeys = channels.mapNotNull { channel ->
            val key = customizations.epgMatches[CustomizeKeys.channel(channel)] ?: channel.epgChannelId
            key?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() }
                ?.let { Triple(channel.id, it, tv.own.owntv.core.epg.EpgShift.minutesFor(customizations, channel, globalShift)) }
        }
        val collected = HashMap<Long, List<EpgProgrammeEntity>>()
        for ((shift, group) in channelKeys.groupBy { it.third }) {
            val from = tv.own.owntv.core.epg.EpgShift.toStored(windowStart, shift)
            val to = tv.own.owntv.core.epg.EpgShift.toStored(windowEnd, shift)
            val rowsByKey = group
                .map { it.second }
                .distinct()
                .chunked(400)
                .flatMap { epgKeys -> epgDao.programmeSummariesForChannels(sourceIds, epgKeys, from, to) }
                .groupBy { it.epgChannelId }
            for ((channelId, epgKey, _) in group) {
                rowsByKey[epgKey]?.takeIf { it.isNotEmpty() }
                    ?.let { collected[channelId] = tv.own.owntv.core.epg.EpgShift.apply(it, shift) }
            }
        }
        // Back into channel order — the rail renders straight off this map's iteration order.
        for (channel in channels) collected[channel.id]?.let { programmes[channel.id] = it }

        GuideSliceState(
            channels = channels,
            programmes = programmes,
            windowStart = windowStart,
            windowEnd = windowEnd,
            now = now,
        )
    }

    private fun floorToHalfHour(ms: Long): Long {
        val halfHourMs = 30 * 60_000L
        return ms / halfHourMs * halfHourMs
    }

    private suspend fun currentProfileId(): Long? {
        return profileDao.existingProfileIdOrNull(settings.activeProfileId.first())
    }

}

/**
 * PERF-009: Home asks the provider for a title's info until it gets an answer, then not again this session.
 *
 * Dwelling on a Home card looked the title's trailer up, and when the stored provider info had no trailer —
 * a thin answer the repository deliberately does not cache, or a title whose provider simply has none — it
 * went to the provider again, on every dwell, for as long as the user browsed. The first dwell still asks
 * (that is how a trailer preview appears at all); once the provider has answered, later dwells use what is
 * stored. A lookup that failed or was cancelled is not an answer (Phase 9B): the next dwell asks again.
 * Two dwells never ask at the same time.
 */
internal class HomeProviderLookups {
    private val answered = HashSet<String>()
    private val inFlight = HashSet<String>()

    /** True when [key] may be looked up now: not answered yet this session and not already being looked up. */
    @Synchronized
    fun begin(key: String): Boolean = key !in answered && inFlight.add(key)

    /** The lookup [begin] allowed has ended; with [gotAnswer] false (failed or cancelled) a later dwell may retry. */
    @Synchronized
    fun finish(key: String, gotAnswer: Boolean) {
        inFlight.remove(key)
        if (gotAnswer) answered.add(key)
    }

    /** Trailer Stage 1: whether the provider has already answered for [key] this session. */
    @Synchronized
    fun isAnswered(key: String): Boolean = key in answered
}

/** PERF-008: where the hero stands after a reload. */
internal object HomeHeroIndex {
    /** The index of the card that was showing ([previousKey]) in [keys], or 0 when it is gone. */
    fun keep(previousKey: String?, keys: List<String>): Int =
        previousKey?.let { keys.indexOf(it) }?.takeIf { it >= 0 } ?: 0
}
