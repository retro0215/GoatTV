package tv.own.owntv.features.sports

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.content.LiveChannelAccess
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.live.LiveViewModel
import tv.own.owntv.features.sports.live.GameCenterDetailSource
import tv.own.owntv.features.sports.live.GameCenterTestData
import tv.own.owntv.features.sports.live.ResolvedSportsChannel
import tv.own.owntv.features.sports.live.SportsChannelLookup
import tv.own.owntv.features.sports.live.SportsChannelRef
import tv.own.owntv.features.sports.live.SportsChannelResolver
import tv.own.owntv.features.sports.live.SportsEvent
import tv.own.owntv.features.sports.live.SportsEventChannelSource
import tv.own.owntv.features.sports.live.SportsEventStatus
import tv.own.owntv.features.sports.live.SportsEventsViewModel
import tv.own.owntv.features.sports.live.SportsGameCenterConfig
import tv.own.owntv.features.sports.live.SportsLiveState
import tv.own.owntv.features.sports.live.SportsLiveStore
import tv.own.owntv.features.sports.live.SportsPreviewController
import tv.own.owntv.features.sports.live.SportsPreviewMode
import tv.own.owntv.features.sports.live.SportsSlate
import tv.own.owntv.features.sports.live.SportsWhereToWatchPurpose
import tv.own.owntv.player.LivePreviewEngine
import tv.own.owntv.player.OwnTVPlayer
import java.io.File

/**
 * BUG-025 (Phase 10M): what Sports shows and plays across a profile switch.
 *
 * BEHAVIOURAL, real code in virtual time: the pane's play decision, the playback rule, the preview controller, the real
 * [SportsEventsViewModel] with the real [SportsChannelResolver], and the real [LiveViewModel]. SIMULATED: the player
 * engines, database and portal, so "stops" means the app told the engine to stop. The screen and shell wiring is
 * checked in their source, because Compose is not run in unit tests. Real picture and sound: device checklist.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsPlaybackTransitionTest {

    private companion object {
        const val PARENT = 1L
        const val KIDS = 2L
    }

    private val nfl = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "USA | NFL", remoteId = "s")
    private val adultPpv = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "PPV | XXX Adults", remoteId = "x")
    private fun ch(id: Long, category: CategoryEntity, name: String) = ChannelEntity(
        id = id, sourceId = 1, categoryId = category.id, name = name, streamUrl = "http://x.invalid/$id.ts", remoteId = "$id", epgChannelId = "$name.us",
    )
    private val espn = ch(1, nfl, "ESPN")
    private val fox = ch(2, nfl, "FOX")
    private val adult = ch(11, adultPpv, "XXX PPV")
    private val all = listOf(espn, fox, adult)

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val background = CoroutineScope(SupervisorJob() + dispatcher)
    private val viewModels = mutableListOf<ViewModel>()
    private val openGates = mutableListOf<CompletableDeferred<Unit>>()
    private fun settle() = scope.runCurrent()
    private fun gate() = CompletableDeferred<Unit>().also { openGates += it }

    private val activeProfile = MutableStateFlow(PARENT)
    private fun switchTo(profile: Long) { activeProfile.value = profile; settle() }
    private fun settings() = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true).also {
        every { it.activeProfileId } returns activeProfile
    }

    private val transitions = tv.own.owntv.core.profiles.ProfileTransitions()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        transitions.watch(activeProfile, background)
    }

    @After fun tearDown() {
        openGates.forEach { it.complete(Unit) }
        background.cancel()
        viewModels.forEach { it.viewModelScope.cancel() }
        settle()
        Dispatchers.resetMain()
    }

    // ---- what the pane plays ----

    private val done = mutableListOf<String>()

    private fun drive(mode: SportsPreviewMode, focused: ChannelEntity?, armed: Boolean = true, mayPlay: (ChannelEntity) -> Boolean, settlePause: suspend () -> Unit = {}) {
        background.launch {
            driveSportsPreview(mode, focused, armed, mayPlay, settlePause, { done += "play ${it.name}" }, { done += "stop" })
        }
        settle()
    }

    @Test fun `pane - a channel the profile may not play stops it, and never starts`() {
        drive(SportsPreviewMode.ChannelVideo, adult, mayPlay = { it != adult })
        drive(SportsPreviewMode.EventVideo("e", adult), espn, mayPlay = { it != adult })
        assertEquals(listOf("stop", "stop"), done)
    }

    @Test fun `pane - the rules are asked again after the focus pause, not remembered from before it`() {
        val pause = gate()
        var allowed = true
        drive(SportsPreviewMode.ChannelVideo, adult, mayPlay = { allowed }, settlePause = { pause.await() })
        assertEquals(emptyList<String>(), done)
        allowed = false // the profile changed during the pause
        pause.complete(Unit); settle()
        assertEquals(listOf("stop"), done)
    }

    @Test fun `pane - permitted previews, Game Center and an unarmed pane work as before`() {
        drive(SportsPreviewMode.ChannelVideo, espn, mayPlay = { true })
        drive(SportsPreviewMode.EventVideo("e", fox), espn, mayPlay = { true })
        drive(SportsPreviewMode.EventGameCenter("e"), espn, mayPlay = { true })
        drive(SportsPreviewMode.ChannelVideo, espn, armed = false, mayPlay = { true })
        drive(SportsPreviewMode.ChannelVideo, null, mayPlay = { true })
        assertEquals(listOf("play ESPN", "play FOX", "stop"), done)
    }

    // ---- events: Where to Watch, feeds, event video and the automatic preview ----

    private fun refs(channels: List<ChannelEntity>) = channels.map {
        SportsChannelRef("sch_${it.remoteId}", it.remoteId!!, it.epgChannelId, it.name, null, null, null, 95, "event_channel")
    }

    private fun event(id: String, vararg channels: ChannelEntity): SportsEvent =
        GameCenterTestData.game(id = id, status = SportsEventStatus.LIVE).copy(channels = refs(channels.toList()))

    private val bigGame = event("big", adult, fox, espn) // several feeds, the adult one ranked first
    private val adultOnly = event("adult", adult)

    /** The next channel reads wait here and cannot be cancelled, as a database read that has already started. */
    private var lookupGate: CompletableDeferred<Unit>? = null

    private fun rulesOf(profile: Long) =
        LiveChannelAccess.of(profile, isKids = profile == KIDS, categories = listOf(nfl, adultPpv), customizations = SectionCustomizations())

    private inner class Lookup : SportsChannelLookup {
        override suspend fun activeSource() = SourceEntity(id = 1, name = "P", type = SourceType.XTREAM, url = "x")
        override suspend fun channelAccess() = rulesOf(activeProfile.value)
        override suspend fun isActiveProfile(profileId: Long) = activeProfile.value == profileId
        override suspend fun findByRemote(sourceId: Long, remoteId: String): ChannelEntity? {
            val g = lookupGate
            if (g != null) withContext(NonCancellable) { g.await() }
            return all.firstOrNull { it.remoteId == remoteId }
        }
    }

    private fun eventsVm(): SportsEventsViewModel {
        val slate = SportsSlate(emptyList(), emptyList(), listOf(bigGame, adultOnly).associateBy { it.id }, "c", 0L, 0L)
        val store = mockk<SportsLiveStore>(relaxed = true) { every { state } returns MutableStateFlow<SportsLiveState>(SportsLiveState.Content(slate, stale = false)) }
        val config = SportsGameCenterConfig(
            detailSource = GameCenterDetailSource.None, fixtures = null,
            channelSource = SportsEventChannelSource { it.channels },
            resolver = SportsChannelResolver(Lookup()), channelsEnabled = true,
        )
        return SportsEventsViewModel(store, config, mockk(relaxed = true), settings()).also { viewModels += it; settle() }
    }

    private fun SportsEventsViewModel.offered() = whereToWatch.value?.channels?.map { it.channel.id }
    private fun dwell() { scope.advanceTimeBy(SportsPreviewMode.EVENT_VIDEO_SETTLE_MS + 1); settle() }

    @Test fun `Where to Watch - the parent's list closes on the switch, and Kids get only permitted feeds`() {
        val vm = eventsVm()
        vm.openWhereToWatch(bigGame, SportsWhereToWatchPurpose.WATCH); settle()
        assertEquals(listOf(11L, 2L, 1L), vm.offered())
        val eventsBefore = vm.state.value
        switchTo(KIDS)
        assertNull("closed, with its channel names", vm.whereToWatch.value)
        assertEquals("events, schedules and scores are untouched", eventsBefore, vm.state.value)
        for (purpose in SportsWhereToWatchPurpose.entries) { // watching, and adding to Multiscreen
            vm.openWhereToWatch(bigGame, purpose); settle()
            assertEquals("$purpose", listOf(2L, 1L), vm.offered())
            vm.openWhereToWatch(adultOnly, purpose); settle()
            assertEquals("$purpose", emptyList<Long>(), vm.offered())
        }
    }

    @Test fun `Where to Watch - the parent's match finishing late never fills the Kids dialog`() {
        val vm = eventsVm()
        val slow = gate().also { lookupGate = it }
        vm.openWhereToWatch(bigGame, SportsWhereToWatchPurpose.WATCH); settle()
        switchTo(KIDS)
        val kidsGate = gate().also { lookupGate = it }
        vm.openWhereToWatch(bigGame, SportsWhereToWatchPurpose.WATCH); settle()
        slow.complete(Unit); settle()
        assertNull("still checking for Kids", vm.offered())
        kidsGate.complete(Unit); settle()
        assertEquals(listOf(2L, 1L), vm.offered())
    }

    @Test fun `Watch Now and Select Channel - each press is verified for the profile in use at that moment`() {
        val vm = eventsVm()
        fun verified(channel: ChannelEntity): Long? {
            var found: ResolvedSportsChannel? = null
            background.launch { found = vm.reverify(bigGame, channel.id) }
            settle()
            return found?.channel?.id
        }
        assertEquals(11L, verified(adult))
        switchTo(KIDS)
        assertNull(verified(adult))
        assertEquals(1L, verified(espn))

        // Pressed as the parent, answered after the switch.
        switchTo(PARENT)
        val slow = gate().also { lookupGate = it }
        var answer: ResolvedSportsChannel? = null
        var answered = false
        background.launch { answer = vm.reverify(bigGame, adult.id); answered = true }
        settle(); switchTo(KIDS)
        slow.complete(Unit); settle()
        assertTrue(answered)
        assertNull(answer)
    }

    @Test fun `event video - the parent's picked feed leaves the pane on the switch and is forgotten`() {
        val vm = eventsVm()
        vm.onEventFocused(bigGame)
        vm.previewFeed(bigGame, espn) // the parent chose ESPN, which Kids may also watch
        assertEquals(SportsPreviewMode.EventVideo("big", espn), vm.previewMode.value)
        switchTo(KIDS)
        assertEquals(SportsPreviewMode.EventGameCenter("big"), vm.previewMode.value)
        vm.toggleEventVideo(bigGame); settle()
        assertEquals("the best permitted feed, not the parent's pick", SportsPreviewMode.EventVideo("big", fox), vm.previewMode.value)
    }

    @Test fun `automatic preview - after the switch it starts again under the new rules`() {
        val vm = eventsVm()
        vm.onEventFocused(bigGame); dwell()
        assertEquals(SportsPreviewMode.EventVideo("big", adult), vm.previewMode.value)
        switchTo(KIDS)
        assertEquals(SportsPreviewMode.EventGameCenter("big"), vm.previewMode.value)
        dwell()
        assertEquals(SportsPreviewMode.EventVideo("big", fox), vm.previewMode.value)
        vm.onEventFocused(adultOnly); dwell()
        assertEquals("nothing permitted: Game Center stays", SportsPreviewMode.EventGameCenter("adult"), vm.previewMode.value)
    }

    @Test fun `event video - a match that ignores cancellation is dropped after a profile change`() {
        // The controller alone, so only its own check can refuse: automatic preview, then double OK.
        val slow = gate()
        val controller = SportsPreviewController(
            scope = background, source = GameCenterDetailSource.None, channelsEnabled = true,
            channels = { e -> withContext(NonCancellable) { slow.await() }; refs(listOf(adult)).map { ResolvedSportsChannel(it, adult) }.takeIf { e.id == "big" }.orEmpty() },
            dwell = {},
        )
        controller.onEventFocused(bigGame); settle()
        controller.onProfileChanged { null }
        controller.toggleEventVideo(bigGame); settle()
        controller.onProfileChanged { null }
        slow.complete(Unit); settle()
        assertEquals(SportsPreviewMode.EventGameCenter("big"), controller.mode.value)
    }

    // ---- the real Live TV view model: what actually starts and stops ----

    private val engine = mockk<LivePreviewEngine>(relaxed = true)
    private val player = mockk<OwnTVPlayer>(relaxed = true)
    private val portal = mockk<tv.own.owntv.core.stalker.StreamUrlResolver>(relaxed = true)
    private val channelDao = mockk<tv.own.owntv.core.database.dao.ChannelDao>(relaxed = true)
    private val sourceDao = mockk<tv.own.owntv.core.database.dao.SourceDao>(relaxed = true)
    private var sourceType = SourceType.XTREAM
    private val started = mutableListOf<String>()
    private val source get() = SourceEntity(id = 1, name = "P", type = sourceType, url = "http://panel.invalid")

    private fun liveVm(order: tv.own.owntv.player.EnginePreference = tv.own.owntv.player.EnginePreference.EXO_FIRST): LiveViewModel {
        val settings = settings()
        every { settings.defaultSourceId } returns flowOf(-1L)
        every { settings.rememberCategoryLive } returns flowOf(false)
        every { settings.rememberLastLive } returns flowOf(false)
        every { settings.liveEnginePreference } returns flowOf(order)
        every { engine.play(any<String>(), any(), any(), any(), any(), any(), any()) } answers { started += firstArg<String>() }
        every { engine.currentUrl } returns null
        every { engine.state } returns MutableStateFlow(LivePreviewEngine.State.IDLE)
        // Everything a full-screen start reads: without these it crashed, and "nothing started" proved nothing.
        every { engine.noVideoDetected } returns MutableStateFlow(false)
        every { engine.slideshowDetected } returns MutableStateFlow(false)
        every { engine.segmentsRefused } returns MutableStateFlow(false)
        every { engine.audioUnsupported } returns MutableStateFlow(false)
        every { engine.providerBackOff } returns MutableStateFlow(null)
        every { engine.activePrerollSecs } returns 0
        every { player.buffering } returns MutableStateFlow(false)
        every { player.mediaStarted } returns MutableStateFlow(false) // 4.6.5 Fix A: mpv open evidence
        every { player.diagnoseOpenFailure() } returns "kind=NO_RESPONSE"
        every { player.hasActiveStream } returns false
        coEvery { portal.resolve(any(), any(), any(), any()) } coAnswers { secondArg() }
        every { portal.needsResolve(any()) } answers { firstArg<SourceEntity?>()?.type == SourceType.STALKER }
        every { sourceDao.observeForProfile(any()) } answers { flowOf(listOf(source)) }
        coEvery { sourceDao.sourceIdsForProfile(any()) } returns listOf(1L)
        coEvery { sourceDao.getById(any()) } answers { source }
        coEvery { channelDao.getById(any()) } answers { all.firstOrNull { it.id == firstArg<Long>() } }
        val categoryDao = mockk<tv.own.owntv.core.database.dao.CategoryDao>(relaxed = true)
        every { categoryDao.observe(any(), any()) } returns flowOf(emptyList())
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(listOf(nfl, adultPpv))
        val profileDao = mockk<tv.own.owntv.core.database.dao.ProfileDao>(relaxed = true)
        fun profile(id: Long) = ProfileEntity(id = id, name = "P$id", avatarColor = 0, isKids = id == KIDS)
        every { profileDao.observeById(any()) } answers { flowOf(profile(firstArg())) }
        coEvery { profileDao.getById(any()) } answers { profile(firstArg()) }
        val customize = mockk<tv.own.owntv.core.customize.CustomizationStore>(relaxed = true)
        every { customize.observe(any(), any()) } returns flowOf(SectionCustomizations())
        return LiveViewModel(
            appContext = mockk(relaxed = true), channelDao = channelDao, categoryDao = categoryDao, favoriteDao = mockk(relaxed = true),
            historyDao = mockk(relaxed = true), profileDao = profileDao, sourceDao = sourceDao, settings = settings,
            xtreamClient = mockk(relaxed = true), customize = customize, launcherIntegrationRepository = mockk(relaxed = true),
            epgDao = mockk(relaxed = true), epgSourceStore = mockk(relaxed = true), player = player, previewEngine = engine,
            forceMpvStore = mockk(relaxed = true), contentOrderDao = mockk(relaxed = true), customCategoryDao = mockk(relaxed = true),
            streamUrlResolver = portal, epgRepository = mockk(relaxed = true), externalPlayerLauncher = mockk(relaxed = true),
            transitions = transitions,
        ).also { viewModels += it; settle() }
    }

    private fun recordMpvStarts(): List<String> {
        val starts = mutableListOf<String>()
        every {
            player.play(
                any<String>(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } answers { starts += firstArg<String>() }
        return starts
    }

    @Test fun `playback - a Sports preview is stopped by the switch, and cannot come back from Home`() {
        val vm = liveVm()
        vm.onChannelFocused(adult)
        vm.previewFromSports(adult) { true }
        assertEquals(listOf(adult.streamUrl), started)
        switchTo(KIDS)
        verify(atLeast = 1) { engine.stop() }
        verify { engine.endForProfileChange() } // these also forget what Home would bring back
        verify { player.endForProfileChange() }
        assertNull("its name and logo go too", vm.previewChannel.value)
        assertEquals(1, vm.profileStops.value)
        vm.previewFromSports(adult) { it != adult }
        vm.previewFromSports(espn) { it != adult }
        assertEquals("Kids: only the permitted one", listOf(adult.streamUrl, espn.streamUrl), started)
    }

    @Test fun `playback - Sports full screen is stopped by the switch, with its channel list`() {
        val vm = liveVm()
        vm.watchFullscreen(adult, all); settle()
        assertEquals(listOf(adult.streamUrl), started)
        assertEquals(3, vm.zapChannels.value.size)
        assertTrue(vm.liveOnExo.value)
        switchTo(KIDS)
        verify(atLeast = 1) { engine.stop() }
        verify(atLeast = 1) { player.stop() }
        assertFalse(vm.liveOnExo.value)
        assertFalse(vm.canZap.value)
        assertTrue(vm.zapChannels.value.isEmpty())
        assertEquals("the shell closes its player", 1, vm.profileStops.value)
        vm.watchFullscreen(adult, all); settle()
        assertEquals("refused for Kids", listOf(adult.streamUrl), started)
        vm.watchFullscreen(espn, listOf(espn, fox)); settle()
        assertEquals("permitted for Kids", listOf(adult.streamUrl, espn.streamUrl), started)
    }

    // Each test below also runs without the profile change, where the same start must work.

    @Test fun `playback - full screen approved for the parent does not start after the switch`() {
        for (switched in listOf(false, true)) {
            activeProfile.value = PARENT
            started.clear()
            val slow = gate()
            val vm = liveVm()
            coEvery { channelDao.getById(adult.id) } coAnswers { withContext(NonCancellable) { slow.await() }; adult }
            vm.watchFullscreen(adult, all); settle() // the parent's rules are read; the channel row is not back yet
            assertEquals(emptyList<String>(), started)
            if (switched) switchTo(KIDS)
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(adult.streamUrl), started)
            if (switched) assertNull(vm.previewChannel.value)
        }
    }

    @Test fun `playback - a full-screen start already past its check does not start after the switch`() {
        // The playlist is not cached, so the start reads it three times: held at each read in turn.
        for (heldRead in 1..3) for (switched in listOf(false, true)) {
            val case = "held read $heldRead, switched=$switched"
            activeProfile.value = PARENT
            started.clear()
            val slow = gate()
            val vm = liveVm()
            val uncached = adult.copy(sourceId = 5)
            coEvery { channelDao.getById(adult.id) } returns uncached
            coEvery { sourceDao.sourceIdsForProfile(any()) } returns listOf(1L, 5L)
            var reads = 0
            coEvery { sourceDao.getById(5L) } coAnswers {
                if (++reads == heldRead) withContext(NonCancellable) { slow.await() }
                source.copy(id = 5)
            }
            vm.watchFullscreen(uncached, listOf(uncached)); settle()
            assertEquals(case, heldRead, reads)
            assertEquals(case, emptyList<String>(), started)
            if (switched) switchTo(KIDS)
            slow.complete(Unit); settle()
            assertEquals(case, if (switched) emptyList() else listOf(uncached.streamUrl), started)
        }
    }

    @Test fun `playback - an mpv start still waiting for its playlist does not start after the switch`() {
        for (switched in listOf(false, true)) {
            activeProfile.value = PARENT
            val slow = gate()
            val vm = liveVm(tv.own.owntv.player.EnginePreference.MPV_ONLY)
            val mpvStarts = recordMpvStarts()
            val uncached = adult.copy(sourceId = 5)
            coEvery { channelDao.getById(adult.id) } returns uncached
            coEvery { sourceDao.sourceIdsForProfile(any()) } returns listOf(1L, 5L)
            var hold = false
            var held = false
            coEvery { sourceDao.getById(5L) } coAnswers {
                if (hold) { held = true; withContext(NonCancellable) { slow.await() } }
                source.copy(id = 5)
            }
            vm.watchFullscreen(uncached, listOf(uncached)); settle()
            hold = true
            scope.advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1); settle() // the decoder hand-over pause
            assertTrue("waiting for the playlist", held)
            assertEquals(emptyList<String>(), mpvStarts)
            if (switched) switchTo(KIDS)
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(uncached.streamUrl), mpvStarts)
        }
    }

    @Test fun `playback - a portal start on mpv approved for the parent does not start after the switch`() {
        sourceType = SourceType.STALKER
        for (switched in listOf(false, true)) {
            activeProfile.value = PARENT
            val slow = gate()
            val vm = liveVm(tv.own.owntv.player.EnginePreference.MPV_ONLY)
            val mpvStarts = recordMpvStarts()
            var checks = 0
            coEvery { channelDao.getById(adult.id) } coAnswers {
                if (++checks == 2) withContext(NonCancellable) { slow.await() } // the check made after the portal answered
                adult
            }
            vm.watchFullscreen(adult, all); settle()
            scope.advanceTimeBy(OwnTVPlayer.SURFACE_HANDOFF_MS + 1); settle()
            assertEquals("held at the last check", 2, checks)
            assertEquals(emptyList<String>(), mpvStarts)
            if (switched) switchTo(KIDS)
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(adult.streamUrl), mpvStarts)
        }
    }

    @Test fun `playback - a portal full-screen start approved for the parent does not start after the switch`() {
        sourceType = SourceType.STALKER
        for (switched in listOf(false, true)) {
            activeProfile.value = PARENT
            started.clear()
            val slow = gate()
            val vm = liveVm()
            var checks = 0
            coEvery { channelDao.getById(adult.id) } coAnswers {
                if (++checks == 2) withContext(NonCancellable) { slow.await() } // the check made after the portal answered
                adult
            }
            vm.watchFullscreen(adult, all); settle()
            assertEquals("held at the last check", 2, checks)
            assertEquals(emptyList<String>(), started)
            if (switched) switchTo(KIDS)
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(adult.streamUrl), started)
        }
    }

    @Test fun `playback - a portal link found after the rules changed does not start the preview`() {
        sourceType = SourceType.STALKER
        for (allowedAfter in listOf(true, false)) {
            started.clear()
            val slow = gate()
            val vm = liveVm()
            coEvery { portal.resolve(any(), any(), any(), any()) } coAnswers { withContext(NonCancellable) { slow.await() }; "http://late.invalid" }
            var mayPlay = true
            vm.previewFromSports(adult) { mayPlay }; settle()
            assertEquals("waiting for the portal", emptyList<String>(), started)
            mayPlay = allowedAfter // with no other event to cancel the lookup
            slow.complete(Unit); settle()
            assertEquals("allowed=$allowedAfter", if (allowedAfter) listOf("http://late.invalid") else emptyList(), started)
        }
    }

    @Test fun `playback - leaving Sports cancels a portal lookup for its preview`() {
        sourceType = SourceType.STALKER
        for (leaves in listOf(false, true)) {
            started.clear()
            val slow = gate()
            val vm = liveVm()
            coEvery { portal.resolve(any(), any(), any(), any()) } coAnswers { slow.await(); "http://late.invalid" }
            vm.previewFromSports(adult) { true }; settle()
            if (leaves) vm.cancelPreviewLookup()
            slow.complete(Unit); settle()
            assertEquals("leaves=$leaves", if (leaves) emptyList() else listOf("http://late.invalid"), started)
        }
    }

    /** Phase 10N: until then only what Sports had started was stopped, and this test recorded that as it was. */
    @Test fun `playback - Live TV's own full screen is stopped by the switch, too`() {
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT
            val vm = liveVm()
            vm.watchFullscreen(adult, all); settle()
            assertEquals(listOf(adult.streamUrl), started)
            val stopsBefore = vm.profileStops.value
            var engineStops = 0
            var playerStops = 0
            every { engine.stop() } answers { engineStops++ }
            every { player.stop() } answers { playerStops++ }
            if (switched) switchTo(KIDS) else settle()
            assertEquals("switched=$switched", switched, vm.profileStops.value > stopsBefore)
            assertEquals(switched, engineStops > 0)
            assertEquals(switched, playerStops > 0)
            assertEquals(!switched, vm.liveOnExo.value)
            assertEquals("its channel list", if (switched) 0 else 3, vm.zapChannels.value.size)
            assertEquals("its name and logo", if (switched) null else adult, vm.previewChannel.value)
            assertEquals("nothing starts again by itself", listOf(adult.streamUrl), started)
        }
        switchTo(KIDS)
        val vm = liveVm()
        started.clear()
        vm.watchFullscreen(adult, all); settle()
        assertEquals("refused for Kids", emptyList<String>(), started)
        vm.watchFullscreen(espn, listOf(espn, fox)); settle()
        assertEquals("permitted for Kids", listOf(espn.streamUrl), started)
    }

    // ---- wiring (source checks) ----

    private fun src(path: String) = (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path"))
        .readText().filterNot(Char::isWhitespace)

    @Test fun `wiring - the screen and shell use the checked paths (source check)`() {
        val screen = src("features/sports/SportsScreen.kt")
        assertFalse("every preview goes through the checked start", screen.contains("liveVm.playPreview("))
        assertTrue(screen.contains("play={liveVm.previewFromSports(it,mayPlay)},stop=liveVm::stopPanePreview,"))
        assertTrue(screen.contains("LaunchedEffect(previewMode,channelKey,previewArmed,access,previewReady){driveSportsPreview("))
        assertTrue(screen.contains("onDispose{liveVm.cancelPreviewLookup()}"))
        assertTrue("rows kept from the last visit are checked again", screen.contains("remember(builtSections,channelAccess){vm.showable(builtSections)}"))
        assertTrue("the last channel's name and logo", screen.contains("previewChannel?.takeIf{channelAccess!=null&&vm.mayPlay(it)}"))
        assertTrue("the event video's channel name", screen.contains("?.takeIf{access!=null&&mayPlay(it.channel)}"))
        assertTrue("the Multiscreen menu", screen.contains("varcontextChannelbyremember(profileId)"))
        assertTrue("event actions", screen.contains("if(channelAccess==null)value=emptyList()"))
        // The external player start reads its playlist on a real background thread, so only its source is checked.
        assertTrue(
            src("features/live/LiveViewModel.kt")
                .contains("if(epoch!=transitions.epoch)return@launch//BUG-025:theprofilechangedmeanwhileexternalPlayerLauncher.launch("),
        )
        val shell = src("features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("liveVm.watchFullscreen(channel,sectionChannels)"))
        assertTrue(shell.contains("if(playerMode!=PlayerMode.NONE)exitPlayer()guideSession=GuidePlayback.NONE"))
    }
}
