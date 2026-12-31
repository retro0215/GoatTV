package tv.own.owntv.features.sports.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.sports.live.SportsFixtures.event
import java.io.File
import java.util.concurrent.Executors

/**
 * 4.6.6 perf fix 5: the event rows are computed by the view model off the main thread ([SportsSectionsPipeline]) with
 * exactly the output the screen computed in composition, re-checked when the next game could expire.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsSectionsPipelineTest {
    private val t0 = SportsApiParser.parseIsoUtcMs("2026-10-04T18:00:00Z")!!
    private val titles = SportsSectionTitles("Popular", mapOf("soccer" to "Soccer", "mma" to "MMA", "boxing" to "Boxing"))

    private fun slate(vararg events: org.json.JSONObject, now: Long = t0): SportsSlate {
        val ids = events.map { it.getString("id") }
        return SportsSlateLogic.fromHome(SportsApiParser.parseHome(SportsFixtures.home(events.toList(), ids.take(2)))!!, now, null)
    }

    private val live = event("evt_live", status = "LIVE", start = "2026-10-04T17:00:00Z", statusDetail = "Q2")
    private val later = event("evt_later", league = "nhl", start = "2026-10-05T00:00:00Z")
    private val done = event("evt_done", league = "ncaaf", status = "FINAL", start = "2026-10-04T12:00:00Z")

    /** What the screen computed in composition before 4.6.6 (SportsScreen, SportsEventsArea). */
    private fun screenSections(slate: SportsSlate, query: String, now: Long) = SportsSlateLogic.sections(
        slate, query, titles.popular, titles.sports, nowMs = now, includeEmptyLeagues = query.isBlank(),
    )

    @Test fun theRowsAreExactlyTheScreensForEveryQuery() = runTest {
        val s = slate(live, later, done)
        val state = MutableStateFlow<SportsLiveState>(SportsLiveState.Content(s, stale = false))
        val query = MutableStateFlow("")
        val out = MutableStateFlow<SportsReadySections?>(null)
        backgroundScope.launch {
            SportsSectionsPipeline.sections(state, query, MutableStateFlow(titles), StandardTestDispatcher(testScheduler)) { t0 }.collect { out.value = it }
        }
        runCurrent()
        for (q in listOf("", "eagles", "nhl", "zzz", "  ")) {
            query.value = q; runCurrent()
            val ready = out.value!!
            assertEquals(q, ready.query)
            assertSame(s, ready.slate)
            assertEquals(screenSections(s, q, t0), ready.sections)
            assertEquals(SportsSectionsPipeline.build(s, q, titles, t0), ready.sections)
        }
    }

    @Test fun nullWithoutTitlesOrSlate_andTheStaleFlagAloneRecomputesNothing() = runTest {
        val s = slate(live, later)
        val state = MutableStateFlow<SportsLiveState>(SportsLiveState.Loading)
        val titlesFlow = MutableStateFlow<SportsSectionTitles?>(null)
        var builds = 0
        val out = mutableListOf<SportsReadySections?>()
        backgroundScope.launch {
            SportsSectionsPipeline.sections(state, MutableStateFlow(""), titlesFlow, StandardTestDispatcher(testScheduler)) { builds++; t0 }.collect { out += it }
        }
        runCurrent()
        assertNull(out.last())
        state.value = SportsLiveState.Content(s, stale = false); runCurrent()
        assertNull("no titles yet", out.last())
        titlesFlow.value = titles; runCurrent()
        assertEquals(screenSections(s, "", t0), out.last()!!.sections)
        val before = out.size
        state.value = SportsLiveState.Content(s, stale = true); runCurrent()
        assertEquals("same slate object: no new rows", before, out.size)
        assertTrue(builds > 0)
    }

    @Test fun theRowsAreRecheckedWhenTheNextGameCouldExpire_alsoOnAFrozenSlate() = runTest {
        // A live NFL game with no update for hours on a frozen (offline) slate: it leaves the rows when it expires.
        val frozen = slate(event("evt_stuck", status = "LIVE", start = "2026-10-04T13:00:00Z", updated = "2026-10-04T14:00:00.000Z"), later, now = t0)
        var now = t0
        val out = mutableListOf<SportsReadySections?>()
        backgroundScope.launch {
            SportsSectionsPipeline.sections(
                MutableStateFlow(SportsLiveState.Content(frozen, stale = true)), MutableStateFlow(""), MutableStateFlow(titles),
                StandardTestDispatcher(testScheduler),
            ) { now + testScheduler.currentTime }.collect { out += it }
        }
        runCurrent()
        assertEquals(screenSections(frozen, "", now), out.last()!!.sections)
        val initial = out.last()!!.sections
        repeat(20) {
            val wait = SportsSlateLogic.nextExpiryCheckDelayMs(frozen, now + testScheduler.currentTime)
            val before = out.size
            advanceTimeBy(wait); runCurrent()
            assertEquals("re-checked on its own after $wait ms", before + 1, out.size)
            assertEquals(screenSections(frozen, "", now + testScheduler.currentTime), out.last()!!.sections)
        }
        assertEquals(initial, screenSections(frozen, "", now))
    }

    @Test fun theWorkRunsOnTheGivenDispatcher() = runBlocking {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "sports-sections-test") }
        try {
            var thread: String? = null
            val ready = SportsSectionsPipeline.sections(
                MutableStateFlow(SportsLiveState.Content(slate(live, later), stale = false)), MutableStateFlow(""), MutableStateFlow(titles),
                executor.asCoroutineDispatcher(),
            ) { thread = Thread.currentThread().name.substringBefore(" @"); t0 }.filterNotNull().first()
            assertEquals("sports-sections-test", thread)
            assertEquals(screenSections(ready.slate, "", t0), ready.sections)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun wiring_theViewModelRunsItOnDefaultAndTheScreenUsesIt() {
        fun src(rel: String) = listOf(File("src/main/java/tv/own/owntv/$rel"), File("app/src/main/java/tv/own/owntv/$rel")).first { it.exists() }.readText()
        val vm = src("features/sports/live/SportsEventsViewModel.kt")
        assertTrue(vm.contains("SportsSectionsPipeline.sections(state, query, sectionTitles, kotlinx.coroutines.Dispatchers.Default, System::currentTimeMillis)"))
        val screen = src("features/sports/SportsScreen.kt")
        assertTrue(screen.contains("val eventSections = readySections?.sections ?: remember(state.slate, query, sectionTitles) {"))
        assertTrue(screen.contains("onSectionTitles = eventsVm::setSectionTitles,"))
        assertTrue("no per-composition sections call left", !screen.contains("SportsSlateLogic.sections("))
    }
}
