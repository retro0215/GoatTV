package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * D2: Game stats keep the last good statistics of the SAME game while newer data loads, fails or arrives
 * without them (live to final), marked possibly delayed; never older over newer, never another game's;
 * device-derived data still leaves the moment the remote switch withdraws the device feed.
 * D1: the Game Center detail is observed in its own small scopes, never by the whole Sports screen.
 */
class GameStatsRetentionTest {

    private val box = listOf(
        GameCenterPlayerGroup(GameCenterSide.AWAY, "Starters", listOf("PTS"), listOf(GameCenterPlayerRow("A. Guard", listOf("12")))),
    )
    private val line = GameCenterLineScore(listOf("1", "2"), listOf("30", "20"), listOf("28", "25"))

    private fun detail(
        id: String = "evt",
        availability: GameCenterAvailability = GameCenterAvailability.AVAILABLE,
        phase: GameCenterPhase? = GameCenterPhase.LIVE,
        groups: List<GameCenterPlayerGroup> = box,
        lineScore: GameCenterLineScore? = line,
        refresh: Long? = 30_000L,
        fromDevice: Boolean = false,
    ) = GameCenterDetail(id, availability, refreshAfterMs = refresh, playerGroups = groups, lineScore = lineScore, phase = phase, fromDevice = fromDevice)

    private val cache = GameCenterSessionCache(clock = { 0L })

    @Test
    fun `pending or unavailable keeps the last stats, a live game's marked possibly delayed`() {
        cache.put(detail())
        val shown = cache.put(detail(availability = GameCenterAvailability.PENDING, groups = emptyList(), lineScore = null, refresh = 10_000L))
        assertEquals(GameCenterAvailability.AVAILABLE, shown.availability)
        assertEquals(box, shown.playerGroups)
        assertEquals(10_000L, shown.refreshAfterMs)
        assertTrue(shown.stale)
    }

    @Test
    fun `live to final without a box score yet keeps the live stats, marked, then takes the final ones`() {
        cache.put(detail())
        val finalNoStats = cache.put(detail(phase = GameCenterPhase.FINAL, groups = emptyList(), lineScore = null, refresh = 10_000L))
        assertEquals(GameCenterPhase.FINAL, finalNoStats.phase)
        assertEquals(box, finalNoStats.playerGroups)
        assertEquals(line, finalNoStats.lineScore)
        assertTrue("held statistics are marked", finalNoStats.stale)
        assertTrue(GameCenterPresentation.hasGameStats(finalNoStats))

        val finalBox = listOf(box[0].copy(rows = listOf(GameCenterPlayerRow("A. Guard", listOf("31")))))
        val complete = cache.put(detail(phase = GameCenterPhase.FINAL, groups = finalBox, refresh = null))
        assertEquals(finalBox, complete.playerGroups)
        assertFalse("fresh statistics are not marked", complete.stale)
    }

    @Test
    fun `an older state never replaces a newer one`() {
        cache.put(detail(phase = GameCenterPhase.FINAL, refresh = null))
        val lagging = detail(phase = GameCenterPhase.LIVE, groups = listOf(box[0].copy(rows = listOf(GameCenterPlayerRow("A. Guard", listOf("2"))))))
        val shown = cache.put(lagging)
        assertEquals(GameCenterPhase.FINAL, shown.phase)
        assertEquals(box, shown.playerGroups)
    }

    @Test
    fun `a complete newer answer replaces everything and is not marked`() {
        cache.put(detail())
        val newer = detail(groups = listOf(box[0].copy(rows = listOf(GameCenterPlayerRow("A. Guard", listOf("14"))))))
        assertEquals(newer, cache.put(newer))
    }

    @Test
    fun `never another game's stats`() {
        cache.put(detail(id = "evt_a"))
        val b = cache.put(detail(id = "evt_b", phase = GameCenterPhase.FINAL, groups = emptyList(), lineScore = null))
        assertTrue(b.playerGroups.isEmpty())
        assertNull(b.lineScore)
    }

    @Test
    fun `device stats are never held once the device feed is withdrawn`() {
        cache.put(detail(fromDevice = true))
        val backend = cache.put(detail(phase = GameCenterPhase.FINAL, groups = emptyList(), lineScore = null), deviceAllowed = false)
        assertTrue(backend.playerGroups.isEmpty())
        assertFalse(backend.fromDevice)

        cache.put(detail(id = "evt2", fromDevice = true))
        cache.dropDevice()
        assertNull(cache.get("evt2"))
    }

    @Test
    fun `held device stats carry the device mark onto the merged answer`() {
        cache.put(detail(fromDevice = true))
        val merged = cache.put(detail(phase = GameCenterPhase.FINAL, groups = emptyList(), lineScore = null))
        assertTrue(merged.fromDevice)
    }

    // --- controller: failures and withdrawal ---------------------------------------------------------------------

    private class Waits {
        private val gates = ArrayDeque<CompletableDeferred<Unit>>()
        val wait: suspend (Long) -> Unit = { val g = CompletableDeferred<Unit>(); gates.addLast(g); try { g.await() } finally { gates.remove(g) } }
        fun release() = gates.first().complete(Unit)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val waits = Waits()
    private val answers = ArrayDeque<GameCenterFetch>()
    private var allowed = true
    private val controller = SportsPreviewController(
        scope,
        source = { _ -> if (answers.size > 1) answers.removeFirst() else answers.first() },
        detailWait = waits.wait,
        clock = { 0L },
        deviceAllowed = { allowed },
    )

    @After
    fun tearDown() = scope.cancel()

    private fun shown() = (controller.detail.value as? GameCenterDetailState.Ready)?.detail

    @Test
    fun `a network failure keeps the stats on screen, marked possibly delayed`() {
        answers += GameCenterFetch.Loaded(detail())
        answers += GameCenterFetch.Failed()
        controller.onEventFocused(GameCenterTestData.game(id = "evt"))
        waits.release()
        assertFalse(shown()!!.stale)
        waits.release()
        assertEquals(box, shown()!!.playerGroups)
        assertTrue(shown()!!.stale)
    }

    @Test
    fun `withdrawal removes device stats from the screen at once and asks the backend again`() {
        answers += GameCenterFetch.Loaded(detail(fromDevice = true))
        controller.onEventFocused(GameCenterTestData.game(id = "evt"))
        waits.release()
        assertTrue(shown()!!.fromDevice)
        allowed = false
        answers.clear(); answers += GameCenterFetch.Loaded(detail(groups = emptyList(), lineScore = null))
        controller.onDeviceFeedWithdrawn()
        assertEquals(GameCenterDetailState.Pending("evt"), controller.detail.value)
        waits.release()
        assertTrue("backend answer only, nothing device-derived held", shown()!!.playerGroups.isEmpty())
        assertFalse(shown()!!.fromDevice)
    }

    @Test
    fun `withdrawal leaves backend stats alone`() {
        answers += GameCenterFetch.Loaded(detail())
        controller.onEventFocused(GameCenterTestData.game(id = "evt"))
        waits.release()
        val before = controller.detail.value
        controller.onDeviceFeedWithdrawn()
        assertEquals(before, controller.detail.value)
    }

    // --- D1 wiring (source) ---------------------------------------------------------------------------------------

    private fun src(rel: String) = listOf(File("src/main/java/tv/own/owntv/features/sports/$rel"), File("app/src/main/java/tv/own/owntv/features/sports/$rel"))
        .first { it.exists() }.readText()

    @Test
    fun `the Sports screen never observes Game Center detail itself`() {
        val screen = src("SportsScreen.kt")
        val outer = screen.substringAfter("fun SportsScreen(").substringBefore("\n@Composable")
        assertFalse("collected by the whole screen", outer.contains("gameCenterDetail.collectAsState"))
        assertTrue(outer.contains("WithGameCenterDetail(eventsVm)"))
        val host = screen.substringAfter("private fun WithGameCenterDetail(").substringBefore("\n}\n")
        assertTrue(host.contains("gameCenterDetail.collectAsStateWithLifecycle()"))
        // The preview player's state and arming change on every focus; only the driver and the pane observe them.
        assertFalse(outer.contains("previewEngine.state.collectAsState"))
        assertFalse(outer.contains("previewArmed.collectAsState"))
        val pane = screen.substringAfter("SportsPreviewPane(\n").substringBefore("\n}\n")
        assertTrue(pane.contains("val engineState by liveVm.previewEngine.state.collectAsStateWithLifecycle()"))
        val driver = screen.substringAfter("private fun SportsPreviewDriver(").substringBefore("\n}\n")
        assertTrue(driver.contains("val previewArmed by liveVm.previewArmed.collectAsStateWithLifecycle()"))
    }

    @Test
    fun `box score groups recompose on their own, keyed by identity`() {
        val ui = src("live/SportsGameStatsUi.kt")
        assertTrue(ui.contains("key(g.side, g.label) { BoxGroup(g) }"))
        assertTrue(ui.contains("private fun BoxGroup(g: GameCenterPlayerGroup)"))
    }

    @Test
    fun `the device path marks its answers and the view model wires withdrawal`() {
        assertTrue(src("live/EspnGameCenter.kt").contains("!= b) GameCenterFetch.Loaded(r.detail.copy(fromDevice = true))"))
        val vm = src("live/SportsEventsViewModel.kt")
        assertTrue(vm.contains("SportsDeviceFeedRemote.onDisabled(onDeviceFeedOff)"))
        assertTrue(vm.contains("SportsDeviceFeedRemote.removeOnDisabled(onDeviceFeedOff)"))
        assertTrue(vm.contains("deviceAllowed = SportsFeedFlags::network"))
    }
}
