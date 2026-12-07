package tv.own.owntv.features.series

import io.mockk.coEvery
import io.mockk.verify
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.player.DeviceVideoCapabilities
import tv.own.owntv.core.player.DeviceVideoCaps
import tv.own.owntv.core.player.ResumeStart
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.EnginePreference
import tv.own.owntv.player.OwnTVPlayer
import tv.own.owntv.player.PlaylistItem
import java.io.File

/**
 * Phase 10C, Series: BUG-012 (Resume setting, watched episodes), BUG-013 (the next season after a finale — Stalker,
 * another open show, the mini player, season gaps), BUG-014 (route), BUG-036 (Watch Next refresh) and BUG-037 (the
 * outgoing episode is saved before a customer's Next / Previous). Synthetic catalogue, fake player.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SeriesResumeTest {

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)

    private val drama = CategoryEntity(id = 100, sourceId = 1, mediaType = MediaType.SERIES, name = "Drama")
    private val show = SeriesEntity(id = 10, sourceId = 1, categoryId = 100, name = "Show", remoteId = "s10")
    private val otherShow = SeriesEntity(id = 11, sourceId = 1, categoryId = 100, name = "Other", remoteId = "s11")
    private fun ep(id: Long, season: Int, number: Int, series: Long = 10) =
        EpisodeEntity(id = id, seriesId = series, seasonNumber = season, episodeNumber = number, name = "E$id", streamUrl = "cmd-$id", remoteId = "r$id")

    private val s1 = listOf(ep(101, 1, 1), ep(102, 1, 2))
    private val s4 = listOf(ep(402, 4, 2), ep(401, 4, 1)) // season 2 and 3 never existed
    private val all = s1 + s4
    private var catalog = all // what the provider's catalogue holds now (a sync may add a season)

    private val mode = MutableStateFlow(SettingsRepository.ResumeMode.AUTO)
    private val external = MutableStateFlow(false)
    private val settings = mockk<SettingsRepository>(relaxed = true)
    private val profileDao = mockk<ProfileDao>(relaxed = true)
    private val sourceDao = mockk<SourceDao>(relaxed = true)
    private val categoryDao = mockk<CategoryDao>(relaxed = true)
    private val customize = mockk<CustomizationStore>(relaxed = true)
    private val seriesDao = mockk<SeriesDao>(relaxed = true)
    private val progressDao = mockk<ProgressDao>(relaxed = true)
    private val launcher = mockk<LauncherIntegrationRepository>(relaxed = true)
    private val player = mockk<OwnTVPlayer>(relaxed = true)
    private val deviceVideo = mockk<DeviceVideoCapabilities> { every { caps } returns DeviceVideoCaps.UNKNOWN }
    private val queueEnded = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    private val queues = mutableListOf<List<PlaylistItem>>()
    private val progress = mutableMapOf<Long, PlaybackProgressEntity>()
    private var contentKey: String? = null
    private val hook = slot<(() -> Unit)?>()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { settings.activeProfileId } returns flowOf(1L)
        every { settings.defaultSourceId } returns flowOf(-1L)
        every { settings.vodEnginePreference } returns flowOf(EnginePreference.MPV_FIRST)
        every { settings.rememberCategorySeries } returns flowOf(false)
        every { settings.externalPlayerSeries } returns external
        every { settings.resumeMode } returns mode
        coEvery { settings.versionChoice(any(), any(), any()) } returns null
        coEvery { profileDao.getById(1) } returns ProfileEntity(id = 1, name = "P", avatarColor = 0)
        coEvery { sourceDao.sourceIdsForProfile(any()) } returns listOf(1L)
        coEvery { sourceDao.getById(1) } returns SourceEntity(id = 1, name = "Portal", type = SourceType.XTREAM, url = "")
        every { sourceDao.observeForProfile(any()) } returns flowOf(emptyList())
        every { categoryDao.observe(any(), any()) } returns flowOf(listOf(drama))
        every { customize.observe(any(), any()) } returns flowOf(SectionCustomizations())
        coEvery { seriesDao.getSeriesById(10) } returns show
        coEvery { seriesDao.getSeriesById(11) } returns otherShow
        coEvery { seriesDao.episodesBySeriesOnce(10) } answers { catalog }
        every { seriesDao.episodesBySeries(any()) } returns flowOf(emptyList())
        all.forEach { e -> coEvery { seriesDao.getEpisodeById(e.id) } returns e }
        coEvery { progressDao.get(1, MediaType.EPISODE, any()) } answers { progress[thirdArg()] }
        every { player.isPlaying } returns MutableStateFlow(false)
        every { player.queueEnded } returns queueEnded
        every { player.queueItemChanged } returns MutableSharedFlow()
        every { player.isLiveContent } returns false
        every { player.currentMediaContentKey } answers { contentKey }
        every { player.currentMediaUrl } returns "http://stream.example.invalid/minted-per-play.mkv" // never the stored cmd
        every { player.playEpisodes(any(), any(), any(), any()) } answers { queues += firstArg<List<PlaylistItem>>() }
        every { player setProperty "beforeQueueStep" value captureNullable(hook) } just runs
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun vm() = SeriesViewModel(
        seriesDao, categoryDao, mockk(relaxed = true), mockk(relaxed = true), progressDao, profileDao, sourceDao,
        mockk(relaxed = true), settings, customize, player, mockk(relaxed = true), launcher,
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), deviceVideo,
    ).also { scope.runCurrent() }

    private fun keyOf(e: EpisodeEntity) = tv.own.owntv.core.player.enginePinKey(show.sourceId, "EPISODE", e.remoteId)

    /** Start [e]'s season queue and put the fake player on it. */
    private fun startOn(vm: SeriesViewModel, e: EpisodeEntity) {
        vm.playEpisodeQueue(show, EpisodeQueues.seasonQueue(all, e), e, 0)
        scope.runCurrent()
        contentKey = keyOf(e)
    }

    private fun seasonOf(items: List<PlaylistItem>) = items.map { it.meta.seasonNumber }.distinct()

    // ---- BUG-012 ----

    @Test fun `Always resumes the episode, a watched episode never asks to resume at 0_00`() {
        val vm = vm()
        val e = s1[0]
        progress[e.id] = PlaybackProgressEntity(profileId = 1, mediaType = MediaType.EPISODE, itemId = e.id, positionMs = 900_000, durationMs = 2_400_000)
        var plan: ResumeStart.Plan? = null
        scope.launch { plan = vm.startPlan(e) }; scope.runCurrent()
        assertEquals("the original started Always at 0:00", ResumeStart.Plan.Play(900_000), plan)
        progress[e.id] = PlaybackProgressEntity(profileId = 1, mediaType = MediaType.EPISODE, itemId = e.id, positionMs = 1, durationMs = 1) // Mark watched
        mode.value = SettingsRepository.ResumeMode.ASK
        scope.launch { plan = vm.startPlan(e) }; scope.runCurrent()
        assertEquals(ResumeStart.Plan.Play(0), plan)
        var resumeAt = -1L
        scope.launch { resumeAt = vm.resumePositionMs(e) }; scope.runCurrent()
        assertEquals("the context menu's Play does not start in the credits", 0L, resumeAt)
    }

    @Test fun `wiring - every Series play button uses the plan and opens full screen only in-app`() {
        val screen = (File("src/main/java/tv/own/owntv/features/series/SeriesScreen.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/series/SeriesScreen.kt")).readText()
        assertEquals(3, Regex("""when \(val plan = vm\.startPlan\(\w+\)\)""").findAll(screen).count())
        assertEquals("each starts at the plan's position, not the default 0", 3, Regex("""vm\.playEpisode\(\w+, plan\.startMs\)""").findAll(screen).count())
        assertFalse("no unconditional full-screen open is left", Regex("""(?<!\) )onFullscreen\(\)""").findAll(screen).any {
            !screen.substring((it.range.first - 40).coerceAtLeast(0), it.range.first).contains("opensInApp")
        })
        assertFalse(screen.contains("vm.resumeMode.value == SettingsRepository.ResumeMode.ASK"))
    }

    // ---- BUG-014 ----

    @Test fun `the route - external player on goes out, DRM always plays here`() {
        val vm = vm()
        assertTrue(vm.opensInApp(s1[0]))
        external.value = true; scope.runCurrent()
        assertFalse(vm.opensInApp(s1[0]))
        assertTrue(vm.opensInApp(s1[0].copy(drmConfig = "clearkey|synthetic")))
    }

    // ---- BUG-013 ----

    @Test fun `a finale continues into the next existing season even with a minted URL and a season gap`() {
        val vm = vm()
        startOn(vm, s1[1]) // S1E2, the season finale
        queueEnded.tryEmit(Unit); scope.runCurrent()
        assertEquals(2, queues.size)
        assertEquals(listOf(4), seasonOf(queues[1]))
        assertEquals("starts at the lowest episode of season 4", "cmd-401", queues[1].first().url)
    }

    @Test fun `it continues while another series page is open, and leaves that page alone`() {
        val vm = vm()
        startOn(vm, s1[1])
        vm.openSeries(otherShow); scope.runCurrent() // browsing another show over the mini player
        queueEnded.tryEmit(Unit); scope.runCurrent()
        assertEquals(listOf(4), seasonOf(queues.last()))
        assertEquals(otherShow.id, vm.openedSeries.value?.id)
    }

    @Test fun `nothing starts after the customer left, and a repeated end signal starts one season`() {
        val vm = vm()
        startOn(vm, s1[1])
        contentKey = null // stopped
        queueEnded.tryEmit(Unit); scope.runCurrent()
        assertEquals(1, queues.size)
        coVerify(exactly = 0) { seriesDao.episodesBySeriesOnce(10) } // a stale end signal does no work at all
        contentKey = keyOf(s1[1])
        queueEnded.tryEmit(Unit); queueEnded.tryEmit(Unit); scope.runCurrent()
        assertEquals(2, queues.size)
    }

    @Test fun `leaving while the next season is being looked up starts nothing`() {
        val vm = vm()
        startOn(vm, s1[1])
        val slow = kotlinx.coroutines.CompletableDeferred<List<EpisodeEntity>>()
        coEvery { seriesDao.episodesBySeriesOnce(10) } coAnswers { slow.await() }
        queueEnded.tryEmit(Unit); scope.runCurrent()
        contentKey = null // Back while the episode list loads
        slow.complete(all); scope.runCurrent()
        assertEquals(1, queues.size)
    }

    @Test fun `the final season ends the series, and a newly added season is found`() {
        val vm = vm()
        startOn(vm, s4[0]) // S4E2, the last episode there is
        queueEnded.tryEmit(Unit); scope.runCurrent()
        assertEquals(1, queues.size)
        verify(exactly = 1) { player.finishAfterQueueEnded() } // 6B-4: the series is over: back to its details page
        catalog = all + ep(501, 5, 1) // the provider added season 5 since
        startOn(vm, s4[0])
        queueEnded.tryEmit(Unit); scope.runCurrent()
        assertEquals(listOf(5), seasonOf(queues.last()))
        verify(exactly = 1) { player.finishAfterQueueEnded() } // a next season plays on: not ended
    }

    @Test fun `6B-4 - a finale whose episode list cannot be read still ends, and a left player is never ended`() {
        val vm = vm()
        startOn(vm, s4[0])
        coEvery { seriesDao.episodesBySeriesOnce(10) } throws IllegalStateException("db closed")
        queueEnded.tryEmit(Unit); scope.runCurrent()
        verify(exactly = 1) { player.finishAfterQueueEnded() }
        contentKey = null // the customer left before the lookup
        queueEnded.tryEmit(Unit); scope.runCurrent()
        verify(exactly = 1) { player.finishAfterQueueEnded() }
    }

    // ---- BUG-037 ----

    @Test fun `Next or Previous saves the outgoing episode before the next one loads`() {
        val vm = vm()
        startOn(vm, s1[0])
        every { player.persistableVodProgress() } returns (2_000_000L to 2_400_000L)
        val save = hook.captured
        assertTrue("installed on the player", save != null)
        save!!.invoke()
        scope.runCurrent()
        coVerify { progressDao.save(match { it.itemId == s1[0].id && it.positionMs == 2_000_000L && it.profileId == 1L }) }
        coVerify { launcher.publishEpisodeProgress(1L, s1[0].id, 2_000_000L, 2_400_000L) }
    }

    @Test fun `wiring - the player calls the hook only for a customer's step, before the index moves`() {
        val p = (File("src/main/java/tv/own/owntv/player/OwnTVPlayer.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/player/OwnTVPlayer.kt")).readText()
        val next = p.substringAfter("    fun next() {").substringBefore("    fun previous() {")
        assertTrue(next.indexOf("beforeQueueStep?.invoke()") in 0 until next.indexOf("playlistIndex++"))
        val prev = p.substringAfter("    fun previous() {").substringBefore("private fun advanceQueue()")
        assertTrue(prev.indexOf("beforeQueueStep?.invoke()") in 0 until prev.indexOf("playlistIndex--"))
        assertEquals("the automatic advance does not save over a finished episode", 2, Regex("""if \(gen == loadGeneration\) advanceQueue\(\)""").findAll(p).count())
    }

    // ---- BUG-036 ----

    @Test fun `Watch Next is refreshed after Mark watched, Mark unwatched, Hide and Remove from history`() {
        val vm = vm()
        vm.markEpisodeWatched(s1[0]); scope.runCurrent()
        vm.markEpisodeUnwatched(s1[0]); scope.runCurrent()
        vm.hideSeries(show); scope.runCurrent()
        vm.removeFromHistory(show.id); scope.runCurrent()
        coVerify(exactly = 4) { launcher.refreshProfile(1L, any()) }
        // Mark unwatched clears its own episode, as before; Hide and Remove from history delete no progress.
        coVerify(exactly = 1) { progressDao.clear(1L, MediaType.EPISODE, any()) }
    }
}
