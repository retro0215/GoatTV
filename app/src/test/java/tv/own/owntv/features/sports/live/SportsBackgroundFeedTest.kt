package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * 4.6.7 Sports background initialization, device-feed side: saved fixtures restored without needless requests, the
 * first-fill signal the loader waits for, and background gating that pauses without dropping work. No network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsBackgroundFeedTest {
    private val second = 1_000L
    private val minute = 60 * second
    private val hour = 60 * minute
    private fun ms(iso: String) = Instant.parse(iso).toEpochMilli()

    // 17:58 ET Monday 14 Dec 2026: yesterday (13th), today (14th) and tomorrow (15th) in the window.
    private val at = ms("2026-12-14T22:58:00Z")
    private fun window(now: Long) = (now - 21 * hour) to (now + 51 * hour)

    private fun leagueOf(url: String) = EspnScoreboard.supportedLeagueIds.first {
        EspnScoreboard.url(EspnScoreboard.pathFor(it)!!, java.time.LocalDate.of(2026, 1, 1)).substringBefore("?") == url.substringBefore("?")
    }
    private fun day(url: String) = url.substringAfter("dates=").take(8)

    private class Counting(var gate: CompletableDeferred<Unit>? = null) : EspnTransport {
        val urls = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse {
            urls += url
            gate?.await()
            return EspnHttpResponse(200, null, """{"leagues":[],"events":[]}""")
        }
    }

    private class Disk(var days: List<SportsScoreCacheDay>) : SportsScoreCache {
        override fun load() = days
        override fun save(days: List<SportsScoreCacheDay>) { this.days = days }
        override fun clear() { days = emptyList() }
    }

    private fun game(id: String, league: String, start: Long, state: NativeMatchState) = NativeSportsMatch(
        id, league, start, state, null, NativeCompetitor("Home $id", null, "H$id", null), NativeCompetitor("Away $id", null, "A$id", null), start - hour,
    )

    @Test fun savedFixturesShowAtOnce_freshDaysAreNotAskedAgainUntilDue() = runBlocking {
        val disk = Disk(listOf(
            // Saved 10 min ago, games later today (interval 30 min): fresh, not asked again now.
            SportsScoreCacheDay("nba", "2026-12-14", at - 10 * minute, listOf(game("a", "nba", at + 5 * hour, NativeMatchState.PRE))),
            // Saved 2 h ago: due, asked.
            SportsScoreCacheDay("nba", "2026-12-15", at - 2 * hour, listOf(game("b", "nba", at + 20 * hour, NativeMatchState.PRE))),
            // A live game saved 5 min ago: its live pace (2 min) has passed, asked first.
            SportsScoreCacheDay("nhl", "2026-12-14", at - 5 * minute, listOf(game("c", "nhl", at - hour, NativeMatchState.IN))),
            // Older than the 36 h limit: ignored, asked.
            SportsScoreCacheDay("mlb", "2026-12-14", at - 37 * hour, listOf(game("d", "mlb", at + 2 * hour, NativeMatchState.PRE))),
        ))
        var clock = at
        val t = Counting()
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, active = { setOf("nba", "nhl", "mlb") },
            persist = { true }, scoreCache = disk, io = Dispatchers.Unconfined)
        val (from, to) = window(clock)
        val shown = f.matches(setOf("nba", "nhl", "mlb"), from, to)
        val asked = t.urls.map { leagueOf(it) to day(it) }
        assertTrue("saved games shown at once", shown.any { it.providerEventId == "a" })
        assertFalse("the expired day is not shown", shown.any { it.providerEventId == "d" })
        assertFalse("a fresh saved day is not asked again: $asked", ("nba" to "20261214") in asked)
        assertTrue(("nba" to "20261215") in asked)
        assertEquals("the live day leads", "nhl" to "20261214", asked.first())
        assertTrue(("mlb" to "20261214") in asked)
        // Once due (30 min after it was fetched), it is asked again.
        clock = at + 21 * minute
        val (from2, to2) = window(clock)
        f.matches(setOf("nba", "nhl", "mlb"), from2, to2)
        assertTrue(t.urls.map { leagueOf(it) to day(it) }.contains("nba" to "20261214"))
    }

    @Test fun theFirstFillSignalClearsOnceEveryActiveLeagueDayWasAsked() = runTest {
        val clock = { at + testScheduler.currentTime }
        val t = Counting()
        val f = EspnSportsStatusFeed(
            t, { true }, clock, EspnPollingPolicy::intervalMs, { emptySet() }, { true }, active = { setOf("nba", "nhl") },
            budget = EspnRequestBudget(6, 3), scheduled = true, dispatcher = StandardTestDispatcher(testScheduler),
        )
        assertTrue("pending until the scheduler has looked", f.fillPending)
        val (from, to) = window(clock())
        runCatching { f.matches(setOf("nba", "nhl"), from, to) }
        backgroundScope.launch { f.runScheduler() }
        advanceTimeBy(10 * second); runCurrent()
        assertTrue(f.fillPending)
        advanceTimeBy(2 * minute); runCurrent()
        assertEquals(6, t.urls.size)
        assertFalse(f.fillPending)
    }

    @Test fun backgroundGateClosed_noRequest_requestOnTheWireIsKept_reopenedGoesOnWithoutRepeats() = runTest {
        val clock = { at + testScheduler.currentTime }
        var loading = false
        val wire = CompletableDeferred<Unit>()
        val t = Counting(gate = wire)
        val f = EspnSportsStatusFeed(
            t, { true }, clock, EspnPollingPolicy::intervalMs, { emptySet() }, { loading }, active = { setOf("nba") },
            budget = EspnRequestBudget(6, 3), scheduled = true, dispatcher = StandardTestDispatcher(testScheduler),
        )
        val (from, to) = window(clock())
        runCatching { f.matches(setOf("nba"), from, to) }
        backgroundScope.launch { f.runScheduler() }
        advanceTimeBy(30 * second); runCurrent()
        assertEquals("nothing while closed (Sports hidden, or a video playing)", 0, t.urls.size)
        loading = true
        advanceTimeBy(2 * second); runCurrent()
        val first = t.urls.size
        assertTrue(first in 1..2)
        loading = false // a video starts while requests are on the wire
        advanceTimeBy(5 * second); runCurrent()
        wire.complete(Unit) // their answers arrive during the pause
        advanceTimeBy(30 * second); runCurrent()
        assertEquals("no new request during the pause", first, t.urls.size)
        loading = true
        advanceTimeBy(30 * second); runCurrent()
        val asked = t.urls.map(::day)
        assertEquals("every day asked once: the pause did not restart the queue", asked.size, asked.toSet().size)
        assertEquals(3, asked.size)
    }
}
