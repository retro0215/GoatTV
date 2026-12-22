package tv.own.owntv.core.profiles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.PagingSource
import androidx.paging.PagingState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.player.DeviceVideoCapabilities
import tv.own.owntv.core.player.DeviceVideoCaps
import tv.own.owntv.core.player.ExternalPlayerLauncher
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.core.database.dao.GuideChannelCandidate
import tv.own.owntv.features.epg.EpgViewModel
import tv.own.owntv.features.favorites.FavoritesViewModel
import tv.own.owntv.features.live.LiveViewModel
import tv.own.owntv.features.movies.MovieViewModel
import tv.own.owntv.features.search.SearchViewModel
import tv.own.owntv.features.series.SeriesViewModel
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.EnginePreference
import tv.own.owntv.player.LivePreviewEngine
import tv.own.owntv.player.OwnTVPlayer

/**
 * Phase 10N: the real Live TV, Movies, Series, Search and Favorites view models on one simulated clock, with stand-in
 * databases and players. Each profile's playlists arrive only when a test says so ([answer]), so "still loading",
 * "failed" and "late" are exact moments. Synthetic data only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ProfileTransitionFixture {

    protected val news = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "News", remoteId = "n")
    protected val adultLive = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "XXX Adults", remoteId = "x")
    protected val drama = CategoryEntity(id = 10, sourceId = 1, mediaType = MediaType.MOVIE, name = "Drama", remoteId = "d")
    protected val adultMovies = CategoryEntity(id = 11, sourceId = 1, mediaType = MediaType.MOVIE, name = "XXX Adults", remoteId = "xm")
    protected val cartoons = CategoryEntity(id = 20, sourceId = 1, mediaType = MediaType.SERIES, name = "Cartoons", remoteId = "c")
    protected val adultSeries = CategoryEntity(id = 21, sourceId = 1, mediaType = MediaType.SERIES, name = "XXX Adults", remoteId = "xs")

    protected val bbc = ChannelEntity(id = 1, sourceId = 1, categoryId = 1, name = "BBC", streamUrl = "http://x.invalid/1.ts", remoteId = "1")
    protected val adultCh = bbc.copy(id = 2, categoryId = 2, name = "Adult channel", streamUrl = "http://x.invalid/2.ts", remoteId = "2")
    protected val foreignCh = bbc.copy(id = 3, sourceId = 7, name = "Other playlist", streamUrl = "http://x.invalid/3.ts", remoteId = "3")
    protected val film = MovieEntity(id = 1, sourceId = 1, categoryId = 10, name = "Film", streamUrl = "http://x.invalid/m1", remoteId = "1")
    protected val adultFilm = film.copy(id = 2, categoryId = 11, name = "Adult film", streamUrl = "http://x.invalid/m2", remoteId = "2")
    protected val cartoon = SeriesEntity(id = 1, sourceId = 1, categoryId = 20, name = "Cartoon", remoteId = "1")
    protected val adultShow = cartoon.copy(id = 2, categoryId = 21, name = "Adult show", remoteId = "2")
    protected fun episode(show: SeriesEntity, id: Long) = EpisodeEntity(
        id = id, seriesId = show.id, seasonNumber = 1, episodeNumber = id.toInt(), name = "E$id", streamUrl = "http://x.invalid/e$id", remoteId = "e$id",
    )

    protected val dispatcher = StandardTestDispatcher()
    protected val scope = TestScope(dispatcher)
    protected val background = CoroutineScope(SupervisorJob() + dispatcher)
    private val viewModels = mutableListOf<ViewModel>()
    private val gates = mutableListOf<CompletableDeferred<Unit>>()
    protected fun <T : ViewModel> T.kept(): T = also { viewModels += it; settle() }
    protected fun settle() = scope.runCurrent()
    protected fun elapse(ms: Long) { scope.advanceTimeBy(ms + 1); settle() }
    protected fun gate() = CompletableDeferred<Unit>().also { gates += it }

    // ---- profiles, their playlists and their own rules ----

    protected val activeProfile = MutableStateFlow(PARENT)
    protected val profiles = mutableSetOf(PARENT, KIDS, KIDS_2)
    protected var sourceType = SourceType.XTREAM
    protected val customizations = MutableStateFlow<Map<Pair<Long, MediaType>, SectionCustomizations>>(emptyMap())
    private val playlists = mutableMapOf<Long, MutableSharedFlow<Result<List<SourceEntity>>>>()
    private fun playlistsOf(profile: Long) = playlists.getOrPut(profile) { MutableSharedFlow(replay = 1, extraBufferCapacity = 8) }
    protected fun source(id: Long = 1) = SourceEntity(id = id, name = "P$id", type = sourceType, url = "http://panel.invalid")

    /** [profile]'s playlists have loaded. */
    protected fun answer(profile: Long) { playlistsOf(profile).tryEmit(Result.success(listOf(source()))); settle() }
    /** [profile]'s playlists ([ids], not only playlist 1) have loaded. */
    protected fun answerPlaylists(profile: Long, vararg ids: Long) { playlistsOf(profile).tryEmit(Result.success(ids.map { source(it) })); settle() }
    /** Playlists load again for view models made from now on. */
    protected fun forgetAnswers() = playlists.clear()
    protected fun fail(profile: Long) { playlistsOf(profile).tryEmit(Result.failure(java.io.IOException("unreadable"))); settle() }

    /** The app's own: told of a change by the write ([SettingsRepository.setActiveProfile]) or, as here, by what is stored. */
    protected val transitions = ProfileTransitions()

    protected open fun switchTo(profile: Long) { activeProfile.value = profile; settle() }

    protected val settings = mockk<SettingsRepository>(relaxed = true)
    protected val channelDao = mockk<ChannelDao>(relaxed = true)
    protected val movieDao = mockk<MovieDao>(relaxed = true)
    protected val seriesDao = mockk<SeriesDao>(relaxed = true)
    protected val categoryDao = mockk<CategoryDao>(relaxed = true)
    protected val profileDao = mockk<ProfileDao>(relaxed = true)
    protected val sourceDao = mockk<SourceDao>(relaxed = true)
    protected val progressDao = mockk<ProgressDao>(relaxed = true)
    protected val customize = mockk<CustomizationStore>(relaxed = true)
    protected val player = mockk<OwnTVPlayer>(relaxed = true)
    protected val engine = mockk<LivePreviewEngine>(relaxed = true)
    protected val portal = mockk<StreamUrlResolver>(relaxed = true)
    protected val liveHistory = mockk<tv.own.owntv.core.database.dao.HistoryDao>(relaxed = true)
    protected val enginePins = mockk<tv.own.owntv.core.player.ForceMpvStore>(relaxed = true)
    protected val seriesRepository = mockk<tv.own.owntv.core.repository.SeriesRepository>(relaxed = true)
    protected val versions = mockk<tv.own.owntv.core.catalog.versions.VersionRepository>(relaxed = true)
    protected val subtitles = mockk<tv.own.owntv.core.subtitles.SubtitleController>(relaxed = true)
    protected val metadata = mockk<tv.own.owntv.core.metadata.MetadataRepository>(relaxed = true)
    protected val external = mockk<ExternalPlayerLauncher>(relaxed = true)

    /** Every stream handed to a player, in order, as "engine url". */
    protected val started = mutableListOf<String>()

    @Before fun setUpFixture() {
        Dispatchers.setMain(dispatcher)
        transitions.watch(activeProfile, background)
        every { settings.activeProfileId } returns activeProfile
        every { settings.defaultSourceId } returns flowOf(-1L)
        every { settings.liveEnginePreference } returns flowOf(EnginePreference.EXO_FIRST)
        every { settings.vodEnginePreference } returns flowOf(EnginePreference.MPV_FIRST)
        every { settings.resumeMode } returns flowOf(SettingsRepository.ResumeMode.AUTO)
        every { settings.sortLive } returns flowOf(SettingsRepository.SortMode.ALPHA)
        every { settings.sortMovies } returns flowOf(SettingsRepository.SortMode.ALPHA)
        every { settings.sortSeries } returns flowOf(SettingsRepository.SortMode.ALPHA)
        // Default sort: the browse screens read the saved choice (an A–Z choice here, so no dated-title lookup runs).
        every { settings.savedSortMovies } returns flowOf(SettingsRepository.SortMode.ALPHA)
        every { settings.savedSortSeries } returns flowOf(SettingsRepository.SortMode.ALPHA)
        every { settings.rememberCategoryLive } returns flowOf(false)
        every { settings.rememberCategoryMovies } returns flowOf(false)
        every { settings.rememberCategorySeries } returns flowOf(false)
        every { settings.rememberLastLive } returns flowOf(false)
        every { settings.externalPlayerMovies } returns flowOf(false)
        every { settings.externalPlayerSeries } returns flowOf(false)
        every { settings.recentSearches(any()) } returns flowOf(emptyList())

        fun profile(id: Long) = if (id in profiles) ProfileEntity(id = id, name = "P$id", avatarColor = 0, isKids = id != PARENT) else null
        every { profileDao.observeById(any()) } answers { flowOf(profile(firstArg())) }
        coEvery { profileDao.getById(any()) } answers { profile(firstArg()) }
        coEvery { profileDao.getAllOnce() } answers { profiles.sorted().mapNotNull(::profile) }
        every { sourceDao.observeForProfile(any()) } answers { playlistsOf(firstArg()).map { it.getOrThrow() } }
        coEvery { sourceDao.sourceIdsForProfile(any()) } returns listOf(1L)
        coEvery { sourceDao.getById(any()) } answers { source(firstArg()) }
        every { customize.observe(any(), any()) } answers {
            val key = firstArg<Long>() to secondArg<MediaType>()
            customizations.map { it[key] ?: SectionCustomizations() }
        }
        every { categoryDao.observe(any(), any()) } answers {
            flowOf(
                when (secondArg<MediaType>()) {
                    MediaType.LIVE -> listOf(news, adultLive)
                    MediaType.MOVIE -> listOf(drama, adultMovies)
                    else -> listOf(cartoons, adultSeries)
                },
            )
        }
        val categories = listOf(news, adultLive, drama, adultMovies, cartoons, adultSeries).associateBy { it.id }
        coEvery { categoryDao.getById(any()) } answers { categories[firstArg()] }

        val channels = listOf(bbc, adultCh, foreignCh)
        val films = listOf(film, adultFilm)
        val shows = listOf(cartoon, adultShow)
        coEvery { channelDao.getById(any()) } answers { channels.firstOrNull { it.id == firstArg<Long>() } }
        coEvery { movieDao.getById(any()) } answers { films.firstOrNull { it.id == firstArg<Long>() } }
        coEvery { seriesDao.getSeriesById(any()) } answers { shows.firstOrNull { it.id == firstArg<Long>() } }
        every { channelDao.observeCatchupCount(any()) } returns flowOf(0)
        every { seriesDao.episodesBySeries(any()) } returns flowOf(emptyList())
        every { channelDao.pagingAll(any()) } answers { page(channels, firstArg()) { it.sourceId } }
        every { movieDao.pagingAll(any()) } answers { page(films, firstArg()) { it.sourceId } }
        every { seriesDao.pagingAll(any()) } answers { page(shows, firstArg()) { it.sourceId } }
        // Favorites, history and progress: each profile has the family's items plus, for the parent, the adult ones.
        fun <T> own(profile: Long, items: List<T>) = if (profile == PARENT) items else items.take(1)
        every { channelDao.recentlyWatched(any(), any()) } answers { flowOf(own(firstArg(), listOf(bbc, adultCh))) }
        every { channelDao.favoritesListAlpha(any()) } answers { flowOf(listOf(bbc, adultCh)) }
        every { channelDao.favoritesForSources(any(), any()) } answers { flowOf(own(firstArg(), listOf(bbc, adultCh))) }
        every { movieDao.favoritesForSources(any(), any()) } answers { flowOf(own(firstArg(), films)) }
        every { seriesDao.favoritesForSources(any(), any()) } answers { flowOf(own(firstArg(), shows)) }

        every { engine.play(any<String>(), any(), any(), any(), any(), any(), any()) } answers { started += "exo ${firstArg<String>()}" }
        every { engine.currentUrl } returns null
        every { engine.state } returns MutableStateFlow(LivePreviewEngine.State.IDLE)
        every { engine.noVideoDetected } returns MutableStateFlow(false)
        every { engine.slideshowDetected } returns MutableStateFlow(false)
        every { engine.segmentsRefused } returns MutableStateFlow(false)
        every { engine.audioUnsupported } returns MutableStateFlow(false)
        every { engine.providerBackOff } returns MutableStateFlow(null)
        every { engine.activePrerollSecs } returns 0
        every { player.buffering } returns MutableStateFlow(false)
        every { player.mediaStarted } returns MutableStateFlow(false) // 4.6.5 Fix A: mpv open evidence
        every { player.diagnoseOpenFailure() } returns "kind=NO_RESPONSE"
        every { player.isPlaying } returns MutableStateFlow(false)
        every { player.queueEnded } returns MutableSharedFlow()
        every { player.queueItemChanged } returns MutableSharedFlow()
        every { player.hasActiveStream } returns false
        every { player.position } returns MutableStateFlow(0L)
        every { player.error } returns MutableStateFlow(null)
        every { player.beginPendingStart() } returns 1
        every { player.isPendingStartCurrent(any()) } returns true
        every {
            player.play(
                any<String>(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } answers { started += "mpv ${firstArg<String>()}" }
        every { player.playEpisodes(any(), any(), any(), any()) } answers {
            started += "queue ${firstArg<List<tv.own.owntv.player.PlaylistItem>>()[secondArg()].url}"
        }
        every { external.launch(any(), any(), any(), any(), any()) } answers { started += "external ${firstArg<String>()}"; true }
        coEvery { portal.resolve(any(), any(), any(), any()) } coAnswers { secondArg() }
        every { portal.needsResolve(any()) } answers { firstArg<SourceEntity?>()?.type == SourceType.STALKER }
    }

    @After fun tearDownFixture() {
        gates.forEach { it.complete(Unit) }
        background.cancel()
        val jobs = viewModels.map { it.viewModelScope.coroutineContext.job } + background.coroutineContext.job
        jobs.forEach { it.cancel() }
        // Some work is on real background threads and ends on Main: Main is given back only once all of it has ended.
        settleUntil("every job to end") { jobs.all { it.isCompleted } }
        Dispatchers.resetMain()
    }

    // ---- what a screen shows ----

    /** Keeps [flow] collected, as a screen showing it does. */
    protected fun <T> watch(flow: Flow<T>) { background.launch { flow.collect {} }; settle() }

    /** The rows a list screen shows. */
    protected inner class Rows<T : Any>(pages: Flow<PagingData<T>>) {
        private val presenter = object : PagingDataPresenter<T>(dispatcher) {
            override suspend fun presentPagingDataEvent(event: PagingDataEvent<T>) = Unit
        }
        val items: List<T> get() = presenter.snapshot().items

        init {
            background.launch { pages.collectLatest { presenter.collectFrom(it) } }
            elapse(SEARCH_DEBOUNCE)
        }
    }

    protected fun <T : Any> page(all: List<T>, sourceIds: List<Long>, sourceId: (T) -> Long) = object : PagingSource<Int, T>() {
        override fun getRefreshKey(state: PagingState<Int, T>): Int? = null
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> =
            LoadResult.Page(all.filter { sourceId(it) in sourceIds }, null, null)
    }

    // ---- the view models ----

    protected open fun liveVm(): LiveViewModel = LiveViewModel(
        appContext = mockk(relaxed = true), channelDao = channelDao, categoryDao = categoryDao, favoriteDao = mockk(relaxed = true),
        historyDao = liveHistory, profileDao = profileDao, sourceDao = sourceDao, settings = settings,
        xtreamClient = mockk(relaxed = true), customize = customize, launcherIntegrationRepository = mockk(relaxed = true),
        epgDao = mockk(relaxed = true), epgSourceStore = mockk(relaxed = true), player = player, previewEngine = engine,
        forceMpvStore = enginePins, contentOrderDao = mockk(relaxed = true), customCategoryDao = mockk(relaxed = true),
        streamUrlResolver = portal, epgRepository = mockk(relaxed = true), externalPlayerLauncher = external,
        transitions = transitions,
    ).kept()

    private val caps = mockk<DeviceVideoCapabilities> { every { caps } returns DeviceVideoCaps.UNKNOWN }

    protected open fun movieVm(): MovieViewModel = MovieViewModel(
        movieDao = movieDao, categoryDao = categoryDao, favoriteDao = mockk(relaxed = true), historyDao = mockk(relaxed = true),
        progressDao = progressDao, profileDao = profileDao, sourceDao = sourceDao, settings = settings, customize = customize,
        player = player, downloadManager = mockk(relaxed = true), launcherIntegrationRepository = mockk(relaxed = true),
        contentOrderDao = mockk(relaxed = true), customCategoryDao = mockk(relaxed = true), metadata = metadata,
        movieRepository = mockk(relaxed = true), externalPlayerLauncher = external, streamUrlResolver = portal,
        subtitleController = subtitles, versionRepository = versions, deviceVideo = caps,
        transitions = transitions,
    ).kept()

    protected open fun seriesVm(): SeriesViewModel = SeriesViewModel(
        seriesDao = seriesDao, categoryDao = categoryDao, favoriteDao = mockk(relaxed = true), historyDao = mockk(relaxed = true),
        progressDao = progressDao, profileDao = profileDao, sourceDao = sourceDao, seriesRepository = seriesRepository,
        settings = settings, customize = customize, player = player, downloadManager = mockk(relaxed = true),
        launcherIntegrationRepository = mockk(relaxed = true), contentOrderDao = mockk(relaxed = true),
        customCategoryDao = mockk(relaxed = true), seriesSortOrderDao = mockk(relaxed = true), metadata = metadata,
        externalPlayerLauncher = external, streamUrlResolver = portal, subtitleController = subtitles,
        versionRepository = versions, deviceVideo = caps,
        transitions = transitions,
    ).kept()

    protected open fun searchVm(): SearchViewModel = SearchViewModel(
        channelDao = channelDao, categoryDao = categoryDao, movieDao = movieDao, seriesDao = seriesDao,
        historyDao = mockk(relaxed = true), profileDao = profileDao, sourceDao = sourceDao, settings = settings,
        customize = customize, favoriteDao = mockk(relaxed = true), player = player,
        externalPlayerLauncher = external, streamUrlResolver = portal,
    ).also { it.workDispatcher = dispatcher }.kept()

    protected val epgDao = mockk<tv.own.owntv.core.database.dao.EpgDao>(relaxed = true)
    protected val customMembers = mockk<tv.own.owntv.core.database.dao.CustomCategoryDao>(relaxed = true)
    protected val contentOrder = mockk<tv.own.owntv.core.database.dao.ContentOrderDao>(relaxed = true)

    /** Phase 10O: whether bulk guide writes are idle (the Guide observes its programme count only then). */
    protected val guideWritesIdle = MutableStateFlow(true)
    protected val epgRepository = mockk<tv.own.owntv.core.repository.EpgRepository>(relaxed = true) {
        every { guideWritesIdle } returns this@ProfileTransitionFixture.guideWritesIdle
    }

    protected open fun epgVm(): EpgViewModel {
        every { settings.sortGuide } returns flowOf(SettingsRepository.GuideSort.LIVE_TV)
        every { settings.epgOffsetMinutes } returns flowOf(0)
        every { settings.catchupPlayer } returns flowOf(SettingsRepository.CatchupPlayer.INTERNAL)
        coEvery { epgDao.guideKeys(any()) } returns listOf("g")
        coEvery { channelDao.guideCandidates(any(), any()) } returns listOf(bbc, adultCh).map { GuideChannelCandidate(it.id, "g") }
        coEvery { channelDao.byIds(any()) } answers { listOf(bbc, adultCh).filter { it.id in firstArg<List<Long>>() } }
        val playlistsOfProfile = mockk<tv.own.owntv.core.repository.SourceRepository> { every { observeSources(any()) } answers { flowOf(listOf(source())) } }
        val epgSources = mockk<tv.own.owntv.core.epg.EpgSourceStore>(relaxed = true)
        every { epgSources.sources } returns flowOf(emptyList())
        coEvery { epgSources.getAll() } returns emptyList()
        val activity = mockk<tv.own.owntv.core.sync.EpgActivityTracker> { every { active } returns MutableStateFlow(emptyMap()) }
        val favorites = mockk<tv.own.owntv.core.database.dao.FavoriteDao> { every { observeFavoriteIds(any(), any()) } returns flowOf(emptyList()) }
        return EpgViewModel(
            settings = settings, sourceRepository = playlistsOfProfile, channelDao = channelDao, epgDao = epgDao,
            profileDao = profileDao, epgRepository = epgRepository, epgSourceStore = epgSources,
            connectivity = mockk(relaxed = true), customize = customize, sourceDao = sourceDao, xtream = mockk(relaxed = true),
            favoriteDao = favorites, categoryDao = categoryDao, streamUrlResolver = portal, externalPlayerLauncher = external,
            customCategoryDao = customMembers, epgActivity = activity, historyDao = mockk(relaxed = true),
            transitions = transitions,
        ).kept()
    }

    protected open fun favoritesVm(): FavoritesViewModel = FavoritesViewModel(
        settings = settings, sourceDao = sourceDao, channelDao = channelDao, movieDao = movieDao, seriesDao = seriesDao,
        categoryDao = categoryDao, favoriteDao = mockk(relaxed = true), profileDao = profileDao, customize = customize,
    ).also { it.workDispatcher = dispatcher }.kept()

    /** Waits for work on a real background thread: until [done], at most ten seconds. */
    protected fun settleUntil(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (true) {
            settle()
            if (done()) return
            check(System.nanoTime() < end) { "timed out: $what" }
            Thread.yield()
        }
    }

    /**
     * [hold] puts the pause it is given into one read; [begin] starts the work; [result] is what came of it. After a
     * change, "nothing" counts only once every job [begin] started has ended: some finish on real background threads.
     */
    protected fun <T> late(expected: T, nothing: T, hold: (suspend () -> Unit) -> Unit, begin: () -> Unit, result: () -> T) {
        for (switched in listOf(false, true)) {
            answer(PARENT); answer(KIDS)
            switchTo(KIDS); switchTo(PARENT) // nothing is left from the pass before
            started.clear()
            val slow = gate()
            var held = false
            hold { held = true; withContext(NonCancellable) { slow.await() } }
            val before = allJobs()
            begin()
            settleUntil("the held read") { held }
            val begun = allJobs() - before
            assertTrue("a job is waiting", begun.any { it.isActive })
            assertEquals("not yet", nothing, result())
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            slow.complete(Unit)
            if (switched) settleUntil("everything begun to end") { begun.all { it.isCompleted } }
            else settleUntil("the result") { result() == expected }
            assertEquals("switched=$switched", if (switched) nothing else expected, result())
        }
    }

    /** Every job begun by the view models and by the test itself. */
    protected fun allJobs(): Set<Job> =
        (viewModels.map { it.viewModelScope.coroutineContext.job } + background.coroutineContext.job).flatMap { it.children }.toSet()

    /**
     * The one job [start] begins in [vm]: once it is completed, whatever it was going to do is done.
     * [start] must only begin the job (not settle it): a job that can run to its end inside [start] is gone from
     * the view model's children before it can be found. To wait for such a change, use [settleUntil] on its result.
     */
    protected fun startedBy(vm: ViewModel, start: () -> Unit): Job {
        val job = vm.viewModelScope.coroutineContext.job
        val before = job.children.toSet()
        start()
        val begun = job.children.toSet() - before
        check(begun.size == 1) {
            if (begun.isEmpty()) "start() began no job that is still running: it never began one, or it already ended inside start()"
            else "start() began ${begun.size} jobs, expected one"
        }
        return begun.single()
    }

    protected companion object {
        const val PARENT = 1L
        const val KIDS = 2L
        const val KIDS_2 = 3L
        const val SEARCH_DEBOUNCE = 300L
    }
}
