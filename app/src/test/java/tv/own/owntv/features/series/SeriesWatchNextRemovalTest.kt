package tv.own.owntv.features.series

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.launcher.WatchNextSuppression
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.player.DeviceVideoCapabilities
import tv.own.owntv.core.player.DeviceVideoCaps
import tv.own.owntv.core.player.ExternalPlayerLauncher
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.EnginePreference
import tv.own.owntv.player.OwnTVPlayer

/**
 * BUG-036 (approved), the Series screen: Remove from history also takes the series out of Watch Next, keeps every
 * episode position, and only an authorised start that genuinely played brings it back. The settings value is the
 * real [WatchNextSuppression] logic over an in-memory string (what DataStore holds). Synthetic catalog, fake player.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SeriesWatchNextRemovalTest {

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)

    private val drama = CategoryEntity(id = 100, sourceId = 1, mediaType = MediaType.SERIES, name = "Drama")
    private val show = SeriesEntity(id = 10, sourceId = 1, categoryId = 100, name = "Show", remoteId = "s10")
    private val e1 = EpisodeEntity(id = 101, seriesId = 10, seasonNumber = 1, episodeNumber = 1, name = "E1", streamUrl = "cmd-101", remoteId = "r101")
    private val e2 = EpisodeEntity(id = 102, seriesId = 10, seasonNumber = 1, episodeNumber = 2, name = "E2", streamUrl = "cmd-102", remoteId = "r102")

    private var stored: String? = null // the settings value
    private var activeProfile = 1L
    private val external = MutableStateFlow(false)
    private val settings = mockk<SettingsRepository>(relaxed = true)
    private val profileDao = mockk<ProfileDao>(relaxed = true)
    private val sourceDao = mockk<SourceDao>(relaxed = true)
    private val categoryDao = mockk<CategoryDao>(relaxed = true)
    private val customize = mockk<CustomizationStore>(relaxed = true)
    private val seriesDao = mockk<SeriesDao>(relaxed = true)
    private val progressDao = mockk<ProgressDao>(relaxed = true)
    private val historyDao = mockk<HistoryDao>(relaxed = true)
    private val launcher = mockk<LauncherIntegrationRepository>(relaxed = true)
    private val externalPlayer = mockk<ExternalPlayerLauncher>(relaxed = true)
    private val player = mockk<OwnTVPlayer>(relaxed = true)
    private val deviceVideo = mockk<DeviceVideoCapabilities> { every { caps } returns DeviceVideoCaps.UNKNOWN }
    private var contentKey: String? = null
    private var genuine: Pair<Long, Long>? = null
    private val seriesCust = MutableStateFlow(SectionCustomizations())

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { settings.activeProfileId } answers { flowOf(activeProfile) }
        every { settings.defaultSourceId } returns flowOf(-1L)
        every { settings.vodEnginePreference } returns flowOf(EnginePreference.MPV_FIRST)
        every { settings.rememberCategorySeries } returns flowOf(false)
        every { settings.externalPlayerSeries } returns external
        every { settings.resumeMode } returns MutableStateFlow(SettingsRepository.ResumeMode.AUTO)
        coEvery { settings.versionChoice(any(), any(), any()) } returns null
        coEvery { settings.removeSeriesFromWatchNext(any(), any(), any(), any()) } answers {
            stored = WatchNextSuppression.add(stored, firstArg(), secondArg(), thirdArg(), arg(3))
        }
        coEvery { settings.restoreSeriesToWatchNext(any(), any()) } answers {
            WatchNextSuppression.remove(stored, firstArg(), secondArg())?.let { stored = it; true } ?: false
        }
        listOf(1L, 2L).forEach { id -> coEvery { profileDao.getById(id) } returns ProfileEntity(id = id, name = "P$id", avatarColor = 0) }
        coEvery { profileDao.getAllOnce() } returns listOf(ProfileEntity(id = 1, name = "P1", avatarColor = 0), ProfileEntity(id = 2, name = "P2", avatarColor = 0))
        coEvery { sourceDao.getAllOnce() } returns listOf(SourceEntity(id = 1, name = "Portal", type = SourceType.XTREAM, url = ""))
        coEvery { sourceDao.sourceIdsForProfile(any()) } returns listOf(1L)
        coEvery { sourceDao.getById(1) } returns SourceEntity(id = 1, name = "Portal", type = SourceType.XTREAM, url = "")
        every { sourceDao.observeForProfile(any()) } returns flowOf(emptyList())
        every { categoryDao.observe(any(), any()) } returns flowOf(listOf(drama))
        every { customize.observe(any(), MediaType.SERIES) } returns seriesCust
        every { customize.observe(any(), MediaType.MOVIE) } returns flowOf(SectionCustomizations())
        every { customize.observe(any(), MediaType.LIVE) } returns flowOf(SectionCustomizations())
        coEvery { seriesDao.getSeriesById(10) } returns show
        coEvery { seriesDao.episodesBySeriesOnce(10) } returns listOf(e1, e2)
        every { seriesDao.episodesBySeries(any()) } returns flowOf(emptyList())
        listOf(e1, e2).forEach { e -> coEvery { seriesDao.getEpisodeById(e.id) } returns e }
        every { player.isPlaying } returns MutableStateFlow(false)
        every { player.queueEnded } returns MutableSharedFlow()
        every { player.queueItemChanged } returns MutableSharedFlow()
        every { player.isLiveContent } returns false
        every { player.currentMediaContentKey } answers { contentKey }
        every { player.currentMediaUrl } returns "http://stream.example.invalid/minted.mkv"
        every { player.persistableVodProgress() } answers { genuine }
        every { externalPlayer.launch(any(), any(), any(), any(), any()) } returns true
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun vm() = SeriesViewModel(
        seriesDao, categoryDao, mockk(relaxed = true), historyDao, progressDao, profileDao, sourceDao,
        mockk(relaxed = true), settings, customize, player, mockk(relaxed = true), launcher,
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), externalPlayer,
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), deviceVideo,
    ).also { scope.runCurrent() }

    private fun removed(profile: Long = 1) = WatchNextSuppression.removedFor(stored, profile)
    private val key = WatchNextSuppression.seriesKey(show)

    private fun startOn(vm: SeriesViewModel, e: EpisodeEntity) {
        vm.playEpisodeQueue(show, listOf(e1, e2), e, 600_000)
        scope.runCurrent()
        contentKey = tv.own.owntv.core.player.enginePinKey(show.sourceId, "EPISODE", e.remoteId)
    }

    private fun assertProgressUntouched() {
        coVerify(exactly = 0) { progressDao.clear(any(), any(), any()) }
        coVerify(exactly = 0) { progressDao.save(match { it.mediaType == MediaType.EPISODE && it.positionMs == 0L }) }
    }

    @Test fun `remove from history - history row gone, series out of Watch Next, every episode position kept`() {
        val vm = vm()
        vm.removeFromHistory(10); scope.runCurrent()
        coVerify(exactly = 1) { historyDao.remove(1, MediaType.SERIES, 10) }
        assertEquals(setOf(key), removed())
        coVerify { launcher.refreshProfile(1) } // the row is rebuilt now, without it
        assertProgressUntouched()
        coVerify(exactly = 0) { historyDao.clear(any()) }
    }

    @Test fun `a failed history removal takes nothing out of Watch Next`() {
        coEvery { historyDao.remove(any(), any(), any()) } throws IllegalStateException("synthetic database failure")
        val vm = vm()
        vm.removeFromHistory(10); scope.runCurrent()
        assertTrue(removed().isEmpty())
    }

    @Test fun `removing twice is safe - one entry`() {
        val vm = vm()
        vm.removeFromHistory(10); scope.runCurrent()
        val once = stored
        vm.removeFromHistory(10); scope.runCurrent()
        assertEquals(once, stored)
    }

    @Test fun `another profile's removal never touches this profile`() {
        activeProfile = 2
        vm().removeFromHistory(10); scope.runCurrent()
        assertEquals(setOf(key), removed(2))
        assertTrue(removed(1).isEmpty())
    }

    @Test fun `watching it again in the app - once it genuinely plays - brings it back, before its progress is published`() {
        val vm = vm()
        vm.removeFromHistory(10); scope.runCurrent()
        startOn(vm, e2)
        genuine = 700_000L to 2_400_000L
        vm.saveEpisodeProgressNow(); scope.runCurrent()
        assertTrue(removed().isEmpty())
        coVerify(exactly = 2) { launcher.refreshProfile(1) } // removal, then the return
        coVerify { launcher.publishEpisodeProgress(1, 102, 700_000, 2_400_000) }
    }

    @Test fun `a start that never played (failed link, error) does not bring it back`() {
        val vm = vm()
        vm.removeFromHistory(10); scope.runCurrent()
        startOn(vm, e2)
        genuine = null // the player never reported picture, sound or an opened paused start
        vm.saveEpisodeProgressNow(); scope.runCurrent()
        assertEquals(setOf(key), removed())
    }

    @Test fun `opening the details page, its trailer info, a refresh or a restart do not bring it back`() {
        val vm = vm()
        vm.removeFromHistory(10); scope.runCurrent()
        vm.openSeries(show); scope.runCurrent()
        vm.saveEpisodeProgressNow(); scope.runCurrent() // nothing playing
        vm() // a new screen / process start reads the same stored value
        assertEquals(setOf(key), removed())
    }

    @Test fun `a refused start (series hidden for this profile) does not bring it back`() {
        val vm = vm()
        vm.removeFromHistory(10); scope.runCurrent()
        seriesCust.value = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.series(show) to "Show"))
        vm.playEpisodeQueue(show, listOf(e1, e2), e2, 0); scope.runCurrent()
        contentKey = tv.own.owntv.core.player.enginePinKey(show.sourceId, "EPISODE", e2.remoteId)
        genuine = 700_000L to 2_400_000L
        vm.saveEpisodeProgressNow(); scope.runCurrent()
        assertEquals(setOf(key), removed())
    }

    @Test fun `external player - a hand-off a player took brings it back, a hand-off nobody took does not`() {
        external.value = true
        val vm = vm()
        vm.removeFromHistory(10); scope.runCurrent()
        every { externalPlayer.launch(any(), any(), any(), any(), any()) } returns false
        vm.playEpisodeQueue(show, listOf(e1, e2), e1, 0); scope.runCurrent()
        assertEquals(setOf(key), removed())
        every { externalPlayer.launch(any(), any(), any(), any(), any()) } returns true
        vm.playEpisodeQueue(show, listOf(e1, e2), e1, 0); scope.runCurrent()
        assertTrue(removed().isEmpty())
    }
}
