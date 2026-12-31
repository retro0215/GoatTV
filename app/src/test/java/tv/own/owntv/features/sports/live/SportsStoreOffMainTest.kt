package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.sports.live.SportsFixtures.event
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * 4.6.6 perf fix 1: the store's refresh and device-update work (overlay, pairing, discovery, team directory, slate merge)
 * runs on the injected work dispatcher, never on the caller's (main) thread, with results identical to the old path.
 */
class SportsStoreOffMainTest {

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, WORKER) }
    private val worker = executor.asCoroutineDispatcher()

    @After fun tearDown() { executor.shutdownNow() }

    private class RecordingApi(private val changed: List<SportsEvent>) : SportsApi {
        val threads = mutableListOf<String>()
        var gate: CompletableDeferred<Unit>? = null
        var failHome = false
        // Without the " @coroutine#n" suffix the coroutines debug agent adds to thread names.
        private fun record(what: String) { threads += what + "@" + Thread.currentThread().name.substringBefore(" @") }
        private fun home(ids: List<String>) = SportsApiResult.Success(SportsApiParser.parseHome(SportsFixtures.home(ids.map { event(it) }, ids))!!)

        override suspend fun home(): SportsApiResult<SportsHomePayload> {
            record("home")
            if (failHome) return SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
            gate?.await()
            return home(listOf("evt_a", "evt_b"))
        }
        override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> {
            record("since")
            return SportsApiResult.Success(SportsApiParser.parseEventsPage(SportsFixtures.page(listOf(event("evt_c"))))!!)
        }
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> {
            record("sport")
            return SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
        }
        override suspend fun deviceUpdate(): SportsDeviceUpdate? { record("device"); return SportsDeviceUpdate.Events(changed) }
    }

    private val t0 = SportsApiParser.parseIsoUtcMs("2026-10-02T12:00:00Z")!!
    private val live = SportsFixtures.parsed(event("evt_a", status = "LIVE", statusDetail = "Q2 4:10", updated = "2026-10-02T12:01:00.000Z"))

    private suspend fun run(work: CoroutineContext): Pair<RecordingApi, List<SportsLiveState>> {
        val api = RecordingApi(listOf(live))
        var clock = t0
        val store = SportsLiveStore(api, clock = { clock }, work = work)
        val states = mutableListOf<SportsLiveState>()
        store.refresh(); states += store.state.value
        clock += 30_000
        assertFalse(store.applyDeviceUpdate()); states += store.state.value
        store.refresh(); states += store.state.value
        return api to states
    }

    @Test fun `refresh and device updates run on the work dispatcher with identical results`() = runBlocking {
        val caller = Thread.currentThread().name.substringBefore(" @")
        val (offMain, offStates) = run(worker)
        val (inline, inlineStates) = run(EmptyCoroutineContext)
        assertTrue(offMain.threads.toString(), offMain.threads.isNotEmpty() && offMain.threads.all { it.endsWith("@$WORKER") })
        assertTrue(inline.threads.all { it.endsWith("@$caller") })
        assertEquals(inline.threads.map { it.substringBefore('@') }, offMain.threads.map { it.substringBefore('@') })
        assertEquals(inlineStates, offStates)
        val shown = (offStates[1] as SportsLiveState.Content).slate.eventsById.getValue("evt_a")
        assertEquals(SportsEventStatus.LIVE, shown.status)
    }

    @Test fun `the lock is held as soon as a refresh starts - Retry never starts a second one`() = runBlocking {
        val api = RecordingApi(emptyList())
        val store = SportsLiveStore(api, clock = { t0 }, work = worker)
        api.failHome = true
        store.refresh() // one failure: refreshNowIfFailing would refresh now
        api.failHome = false
        val gate = CompletableDeferred<Unit>().also { api.gate = it }
        val job = launch { store.refresh() }
        yield() // the refresh starts and takes the lock on this thread before its work moves to the worker
        assertFalse(store.refreshNowIfFailing())
        gate.complete(Unit)
        job.join()
        assertEquals(2, api.threads.count { it.startsWith("home") })
        assertTrue(store.state.value is SportsLiveState.Content)
    }

    @Test fun `production wiring passes Dispatchers Default`() {
        val module = listOf(File("src/main/java/tv/own/owntv/di/DataModule.kt"), File("app/src/main/java/tv/own/owntv/di/DataModule.kt"))
            .first { it.exists() }.readText()
        assertTrue(module.contains("work = kotlinx.coroutines.Dispatchers.Default,"))
    }

    private companion object {
        const val WORKER = "sports-work-test"
    }
}
