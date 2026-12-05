package tv.own.owntv.core.content

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.player.DeviceVideoCapabilities
import tv.own.owntv.core.player.DeviceVideoCaps
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.features.home.HomeContentRulesReader
import tv.own.owntv.features.movies.MovieViewModel
import tv.own.owntv.features.series.SeriesViewModel
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.EnginePreference
import tv.own.owntv.player.OwnTVPlayer
import java.io.File

/**
 * BUG-047 (Phase 10B): Movies and Series playback fails closed when the active profile or its rules cannot be
 * resolved, and applies the profile's own Kids, hidden-title, hidden-category and playlist rules on every start —
 * the same rules Home uses, re-read at the press, and re-checked after the portal link lookup so a profile switch
 * during initialization starts nothing. Nothing is deleted. Synthetic data only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VodPlaybackAccessTest {

    private val drama = CategoryEntity(id = 10, sourceId = 1, mediaType = MediaType.MOVIE, name = "Drama")
    private val adult = CategoryEntity(id = 11, sourceId = 1, mediaType = MediaType.MOVIE, name = "XXX Adults")
    private val kidsSeriesCat = CategoryEntity(id = 20, sourceId = 1, mediaType = MediaType.SERIES, name = "Cartoons")
    private val adultSeriesCat = CategoryEntity(id = 21, sourceId = 1, mediaType = MediaType.SERIES, name = "Adult 18+")

    private val film = MovieEntity(id = 1, sourceId = 1, categoryId = 10, name = "Film", streamUrl = "u1", remoteId = "r1")
    private val adultFilm = film.copy(id = 2, categoryId = 11, name = "Late film", remoteId = "r2")
    private val unknownCatFilm = film.copy(id = 3, categoryId = 999, name = "Unsorted", remoteId = "r3")
    private val otherPlaylistFilm = film.copy(id = 4, sourceId = 7, name = "Other playlist", remoteId = "r4")
    private val noCatFilm = film.copy(id = 5, categoryId = null, name = "No category", remoteId = "r5")
    private val cartoon = SeriesEntity(id = 30, sourceId = 1, categoryId = 20, name = "Cartoon", remoteId = "s30")
    private val adultShow = SeriesEntity(id = 31, sourceId = 1, categoryId = 21, name = "Adult show", remoteId = "s31")

    private var kids = false
    private val activeProfile = MutableStateFlow(1L)
    private var movieCust = SectionCustomizations()
    private var failRules = false

    private val settings = mockk<SettingsRepository>(relaxed = true)
    private val profileDao = mockk<ProfileDao>(relaxed = true)
    private val sourceDao = mockk<SourceDao>(relaxed = true)
    private val categoryDao = mockk<CategoryDao>(relaxed = true)
    private val customize = mockk<CustomizationStore>(relaxed = true)

    @Before fun setUpData() {
        every { settings.activeProfileId } returns activeProfile
        coEvery { profileDao.getById(any()) } answers {
            val id = firstArg<Long>()
            if (id in setOf(1L, 2L)) ProfileEntity(id = id, name = "P$id", avatarColor = 0, isKids = kids && id == 1L) else null
        }
        coEvery { profileDao.getAllOnce() } returns emptyList() // no fallback profile to resolve to
        coEvery { sourceDao.sourceIdsForProfile(any()) } returns listOf(1L)
        every { categoryDao.observe(any(), MediaType.MOVIE) } returns flowOf(listOf(drama, adult))
        every { categoryDao.observe(any(), MediaType.SERIES) } returns flowOf(listOf(kidsSeriesCat, adultSeriesCat))
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(emptyList())
        every { customize.observe(any(), MediaType.MOVIE) } answers {
            if (failRules) flow { throw java.io.IOException("unreadable") } else flowOf(movieCust)
        }
        every { customize.observe(any(), MediaType.SERIES) } returns flowOf(SectionCustomizations())
        every { customize.observe(any(), MediaType.LIVE) } returns flowOf(SectionCustomizations())
    }

    private fun access() = VodPlaybackAccess(settings, profileDao, sourceDao, HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao))

    private fun movie(m: MovieEntity) = runBlocking { access().authorizeMovie(m) }
    private fun show(s: SeriesEntity) = runBlocking { access().authorizeSeries(s) }

    @Test fun `an unrestricted profile plays what it may see, adult categories included`() {
        assertEquals(1L, movie(film))
        assertEquals(1L, movie(adultFilm))
        assertEquals(1L, movie(noCatFilm))
        assertEquals(1L, show(adultShow))
    }

    @Test fun `no resolvable profile fails closed - the original defect played anything`() {
        activeProfile.value = -1L
        assertNull(movie(film))
        assertNull(show(cartoon))
        activeProfile.value = 99L // a deleted profile, and no other profile to fall back to
        assertNull(movie(film))
        activeProfile.value = 1L
        assertNull("no row (deleted since the press)", runBlocking { access().authorizeMovie(null) })
    }

    @Test fun `rules that cannot be read fail closed`() {
        failRules = true
        assertNull(movie(film))
    }

    @Test fun `Kids profiles are refused adult and unclassifiable categories`() {
        kids = true
        assertEquals(1L, movie(film))
        assertNull(movie(adultFilm))
        assertNull(movie(unknownCatFilm))
        assertEquals(1L, show(cartoon))
        assertNull(show(adultShow))
    }

    @Test fun `hidden titles and hidden categories are refused`() {
        movieCust = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.movie(film) to "Film"))
        assertNull(movie(film))
        movieCust = SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(drama)))
        assertNull(movie(film))
        assertEquals(1L, movie(adultFilm))
    }

    @Test fun `a title from a playlist the profile does not own is refused`() {
        assertNull(movie(otherPlaylistFilm))
    }

    @Test fun `a profile switch is detected after asynchronous work`() = runBlocking {
        val a = access()
        assertTrue(a.stillActive(1L))
        activeProfile.value = 2L
        assertFalse(a.stillActive(1L))
    }

    @Test fun `nothing is deleted - access is read-only`() {
        movie(adultFilm); show(adultShow)
        val src = (File("src/main/java/tv/own/owntv/core/content/VodPlaybackAccess.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/core/content/VodPlaybackAccess.kt")).readText()
        assertFalse(Regex("""\.(delete|remove|clear)\w*\(""").containsMatchIn(src))
    }

    // ---- the view models: every movie and episode start goes through the check ----

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val player = mockk<OwnTVPlayer>(relaxed = true)
    private val movieDao = mockk<MovieDao>(relaxed = true)
    private val seriesDao = mockk<SeriesDao>(relaxed = true)
    private val resolver = mockk<StreamUrlResolver>(relaxed = true)
    private val deviceVideo = mockk<DeviceVideoCapabilities> { every { caps } returns DeviceVideoCaps.UNKNOWN }

    @Before fun setUpVm() {
        Dispatchers.setMain(dispatcher)
        every { settings.defaultSourceId } returns flowOf(-1L)
        every { settings.vodEnginePreference } returns flowOf(EnginePreference.MPV_FIRST)
        // Read before a start from Search or a saved position. Without it that start threw before reaching the access
        // check: its refusal was never tested, and the error was reported against a later coroutine test.
        every { settings.resumeMode } returns flowOf(SettingsRepository.ResumeMode.AUTO)
        every { settings.rememberCategoryMovies } returns flowOf(false)
        every { settings.rememberCategorySeries } returns flowOf(false)
        every { settings.externalPlayerMovies } returns flowOf(false)
        every { settings.externalPlayerSeries } returns flowOf(false)
        every { sourceDao.observeForProfile(any()) } returns flowOf(emptyList())
        every { player.isPlaying } returns MutableStateFlow(false)
        every { player.queueEnded } returns kotlinx.coroutines.flow.MutableSharedFlow()
        every { player.queueItemChanged } returns kotlinx.coroutines.flow.MutableSharedFlow()
        listOf(film, adultFilm, unknownCatFilm, otherPlaylistFilm, noCatFilm).forEach { m -> coEvery { movieDao.getById(m.id) } returns m }
        coEvery { seriesDao.getSeriesById(cartoon.id) } returns cartoon
        coEvery { seriesDao.getSeriesById(adultShow.id) } returns adultShow
        coEvery { sourceDao.getById(1) } returns SourceEntity(id = 1, name = "Main", type = SourceType.XTREAM, url = "")
        every { resolver.needsResolve(any()) } answers { firstArg<SourceEntity?>()?.type == SourceType.STALKER }
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun movieVm() = MovieViewModel(
        movieDao, categoryDao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        profileDao, sourceDao, settings, customize, player, mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), resolver, mockk(relaxed = true), mockk(relaxed = true), deviceVideo,
    ).also { scope.runCurrent() }

    private fun seriesVm() = SeriesViewModel(
        seriesDao, categoryDao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), profileDao, sourceDao,
        mockk(relaxed = true), settings, customize, player, mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        resolver, mockk(relaxed = true), mockk(relaxed = true), deviceVideo,
    ).also { scope.runCurrent() }

    @Test fun `a movie plays for an authorized profile and is refused without one`() {
        val vm = movieVm()
        vm.play(film, 0); scope.runCurrent()
        assertEquals(film, vm.playingMovie.value)

        val vm2 = movieVm()
        activeProfile.value = -1L
        vm2.play(film, 0); scope.runCurrent()
        assertNull("unresolved profile: nothing starts", vm2.playingMovie.value)
    }

    @Test fun `resume, alternate versions, Search and Continue Watching all reach the same refusal`() {
        kids = true
        val vm = movieVm()
        vm.playWithSavedPosition(adultFilm); scope.runCurrent() // Search / resume
        assertNull("Search / resume is refused", vm.playingMovie.value)
        vm.playById(adultFilm.id, 60_000); scope.runCurrent()  // Continue Watching / Recently Watched / Favorites
        vm.play(unknownCatFilm, 120_000); scope.runCurrent()   // details Resume, a chosen version
        vm.playExternal(adultFilm); scope.runCurrent()         // long-press external player
        assertNull(vm.playingMovie.value)
        // The same start does play a film this profile may watch, so the refusal above came from the check.
        vm.playWithSavedPosition(film); scope.runCurrent()
        assertEquals(film, vm.playingMovie.value)
    }

    @Test fun `a profile switch during the portal link lookup starts nothing`() {
        val stalker = SourceEntity(id = 1, name = "Portal", type = SourceType.STALKER, url = "http://portal.example.invalid/c/", mac = "00:1A:79:00:00:01")
        coEvery { sourceDao.getById(1) } returns stalker
        coEvery { resolver.resolve(stalker, any(), any(), any()) } coAnswers {
            activeProfile.value = 2L // the customer switched profile while create_link ran
            "http://stream.example.invalid/movie/1.mkv"
        }
        val vm = movieVm()
        vm.play(film, 0); scope.runCurrent()
        assertNull(vm.playingMovie.value)
    }

    @Test fun `an episode queue starts only for an authorized profile and only for its own show`() {
        val ep = EpisodeEntity(id = 300, seriesId = cartoon.id, seasonNumber = 1, episodeNumber = 1, name = "E1", streamUrl = "e300", remoteId = "e300")
        val foreign = ep.copy(id = 301, seriesId = adultShow.id)
        val vm = seriesVm()
        vm.playEpisodeQueue(cartoon, listOf(ep), ep, 0); scope.runCurrent()
        io.mockk.verify(exactly = 1) { player.playEpisodes(any(), any(), any(), any()) }

        vm.playEpisodeQueue(cartoon, listOf(foreign), foreign, 0); scope.runCurrent() // a stale or mixed-up callback
        activeProfile.value = -1L
        vm.playEpisodeQueue(cartoon, listOf(ep), ep, 0); scope.runCurrent() // next episode / next season with no profile
        io.mockk.verify(exactly = 1) { player.playEpisodes(any(), any(), any(), any()) }
    }

    @Test fun `Kids are refused an adult show's episodes from every entry point`() {
        kids = true
        val ep = EpisodeEntity(id = 310, seriesId = adultShow.id, seasonNumber = 1, episodeNumber = 1, name = "E1", streamUrl = "e310", remoteId = "e310")
        coEvery { seriesDao.getEpisodeById(310) } returns ep
        coEvery { seriesDao.episodesBySeriesOnce(adultShow.id) } returns listOf(ep)
        val vm = seriesVm()
        vm.playEpisodeQueue(adultShow, listOf(ep), ep, 0); scope.runCurrent()
        vm.playEpisodeOf(adultShow, ep, 0); scope.runCurrent()
        vm.playEpisodeExternal(ep); scope.runCurrent()
        var played = true
        scope.launch { played = vm.playFromHomeAsync(adultShow.id, ep.id, 0) }
        scope.runCurrent()
        assertFalse(played)
        io.mockk.verify(exactly = 0) { player.playEpisodes(any(), any(), any(), any()) }
    }
}
