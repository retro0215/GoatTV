package tv.own.owntv.features.settings

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.content.ParentAccessGuard
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * Phase 10O Stage 6A — KIDS-SETTINGS-ACCESS-001: the device let a Kids profile delete a shared playlist ("removes it
 * from every profile") and reset every profile's series audio, with no PIN. The handlers now refuse it themselves,
 * whatever screen or path calls them; a parent profile keeps every action.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KidsSettingsAccessTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val parent = ProfileEntity(id = 1, name = "Parent", avatarColor = 0)
    private val kids = ProfileEntity(id = 2, name = "Kid", avatarColor = 0, isKids = true)
    private val active = MutableStateFlow(kids.id)
    private val profileDao = mockk<ProfileDao>(relaxed = true)
    private val sourceDao = mockk<SourceDao>(relaxed = true)
    private val settings = mockk<SettingsRepository>(relaxed = true)
    private val seriesAudio = mockk<tv.own.owntv.core.player.SeriesAudioPrefsStore>(relaxed = true)
    private val playbackPrefs = mockk<tv.own.owntv.core.player.PlaybackPrefsStore>(relaxed = true)
    private val scheduler = mockk<tv.own.owntv.core.sync.work.CatalogSyncScheduler>(relaxed = true)
    private val shared = SourceEntity(id = 9, name = "Family", type = SourceType.M3U, url = "http://panel.invalid")
    private lateinit var vm: SettingsViewModel
    private val denied = mutableListOf<ParentAccessGuard.Action>()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { settings.activeProfileId } returns active
        coEvery { profileDao.getById(any()) } answers { listOf(parent, kids).firstOrNull { it.id == firstArg<Long>() } }
        coEvery { profileDao.getAllOnce() } returns listOf(parent, kids)
        coEvery { sourceDao.getById(any()) } returns shared
        vm = SettingsViewModel(
            profileDao = profileDao, sourceDao = sourceDao, sourceRepository = mockk(relaxed = true), settings = settings,
            connectivity = mockk(relaxed = true), epgDao = mockk(relaxed = true), importFinalizer = mockk(relaxed = true),
            channelDao = mockk(relaxed = true), categoryDao = mockk(relaxed = true), customizationStore = mockk(relaxed = true),
            movieDao = mockk(relaxed = true), seriesDao = mockk(relaxed = true), historyDao = mockk(relaxed = true),
            progressDao = mockk(relaxed = true), epgRepository = mockk(relaxed = true), epgSourceStore = mockk(relaxed = true),
            launcherIntegrationRepository = mockk(relaxed = true), catalogSyncScheduler = scheduler, okHttpClient = mockk(relaxed = true),
            metadataProvider = mockk(relaxed = true), metadataRepository = mockk(relaxed = true), metadataBudget = mockk(relaxed = true),
            stalkerAuth = mockk(relaxed = true), stalkerClient = mockk(relaxed = true), xtreamClient = mockk(relaxed = true),
            companion = mockk(relaxed = true), vodEngineStore = mockk(relaxed = true), playbackPrefs = playbackPrefs,
            guideCleanup = mockk(relaxed = true), seriesAudio = seriesAudio,
        )
        scope.backgroundScope.launch(dispatcher) { vm.parentOnlyDenied.collect { denied += it } }
        scope.runCurrent()
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun runAllShared() {
        vm.delete(shared)
        vm.resync(shared)
        vm.cancelResync(shared)
        vm.setDefaultSource(shared.id)
        vm.addM3u("New", "http://panel.invalid/list.m3u")
        vm.clearSavedSeriesAudio()
        vm.clearSavedZoom()
        vm.clearSavedVolume()
        vm.saveProxy(true, "127.0.0.1", 8080, "", "")
        vm.saveDns(true, "1.1.1.1", 53, "")
        vm.setEpgOffsetMinutes(60)
        scope.advanceUntilIdle()
    }

    @Test fun `a Kids profile changes nothing shared, whatever calls the handler`() {
        runAllShared()
        coVerify(exactly = 0) { sourceDao.delete(any()) }
        coVerify(exactly = 0) { seriesAudio.clearAll() }
        coVerify(exactly = 0) { playbackPrefs.clearZoom() }
        coVerify(exactly = 0) { playbackPrefs.clearVolume() }
        coVerify(exactly = 0) { settings.setDefaultSource(any()) }
        coVerify(exactly = 0) { settings.saveProxy(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { settings.saveDns(any(), any(), any(), any()) }
        coVerify(exactly = 0) { settings.setEpgOffsetMinutes(any()) }
        io.mockk.verify(exactly = 0) { scheduler.cancelSync(any()) }
        assertEquals(SettingsViewModel.ImportState.Idle, vm.importState.value)
        assertEquals("every refusal is announced", 11, denied.size)
    }

    @Test fun `a parent profile keeps every action`() {
        active.value = parent.id
        runAllShared()
        coVerify { seriesAudio.clearAll() }
        coVerify { playbackPrefs.clearZoom() }
        coVerify { settings.setDefaultSource(shared.id) }
        coVerify { settings.saveProxy(true, "127.0.0.1", 8080, "", "") }
        coVerify { settings.setEpgOffsetMinutes(60) }
        io.mockk.verify { scheduler.cancelSync(shared.id) }
        assertEquals(emptyList<ParentAccessGuard.Action>(), denied)
    }
}
