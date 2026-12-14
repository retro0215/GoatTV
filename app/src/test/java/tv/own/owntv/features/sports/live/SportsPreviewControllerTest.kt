package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.sports.live.GameCenterTestData.detail

class SportsPreviewControllerTest {

    /** Detail source whose responses the test releases by hand (out of order, late, failing). */
    private class ManualSource : GameCenterDetailSource {
        val pending = LinkedHashMap<String, CompletableDeferred<GameCenterDetail?>>()
        val requested = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        /** null completes as "the backend has nothing" (UNAVAILABLE). */
        override suspend fun fetch(eventId: String): GameCenterFetch {
            requested += eventId
            val d = CompletableDeferred<GameCenterDetail?>().also { pending[eventId] = it }
            try {
                return GameCenterFetch.Loaded(d.await() ?: GameCenterDetail(eventId, GameCenterAvailability.UNAVAILABLE))
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled += eventId
                throw e
            }
        }
    }

    private fun ev(id: String, status: SportsEventStatus = SportsEventStatus.SCHEDULED) =
        GameCenterTestData.game(id = id, status = status)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val source = ManualSource()
    private val controller = SportsPreviewController(scope, source, detailWait = GameCenterTestData.skipSettleOnly)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `starts on channel video`() {
        assertEquals(SportsPreviewMode.ChannelVideo, controller.mode.value)
        assertEquals(GameCenterDetailState.Idle, controller.detail.value)
    }

    @Test
    fun `event focus shows Game Center immediately, before any detail`() {
        controller.onEventFocused(ev("evt_a"))
        assertEquals(SportsPreviewMode.EventGameCenter("evt_a"), controller.mode.value)
        assertEquals(GameCenterDetailState.Pending("evt_a"), controller.detail.value)
        source.pending.getValue("evt_a").complete(detail("evt_a"))
        assertEquals(GameCenterDetailState.Ready("evt_a", detail("evt_a")), controller.detail.value)
    }

    @Test
    fun `channel focus returns to channel video`() {
        controller.onEventFocused(ev("evt_a"))
        controller.onChannelFocused()
        assertEquals(SportsPreviewMode.ChannelVideo, controller.mode.value)
        assertEquals(listOf("evt_a"), source.cancelled) // obsolete detail work cancelled
    }

    @Test
    fun `rapid focus changes - only the last event's detail is shown, obsolete work cancelled`() {
        val ids = (1..12).map { "evt_$it" }
        ids.forEach { controller.onEventFocused(ev(it)) }
        assertEquals(SportsPreviewMode.EventGameCenter("evt_12"), controller.mode.value)
        assertEquals(ids.dropLast(1), source.cancelled)
        // A late response for an earlier card cannot overwrite the focused one.
        source.pending.getValue("evt_3").complete(detail("evt_3"))
        assertEquals(GameCenterDetailState.Pending("evt_12"), controller.detail.value)
        source.pending.getValue("evt_12").complete(detail("evt_12"))
        assertEquals("evt_12", controller.detail.value.eventId)
        assertTrue(controller.detail.value is GameCenterDetailState.Ready)
    }

    @Test
    fun `refocusing the same event does no new work`() {
        controller.onEventFocused(ev("evt_a"))
        controller.onEventFocused(ev("evt_a"))
        assertEquals(listOf("evt_a"), source.requested)
    }

    @Test
    fun `returning to an event whose detail is held reuses it`() {
        controller.onEventFocused(ev("evt_a"))
        source.pending.getValue("evt_a").complete(detail("evt_a"))
        controller.onChannelFocused()
        controller.onEventFocused(ev("evt_a"))
        assertEquals(listOf("evt_a"), source.requested)
        assertTrue(controller.detail.value is GameCenterDetailState.Ready)
    }

    @Test
    fun `no detail or a failing source - unavailable, the matchup still renders`() {
        controller.onEventFocused(ev("evt_a"))
        source.pending.getValue("evt_a").complete(null)
        assertEquals(GameCenterDetailState.Unavailable("evt_a"), controller.detail.value)

        val failing = SportsPreviewController(scope, source = { error("boom") }, detailWait = GameCenterTestData.skipSettleOnly)
        failing.onEventFocused(ev("evt_b"))
        assertEquals(GameCenterDetailState.Unavailable("evt_b"), failing.detail.value)
        assertEquals(SportsPreviewMode.EventGameCenter("evt_b"), failing.mode.value)
    }

    @Test
    fun `production source does no work and yields unavailable`() {
        val prod = SportsPreviewController(scope, GameCenterDetailSource.None, detailWait = GameCenterTestData.skipSettleOnly)
        prod.onEventFocused(ev("evt_a"))
        assertEquals(GameCenterDetailState.Unavailable("evt_a"), prod.detail.value)
    }

    @Test
    fun `without event channels the pane never leaves Game Center for video`() {
        controller.onEventFocused(ev("evt_live", SportsEventStatus.LIVE))
        controller.toggleEventVideo(ev("evt_live", SportsEventStatus.LIVE))
        assertFalse(controller.mode.value is SportsPreviewMode.EventVideo)
        assertEquals(3000L, SportsPreviewMode.EVENT_VIDEO_SETTLE_MS)
    }

    // ---- Game Stats priority (owner 14 Dec 2026) ----

    private fun holding(held: GameCenterDetail) = object : GameCenterDetailSource {
        override suspend fun fetch(eventId: String): GameCenterFetch = source.fetch(eventId)
        override fun cached(eventId: String): GameCenterDetail? = held.takeIf { it.eventId == eventId }
    }

    private val withStats = detail("evt_a").copy(lineScore = GameCenterLineScore.of(listOf("1", "2"), listOf("7", "3"), listOf("0", "14")))

    @Test
    fun `a detail the source still holds is shown at once and refreshed right after the settle`() {
        val c = SportsPreviewController(scope, holding(withStats), detailWait = GameCenterTestData.skipSettleOnly)
        c.onEventFocused(ev("evt_a"))
        val shown = c.detail.value as GameCenterDetailState.Ready
        assertEquals(withStats.lineScore, shown.detail.lineScore) // Game stats at once, before any answer
        assertEquals(listOf("evt_a"), source.requested) // and the fresh one is asked
        val fresh = withStats.copy(lineScore = GameCenterLineScore.of(listOf("1", "2", "3"), listOf("7", "3", "0"), listOf("0", "14", "3")))
        source.pending.getValue("evt_a").complete(fresh)
        assertEquals(fresh.lineScore, (c.detail.value as GameCenterDetailState.Ready).detail.lineScore)
    }

    @Test
    fun `opening Game Details asks again at once when its stats are still to come`() {
        controller.onEventFocused(ev("evt_a"))
        // A snapshot without Game stats, to be refreshed in 30 s (the old re-ask): the loop waits.
        source.pending.getValue("evt_a").complete(detail("evt_a").copy(refreshAfterMs = 30_000L))
        assertEquals(listOf("evt_a"), source.requested)
        controller.setModalOpen(true) { ev(it) }
        assertEquals(listOf("evt_a", "evt_a"), source.requested) // now, not 30 s later
        assertTrue(controller.detail.value is GameCenterDetailState.Ready) // what was shown stays meanwhile
    }

    @Test
    fun `opening Game Details with its stats shown asks nothing more`() {
        controller.onEventFocused(ev("evt_a"))
        source.pending.getValue("evt_a").complete(withStats.copy(refreshAfterMs = 30_000L))
        controller.setModalOpen(true) { ev(it) }
        assertEquals(listOf("evt_a"), source.requested)
    }
}
