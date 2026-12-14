package tv.own.owntv.features.sports

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
import tv.own.owntv.features.sports.live.GameCenterDetailSource
import tv.own.owntv.features.sports.live.GameCenterTestData
import tv.own.owntv.features.sports.live.SportsBrowseRestoration
import tv.own.owntv.features.sports.live.SportsEvent
import tv.own.owntv.features.sports.live.SportsEventChannelSource
import tv.own.owntv.features.sports.live.SportsEventStatus
import tv.own.owntv.features.sports.live.SportsEventsViewModel
import tv.own.owntv.features.sports.live.SportsFocusTarget
import tv.own.owntv.features.sports.live.SportsGameCenterConfig
import tv.own.owntv.features.sports.live.SportsLiveState
import tv.own.owntv.features.sports.live.SportsLiveStore
import tv.own.owntv.features.sports.live.SportsSlate
import tv.own.owntv.features.sports.live.SportsWhereToWatchPurpose
import java.io.File

/**
 * NAV-ORPHAN-001: an event dialog (Game Details with its Game stats, Where to Watch) whose game left the Sports list
 * could not be drawn but still counted as open, so every event card's OK was ignored until the app restarted
 * (found on the onn: Game Details open, screensaver, the game's window passed). Real [SportsEventsViewModel] in virtual
 * time with a slate under test control; the screen wiring is checked in its source (Compose is not run here).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsEventDialogLifecycleTest {

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val viewModels = mutableListOf<ViewModel>()
    private fun settle() = scope.runCurrent()

    private val early = GameCenterTestData.game(id = "early", status = SportsEventStatus.FINAL, awayScore = "20", homeScore = "27")
    private val late = GameCenterTestData.game(id = "late", status = SportsEventStatus.LIVE)
    private val later = GameCenterTestData.game(id = "later", status = SportsEventStatus.SCHEDULED, awayScore = null, homeScore = null)

    private fun slate(vararg events: SportsEvent) =
        SportsLiveState.Content(SportsSlate(emptyList(), emptyList(), events.associateBy { it.id }, "c", 0L, 0L), stale = false)

    private val slateFlow = MutableStateFlow<SportsLiveState>(slate(early, late, later))

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() {
        viewModels.forEach { it.viewModelScope.cancel() }
        settle()
        Dispatchers.resetMain()
    }

    private fun vm(): SportsEventsViewModel {
        val store = mockk<SportsLiveStore>(relaxed = true) { every { state } returns slateFlow }
        val config = SportsGameCenterConfig(
            detailSource = GameCenterDetailSource.None, fixtures = null,
            channelSource = SportsEventChannelSource { it.channels }, resolver = null, channelsEnabled = true,
        )
        val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true) {
            every { activeProfileId } returns MutableStateFlow(1L)
        }
        return SportsEventsViewModel(store, config, mockk(relaxed = true), settings).also { viewModels += it; settle() }
    }

    @Test fun `Game Details whose game leaves the list closes, and card OK works again`() {
        val vm = vm()
        vm.openEvent("early"); settle()
        assertTrue(vm.isEventModalOpen)
        slateFlow.value = slate(late, later) // the window moved on: the final game is no longer listed
        settle()
        assertNull("orphaned Game Details (and the Game stats inside it) closed", vm.selectedEventId.value)
        assertFalse("nothing invisible blocks event-card OK", vm.isEventModalOpen)
        vm.openWhereToWatch(late, SportsWhereToWatchPurpose.WATCH); settle()
        assertEquals("OK on another card opens its dialog", "late", vm.whereToWatch.value?.eventId)
    }

    @Test fun `Where to Watch whose game leaves the list closes`() {
        val vm = vm()
        vm.openWhereToWatch(late, SportsWhereToWatchPurpose.MULTISCREEN); settle()
        slateFlow.value = slate(early, later) // e.g. a device-discovered game gone after the device feed is withdrawn
        settle()
        assertNull(vm.whereToWatch.value)
        assertFalse(vm.isEventModalOpen)
    }

    @Test fun `score updates and re-sorting keep a valid dialog open`() {
        val vm = vm()
        vm.openEvent("late"); settle()
        val scored = late.copy(away = late.away!!.copy(score = "28"), statusDetail = "Q4 1:02")
        slateFlow.value = slate(later, scored, early) // new score, new order, same id
        settle()
        assertEquals("late", vm.selectedEventId.value)
        assertTrue(vm.isEventModalOpen)
        assertFalse("Back on a valid dialog is the dialog's own", vm.closeOrphanedModals())
        assertEquals("late", vm.selectedEventId.value)
        vm.openWhereToWatch(scored, SportsWhereToWatchPurpose.WATCH); settle()
        slateFlow.value = slate(scored.copy(status = SportsEventStatus.FINAL), early)
        settle()
        assertEquals("late", vm.whereToWatch.value?.eventId)
    }

    @Test fun `screensaver or background then resume - the newer slate closes the dialog, the same slate keeps it`() {
        val vm = vm()
        vm.openEvent("early"); settle()
        // Nothing new while the app sat behind the screensaver: the panel is still drawable, so it stays.
        slateFlow.value = slate(early, late, later)
        settle()
        assertEquals("early", vm.selectedEventId.value)
        // Back on screen, the first refresh brings a slate without that game (expired): closed at once.
        slateFlow.value = slate(late, later)
        settle()
        assertNull(vm.selectedEventId.value)
        assertFalse(vm.isEventModalOpen)
    }

    @Test fun `an orphaned state never counts as open, and Back clears it`() {
        val vm = vm()
        vm.openEvent("early"); settle()
        // The view model has not seen the new slate yet (the screen draws it first): already not "open".
        slateFlow.value = slate(late)
        assertFalse(vm.isEventModalOpen)
        assertTrue("Back recovers", vm.closeOrphanedModals())
        assertNull(vm.selectedEventId.value)
        assertFalse("nothing left to clear", vm.closeOrphanedModals())
    }

    @Test fun `a game no longer listed opens no dialog`() {
        val vm = vm()
        slateFlow.value = slate(late); settle()
        vm.openEvent("early"); settle()
        assertNull(vm.selectedEventId.value)
        vm.openWhereToWatch(early, SportsWhereToWatchPurpose.WATCH); settle()
        assertNull(vm.whereToWatch.value)
        assertFalse(vm.isEventModalOpen)
    }

    @Test fun `slate becoming empty or unavailable closes an open dialog`() {
        val vm = vm()
        vm.openEvent("late"); settle()
        slateFlow.value = slate()
        settle()
        assertNull(vm.selectedEventId.value)
        vm.openEvent("late"); settle()
        assertNull("not listed: nothing opens", vm.selectedEventId.value)
    }

    // ---- focus after the dialog closes ----

    @Test fun `focus returns to the opener while its game is listed, else to the nearest card at its place`() {
        val opener = SportsFocusTarget("events:nfl", "early", 1)
        assertTrue(SportsBrowseRestoration.returnToOpener(opener, setOf("late", "early")))
        assertTrue("no event card recorded: previous behaviour", SportsBrowseRestoration.returnToOpener(null, emptySet()))
        assertFalse(SportsBrowseRestoration.returnToOpener(opener, setOf("late", "later")))
        assertEquals("nearest card at the old index", 1, SportsBrowseRestoration.focusIndex(opener, listOf("a", "b", "c")))
        assertEquals("clamped to the row's end", 0, SportsBrowseRestoration.focusIndex(opener, listOf("a")))
        assertNull("emptied row: left to the screen", SportsBrowseRestoration.focusIndex(opener, emptyList()))
    }

    // ---- screen wiring (source) ----

    private fun src(rel: String) = listOf(File("src/main/java/tv/own/owntv/features/sports/$rel"), File("app/src/main/java/tv/own/owntv/features/sports/$rel"))
        .first { it.exists() }.readText()

    @Test fun `the screen closes orphans on Back and sends focus to the nearest card`() {
        val screen = src("SportsScreen.kt")
        assertTrue(screen.contains("BackHandler(enabled = orphanedDialog) { eventsVm.closeOrphanedModals() }"))
        assertTrue(screen.contains("if (SportsBrowseRestoration.returnToOpener(opener, listed)) {"))
        assertTrue(screen.contains("restorer.returnTarget = opener"))
        assertTrue(src("live/SportsEventUi.kt").contains("SportsRowFocusReturn(restorer, rowKey, keys, listState, requesters)"))
        // Device-found: clearing the target first recomposed the effect away and cancelled it before focusing.
        val ret = src("live/SportsBrowseRestoration.kt").substringAfter("fun SportsRowFocusReturn(").substringBefore("fun SportsRowFocusRestore(")
        assertTrue("the effect stays composed", ret.contains("LaunchedEffect(target) {") && !ret.contains("rowKey } ?: return"))
        assertTrue("target cleared only when the effect ends", ret.indexOf("finally {") in 1 until ret.indexOf("restorer.returnTarget = null"))
        assertTrue(ret.indexOf("requestFocus()") < ret.indexOf("restorer.returnTarget = null"))
        val vmSrc = src("live/SportsEventsViewModel.kt")
        assertTrue("every slate change reconciles the dialogs", vmSrc.contains("viewModelScope.launch { state.collect { closeOrphanedModals() } }"))
    }
    /**
     * Owner addendum 14 Dec 2026: a completed game opens Game Details (its Game stats) on OK, never a dead "no channels"
     * Where to Watch, for a backend final with `channels: []` and for a device (dev_) final alike; live games keep
     * Where to Watch.
     */
    @Test fun `OK on a completed game opens Game Details even with zero channels`() {
        val backendFinal = early.copy(channels = emptyList())
        val deviceFinal = GameCenterTestData.game(id = "dev_nhl_401802700", status = SportsEventStatus.FINAL, awayScore = "3", homeScore = "2")
        slateFlow.value = slate(backendFinal, deviceFinal, late, later)
        val vm = vm()
        for (final in listOf(backendFinal, deviceFinal)) {
            assertTrue(SportsEventsViewModel.okOpensGameDetails(final))
            vm.onEventOk(final); settle()
            assertEquals(final.id, vm.selectedEventId.value)
            assertNull("no Where to Watch for a completed game", vm.whereToWatch.value)
            assertTrue(vm.isEventModalOpen)
            vm.closeEvent(); settle()
        }
        vm.onEventOk(late); settle()
        assertEquals("a live game still opens Where to Watch", "late", vm.whereToWatch.value?.eventId)
        assertNull(vm.selectedEventId.value)
        // a game that went final since the card was drawn: the latest state decides
        vm.closeWhereToWatch(); settle()
        slateFlow.value = slate(backendFinal, deviceFinal, late.copy(status = SportsEventStatus.FINAL), later); settle()
        vm.onEventOk(late); settle()
        assertEquals("late", vm.selectedEventId.value)
        val screen = File("src/main/java/tv/own/owntv/features/sports/SportsScreen.kt").let { if (it.exists()) it else File("app/" + it.path) }.readText()
        assertTrue("single OK goes through onEventOk", screen.contains("eventsVm.onEventOk(event)"))
    }
}
