package tv.own.owntv.features.sports.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BUG-022: the Game Center detail loop ran in an activity-scoped view model and kept asking the backend every
 * refresh interval after Sports left the screen or the app went to the background. Virtual time
 * (kotlinx-coroutines-test) stands in for the real clock; the backend is a synthetic source.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GameCenterVisibilityTest {

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val requests = mutableListOf<String>()
    private val source = GameCenterDetailSource { id ->
        requests += id
        GameCenterFetch.Loaded(GameCenterDetail(id, GameCenterAvailability.AVAILABLE, refreshAfterMs = REFRESH_MS))
    }
    private val controller = SportsPreviewController(scope, source)

    private fun focus(id: String) = controller.onEventFocused(GameCenterTestData.game(id = id, status = SportsEventStatus.LIVE))

    @Test fun `while visible a live event refreshes on the backend's schedule`() {
        focus("evt_a")
        scope.advanceTimeBy(SportsPreviewController.DETAIL_SETTLE_MS + 3 * REFRESH_MS + 1)
        assertEquals(4, requests.size)
    }

    @Test fun `hidden - no more requests for as long as Sports is away`() {
        focus("evt_a")
        scope.advanceTimeBy(SportsPreviewController.DETAIL_SETTLE_MS + REFRESH_MS + 1)
        val before = requests.size
        controller.onHidden()
        scope.advanceTimeBy(60 * 60_000L) // an hour of watching something else
        assertEquals(before, requests.size)
    }

    @Test fun `visible again - the cached detail shows at once and the loop resumes once, never twice`() {
        focus("evt_a")
        scope.advanceTimeBy(SportsPreviewController.DETAIL_SETTLE_MS + 1)
        controller.onHidden()
        scope.advanceTimeBy(5 * REFRESH_MS)
        controller.onVisible()
        controller.onVisible() // a second start signal (lifecycle + composition) adds nothing
        scope.runCurrent()
        assertTrue(controller.detail.value is GameCenterDetailState.Ready)
        val resumedAt = requests.size
        scope.advanceTimeBy(3 * REFRESH_MS + 1)
        assertEquals("one loop: one request per refresh interval", resumedAt + 3, requests.size)
    }

    @Test fun `repeated Sports navigation never stacks loops`() {
        focus("evt_a")
        repeat(10) {
            scope.advanceTimeBy(1_000)
            controller.onHidden()
            controller.onVisible()
        }
        val start = requests.size
        scope.advanceTimeBy(2 * REFRESH_MS + 1)
        assertTrue("got ${requests.size - start} in two intervals", requests.size - start <= 2)
    }

    @Test fun `a focus change while hidden asks nothing until Sports is back`() {
        controller.onHidden()
        focus("evt_b")
        scope.advanceTimeBy(10 * REFRESH_MS)
        assertTrue(requests.isEmpty())
        controller.onVisible()
        scope.advanceTimeBy(SportsPreviewController.DETAIL_SETTLE_MS + 1)
        assertEquals(listOf("evt_b"), requests)
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `wiring - the detail loop follows the slate loop's visible window`() {
        val vm = source("features/sports/live/SportsEventsViewModel.kt").substringAfter("suspend fun runWhileVisible()")
        assertTrue(vm.indexOf("preview.onVisible()") in 0 until vm.indexOf("loader.runForeground()"))
        assertTrue(vm.substringAfter("} finally {").trimStart().startsWith("preview.onHidden()"))
        assertTrue(source("features/sports/SportsScreen.kt").contains("repeatOnLifecycle(Lifecycle.State.STARTED) { eventsVm.runWhileVisible() }"))
    }

    private companion object {
        const val REFRESH_MS = 30_000L
    }
}
