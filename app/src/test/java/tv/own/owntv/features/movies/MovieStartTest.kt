package tv.own.owntv.features.movies

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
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
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.player.DeviceVideoCapabilities
import tv.own.owntv.core.player.DeviceVideoCaps
import tv.own.owntv.core.player.ResumeStart
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.EnginePreference
import tv.own.owntv.player.OwnTVPlayer
import tv.own.owntv.player.PlaybackFailure
import java.io.File

/**
 * Phase 10C, Movies: BUG-011 (Resume setting, finished films), BUG-014 (the route a start takes), BUG-015 (a Stalker
 * movie start shows the spinner, reports a failed lookup, and never starts a title the customer left or replaced)
 * and BUG-036 (Watch Next follows Mark watched, Remove from history and Hide). Synthetic catalogue and a fake player.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MovieStartTest {

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)

    private val drama = CategoryEntity(id = 10, sourceId = 1, mediaType = MediaType.MOVIE, name = "Drama")
    private val film = MovieEntity(id = 1, sourceId = 1, categoryId = 10, name = "Film A", streamUrl = "cmd-a", remoteId = "a")
    private val other = MovieEntity(id = 2, sourceId = 1, categoryId = 10, name = "Film B", streamUrl = "cmd-b", remoteId = "b")
    private val drmFilm = film.copy(id = 3, remoteId = "c", drmConfig = "widevine|https://licence.example.invalid")

    private val mode = MutableStateFlow(SettingsRepository.ResumeMode.ASK)
    private val external = MutableStateFlow(false)
    private val settings = mockk<SettingsRepository>(relaxed = true)
    private val profileDao = mockk<ProfileDao>(relaxed = true)
    private val sourceDao = mockk<SourceDao>(relaxed = true)
    private val categoryDao = mockk<CategoryDao>(relaxed = true)
    private val customize = mockk<CustomizationStore>(relaxed = true)
    private val movieDao = mockk<MovieDao>(relaxed = true)
    private val progressDao = mockk<ProgressDao>(relaxed = true)
    private val launcher = mockk<LauncherIntegrationRepository>(relaxed = true)
    private val resolver = mockk<StreamUrlResolver>(relaxed = true)
    private val player = mockk<OwnTVPlayer>(relaxed = true)
    private val deviceVideo = mockk<DeviceVideoCapabilities> { every { caps } returns DeviceVideoCaps.UNKNOWN }

    private var source = SourceEntity(id = 1, name = "Main", type = SourceType.XTREAM, url = "")
    private val progress = mutableMapOf<Long, PlaybackProgressEntity>()
    private var pendingSeq = 0
    private val played = mutableListOf<Pair<String, Long>>()
    private val failures = mutableListOf<PlaybackFailure>()
    private var retryAction: (() -> Unit)? = null

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { settings.activeProfileId } returns flowOf(1L)
        every { settings.defaultSourceId } returns flowOf(-1L)
        every { settings.vodEnginePreference } returns flowOf(EnginePreference.MPV_FIRST)
        every { settings.rememberCategoryMovies } returns flowOf(false)
        every { settings.externalPlayerMovies } returns external
        every { settings.resumeMode } returns mode
        coEvery { profileDao.getById(1) } returns ProfileEntity(id = 1, name = "P", avatarColor = 0)
        coEvery { sourceDao.sourceIdsForProfile(any()) } returns listOf(1L)
        coEvery { sourceDao.getById(1) } answers { source }
        every { sourceDao.observeForProfile(any()) } returns flowOf(emptyList())
        every { categoryDao.observe(any(), any()) } returns flowOf(listOf(drama))
        every { customize.observe(any(), any()) } returns flowOf(SectionCustomizations())
        listOf(film, other, drmFilm).forEach { m -> coEvery { movieDao.getById(m.id) } returns m }
        coEvery { progressDao.get(1, MediaType.MOVIE, any()) } answers { progress[thirdArg()] }
        every { resolver.needsResolve(any()) } answers { firstArg<SourceEntity?>()?.type == SourceType.STALKER }
        every { player.isPlaying } returns MutableStateFlow(false)
        // The fake player's pending-start bookkeeping behaves like the real one.
        every { player.beginPendingStart() } answers { ++pendingSeq }
        every { player.isPendingStartCurrent(any()) } answers { firstArg<Int>() == pendingSeq }
        every { player.failPendingStart(any(), any(), any()) } answers {
            if (firstArg<Int>() == pendingSeq) { failures += secondArg<PlaybackFailure>(); retryAction = thirdArg() }
        }
        every { player.stop() } answers { pendingSeq++ }
        every {
            player.play(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers { pendingSeq++; played += firstArg<String>() to arg<Long>(6) }
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun vm() = MovieViewModel(
        movieDao, categoryDao, mockk(relaxed = true), mockk(relaxed = true), progressDao,
        profileDao, sourceDao, settings, customize, player, mockk(relaxed = true),
        launcher, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), resolver, mockk(relaxed = true), mockk(relaxed = true), deviceVideo,
    ).also { scope.runCurrent() }

    private fun plan(vm: MovieViewModel, m: MovieEntity): ResumeStart.Plan {
        var out: ResumeStart.Plan? = null
        scope.launch { out = vm.startPlan(m) }
        scope.runCurrent()
        return out!!
    }

    // ---- BUG-011 ----

    @Test fun `Watch follows the Resume setting and a finished film starts over`() {
        val vm = vm()
        progress[film.id] = PlaybackProgressEntity(profileId = 1, mediaType = MediaType.MOVIE, itemId = film.id, positionMs = 1_200_000, durationMs = 6_000_000)
        mode.value = SettingsRepository.ResumeMode.ASK
        assertEquals(ResumeStart.Plan.Ask(1_200_000), plan(vm, film))
        mode.value = SettingsRepository.ResumeMode.AUTO
        assertEquals(ResumeStart.Plan.Play(1_200_000), plan(vm, film))
        mode.value = SettingsRepository.ResumeMode.NEVER
        assertEquals(ResumeStart.Plan.Play(0), plan(vm, film))
        progress[film.id] = progress[film.id]!!.copy(positionMs = 5_950_000) // in the credits
        mode.value = SettingsRepository.ResumeMode.AUTO
        assertEquals(ResumeStart.Plan.Play(0), plan(vm, film))
    }

    @Test fun `Search resumes unless Never, and a finished film starts at 0`() {
        progress[film.id] = PlaybackProgressEntity(profileId = 1, mediaType = MediaType.MOVIE, itemId = film.id, positionMs = 1_200_000, durationMs = 6_000_000)
        val vm = vm()
        vm.playWithSavedPosition(film); scope.runCurrent()
        mode.value = SettingsRepository.ResumeMode.NEVER
        vm.playWithSavedPosition(film); scope.runCurrent()
        mode.value = SettingsRepository.ResumeMode.AUTO
        progress[film.id] = progress[film.id]!!.copy(positionMs = 5_950_000)
        vm.playWithSavedPosition(film); scope.runCurrent()
        assertEquals(listOf(1_200_000L, 0L, 0L), played.map { it.second })
    }

    @Test fun `wiring - the details page uses the plan, not the raw saved position`() {
        val screen = (File("src/main/java/tv/own/owntv/features/movies/MoviesScreen.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/movies/MoviesScreen.kt")).readText()
        assertFalse(screen.contains("vm.play(movie, selectedProgress?.positionMs ?: 0)"))
        assertEquals(2, Regex("""WatchAction\.PLAY_DIRECT -> watchDirect\(\)""").findAll(screen).count())
        assertTrue(screen.contains("fun watchDirect() { startScope.launch { follow(movie, vm.startPlan(movie)) } }"))
        assertTrue(screen.contains("startScope.launch { follow(chosen, vm.startPlanAt(plan.startPositionMs)) }"))
    }

    // ---- BUG-014 ----

    @Test fun `the route - external player on goes out, a DRM film always plays here`() {
        val vm = vm()
        assertTrue(vm.opensInApp(film))
        external.value = true; scope.runCurrent()
        assertFalse(vm.opensInApp(film))
        assertTrue("DRM forces in-app playback, so the player must open", vm.opensInApp(drmFilm))
        var byId: Boolean? = null
        scope.launch { byId = vm.opensInAppById(drmFilm.id) }; scope.runCurrent()
        assertEquals(true, byId)
    }

    // ---- BUG-015 ----

    private fun stalker() { source = SourceEntity(id = 1, name = "Portal", type = SourceType.STALKER, url = "http://portal.example.invalid/c/", mac = "00:1A:79:00:00:01") }

    @Test fun `a failed link lookup shows the stream-link error instead of an empty player`() {
        stalker()
        coEvery { resolver.resolve(any(), any(), any(), any()) } throws java.io.IOException("portal down")
        val vm = vm()
        vm.play(film, 0); scope.runCurrent()
        verify(exactly = 1) { player.beginPendingStart() }
        assertEquals(listOf<PlaybackFailure>(PlaybackFailure.StreamLink), failures)
        assertTrue(played.isEmpty())
        assertNull(vm.playingMovie.value)
    }

    @Test fun `a slow lookup never starts film A after the customer picked film B`() {
        stalker()
        val slowA = CompletableDeferred<String>()
        coEvery { resolver.resolve(any(), "cmd-a", any(), any()) } coAnswers { slowA.await() }
        coEvery { resolver.resolve(any(), "cmd-b", any(), any()) } returns "http://stream.example.invalid/b.mkv"
        val vm = vm()
        vm.play(film, 0); scope.runCurrent()
        vm.play(other, 0); scope.runCurrent()
        slowA.complete("http://stream.example.invalid/a.mkv"); scope.runCurrent()
        assertEquals(listOf("http://stream.example.invalid/b.mkv"), played.map { it.first })
        assertEquals(other, vm.playingMovie.value)
    }

    @Test fun `a slow lookup never starts the film after the customer left the player`() {
        stalker()
        val slow = CompletableDeferred<String>()
        coEvery { resolver.resolve(any(), any(), any(), any()) } coAnswers { slow.await() }
        val vm = vm()
        vm.play(film, 0); scope.runCurrent()
        player.stop() // Back
        slow.complete("http://stream.example.invalid/a.mkv"); scope.runCurrent()
        assertTrue(played.isEmpty())
        assertTrue(failures.isEmpty())
    }

    // ---- BUG-015 follow-up: Retry ----

    @Test fun `Retry looks the link up again and starts the same film at the same position`() {
        stalker()
        var lookups = 0
        coEvery { resolver.resolve(any(), "cmd-a", any(), any()) } answers {
            lookups++
            if (lookups == 1) throw java.io.IOException("portal down") else "http://stream.example.invalid/a-fresh.mkv"
        }
        val vm = vm()
        vm.play(film, 1_200_000); scope.runCurrent()
        val retry = retryAction
        assertTrue("the error carries a retry (it did nothing before)", retry != null)
        retry!!.invoke(); scope.runCurrent()
        assertEquals(2, lookups) // a fresh lookup, never the missing or expired link
        assertEquals(listOf("http://stream.example.invalid/a-fresh.mkv" to 1_200_000L), played)
        assertEquals(film, vm.playingMovie.value)
    }

    @Test fun `Retry re-checks the profile - a title no longer allowed does not start`() {
        stalker()
        coEvery { resolver.resolve(any(), any(), any(), any()) } throws java.io.IOException("portal down")
        val vm = vm()
        vm.play(film, 0); scope.runCurrent()
        coEvery { sourceDao.sourceIdsForProfile(any()) } returns emptyList() // the playlist left this profile
        coEvery { resolver.resolve(any(), any(), any(), any()) } returns "http://stream.example.invalid/a.mkv"
        retryAction!!.invoke(); scope.runCurrent()
        assertTrue(played.isEmpty())
    }

    @Test fun `wiring - the player retries a failed lookup by looking it up again, once, never during a lookup`() {
        val p = (File("src/main/java/tv/own/owntv/player/OwnTVPlayer.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/player/OwnTVPlayer.kt")).readText()
        val retry = p.substringAfter("    fun retry() {").substringBefore("\n    }\n")
        assertTrue(retry.indexOf("if (awaitingLink) return") in 0 until retry.indexOf("pendingRetry?.let"))
        assertTrue(retry.indexOf("pendingRetry?.let") < retry.indexOf("val url = currentUrl ?: return"))
        assertTrue(retry.contains("pendingRetry = null"))
        // The Series queue: Retry asks for THIS episode's link, not the previous episode's expired one.
        assertTrue(p.contains("pendingRetry = { loadItem(item, startPositionMs) }"))
        assertEquals("cleared by every new item and by stop", 3, Regex("""pendingRetry = null; awaitingLink = false""").findAll(p).count())
    }

    // ---- BUG-014 follow-up: Search ----

    @Test fun `wiring - Search opens full screen by the Phase 10C route, for films and channels`() {
        fun src(n: String) = (File("src/main/java/tv/own/owntv/$n").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$n")).readText()
        val search = src("features/search/SearchScreen.kt")
        assertTrue(search.contains("if (movieOpensInApp(it)) onFullscreen()"))
        assertFalse("the setting alone left a DRM film with no player on screen", search.contains("if (!vm.externalPlayerOn.value) onFullscreen()"))
        val shell = src("features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("movieOpensInApp = movieVm::opensInApp,"))
        assertTrue(shell.contains("liveVm.watchFromGuide(ch); zapSource = MainSection.LIVE_TV; homeVm.stopPreview(); if (playerMode != PlayerMode.MINI && liveVm.opensInApp(ch)) playerMode = PlayerMode.FULLSCREEN"))
        assertTrue(src("features/live/LiveViewModel.kt").contains("fun opensInApp(channel: ChannelEntity): Boolean = !externalPlayerOn.value || channel.drmConfig != null"))
    }

    // ---- BUG-036 ----

    @Test fun `Watch Next is refreshed after Mark watched, Mark unwatched, Remove from history and Hide`() {
        val vm = vm()
        vm.markMovieWatched(film); scope.runCurrent()
        vm.markMovieUnwatched(film); scope.runCurrent()
        vm.removeFromHistory(film.id); scope.runCurrent()
        vm.hideMovie(film); scope.runCurrent()
        coVerify(exactly = 4) { launcher.refreshProfile(1L, any()) }
    }
}
