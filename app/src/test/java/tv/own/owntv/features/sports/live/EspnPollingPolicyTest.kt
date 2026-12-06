package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Adaptive polling of the device-side ESPN feed: policy table, device budget, feed behaviour. No network. */
class EspnPollingPolicyTest {
    private val now = 1_800_000_000_000L
    private val min = 60_000L
    private val hour = 60 * min

    private fun m(state: NativeMatchState, startMs: Long) = NativeSportsMatch(
        providerEventId = "p$startMs$state", leagueSlug = "x", startTimeMs = startMs, state = state, detail = null,
        home = NativeCompetitor("A", null, null, null), away = NativeCompetitor("B", null, null, null), updatedAtMs = now,
    )

    private fun interval(vararg ms: NativeSportsMatch, inView: Boolean) = EspnPollingPolicy.intervalMs(ms.toList(), inView, now)

    // ---- policy table ------------------------------------------------------------------------------

    @Test fun liveLeague() {
        assertEquals(30_000L, interval(m(NativeMatchState.IN, now - hour), m(NativeMatchState.POST, now - 5 * hour), inView = true))
        assertEquals(120_000L, interval(m(NativeMatchState.IN, now - hour), inView = false))
        assertEquals(30_000L, interval(m(NativeMatchState.DELAYED, now - min), inView = true))
        assertEquals(30_000L, interval(m(NativeMatchState.PRE, now - 2 * min), inView = true)) // past its start: tip-off any moment
    }

    @Test fun startingSoonLaterAndQuiet() {
        assertEquals(60_000L, interval(m(NativeMatchState.PRE, now + 20 * min), inView = true))
        assertEquals(5 * min, interval(m(NativeMatchState.PRE, now + 20 * min), inView = false))
        assertEquals(15 * min, interval(m(NativeMatchState.PRE, now + 5 * hour), inView = true))
        assertEquals(30 * min, interval(m(NativeMatchState.PRE, now + 5 * hour), inView = false))
        assertEquals(hour, interval(m(NativeMatchState.POST, now - 3 * hour), inView = true))           // finished only
        assertEquals(hour, interval(m(NativeMatchState.PRE, now + 40 * hour), inView = false))          // nothing within 24 h
        assertEquals(hour, interval(m(NativeMatchState.PRE, now - 10 * hour), inView = true))           // stale PRE is not live
        assertEquals(hour, interval(m(NativeMatchState.POSTPONED, now + hour), inView = true))
        assertEquals(hour, EspnPollingPolicy.intervalMs(emptyList(), true, now))                         // no game: discovery only
    }

    @Test fun noAnswerYet() {
        assertEquals(20_000L, EspnPollingPolicy.intervalMs(null, true, now))
        assertEquals(60_000L, EspnPollingPolicy.intervalMs(null, false, now))
    }

    // ---- device budget ------------------------------------------------------------------------------

    @Test fun budgetIsSixAMinuteWithABurstOfThree() {
        val b = EspnRequestBudget(perMinute = 6, burst = 3)
        var t = now
        assertTrue(b.tryTake(t)); assertTrue(b.tryTake(t)); assertTrue(b.tryTake(t))
        assertFalse(b.tryTake(t))
        t += 9_999; assertFalse(b.tryTake(t))
        t += 1; assertTrue(b.tryTake(t)) // one token per 10 s
        // sustained: never more than 6 in any minute after the burst
        var taken = 0
        repeat(600) { t += 1_000; if (b.tryTake(t)) taken++ }
        assertEquals(60, taken) // 10 minutes -> 60
        t += 10 * min // idle: saves at most the burst
        assertEquals(3, (1..10).count { b.tryTake(t) })
    }

    // ---- the feed with adaptive polling ---------------------------------------------------------------

    private class Counting(val body: (String) -> String) : EspnTransport {
        val urls = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse { urls += url; return EspnHttpResponse(200, null, body(url)) }
    }

    private fun saved(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name.json")) { name }.readText()

    @Test fun nothingIsRequestedWhileSportsIsNotOnScreen() = runBlocking {
        val t = Counting { saved("scoreboard_ncaab_2026-02-14") }
        var visible = false
        val f = EspnSportsStatusFeed(t, { true }, { now }, EspnPollingPolicy::intervalMs, { emptySet() }, { visible }, EspnRequestBudget())
        runCatching { f.matches(setOf("ncaab"), now - 18 * hour, now + 48 * hour) }
        assertTrue(t.urls.isEmpty())
        visible = true
        runCatching { f.matches(setOf("ncaab"), now - 18 * hour, now + 48 * hour) }
        assertEquals(1, t.urls.size)
    }

    @Test fun theLeagueInViewAsksFirstAndTheBudgetCapsEveryRefresh() = runBlocking {
        val t = Counting { "{\"events\":[]}" }
        var clock = now
        val all = setOf("ncaaf", "ncaab", "nfl", "nba", "wnba", "nhl", "mlb")
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, { setOf("nhl") }, { true }, EspnRequestBudget(6, 3))
        runCatching { f.matches(all, clock - 18 * hour, clock + 48 * hour) }
        assertEquals(3, t.urls.size) // burst of 3, not 7
        assertTrue(t.urls.first().contains("hockey/nhl"))
        // 10 minutes of refreshes every 30 s: <= 3 + 6/min, and quiet leagues (no games) are not re-asked within the hour
        repeat(20) { clock += 30_000; runCatching { f.matches(all, clock - 18 * hour, clock + 48 * hour) } }
        assertTrue(t.urls.size <= 3 + 6 * 10)
        assertEquals(7, t.urls.size) // each league once: no games -> 60-min discovery interval
    }

    // ---- wiring (source check; build gates are off in unit-test builds) -------------------------------------

    @Test fun productionWiringUsesTheAdaptivePolicy() {
        val flags = File("src/main/java/tv/own/owntv/features/sports/live/SportsFeedFlags.kt").readText()
        assertTrue(flags.contains("interval = EspnPollingPolicy::intervalMs"))
        assertTrue(flags.contains("visible = { SportsFeedFocus.visible }"))
        assertTrue(flags.contains("budget = EspnRequestBudget(perMinute = 6, burst = 3)"))
        val vm = File("src/main/java/tv/own/owntv/features/sports/live/SportsEventsViewModel.kt").readText()
        assertTrue(vm.contains("SportsFeedFocus.visible = true") && vm.contains("SportsFeedFocus.visible = false"))
        assertTrue(vm.indexOf("SportsFeedFocus.visible = false") > vm.indexOf("} finally {"))
    }
}
