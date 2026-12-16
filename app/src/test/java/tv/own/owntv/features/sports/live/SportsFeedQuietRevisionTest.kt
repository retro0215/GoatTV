package tv.own.owntv.features.sports.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 4.6.6 perf fix 2: a device ESPN answer that changes nothing (same games, same calendars, the answer it replaces still
 * served) is stored but not announced through [EspnSportsStatusFeed.revision]: each announcement is a full overlay pass
 * on the Sports screen. A changed answer is still announced at once. Virtual time, no network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsFeedQuietRevisionTest {
    private val sec = 1_000L
    private val min = 60 * sec
    private val hour = 60 * min
    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()

    /** NFL: today (8 Dec) holds one live game with [score]; other days hold no games (zero-game answers). */
    private class Nfl(var score: String) : EspnTransport {
        val urls = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse {
            urls += url
            kotlinx.coroutines.delay(300)
            val body = if (url.substringAfter("dates=").take(8) != "20261208") "{\"events\":[]}" else
                """{"events":[{"id":"1","date":"2026-12-08T14:30Z","competitions":[{"date":"2026-12-08T14:30Z",""" +
                    """"status":{"type":{"name":"STATUS_IN_PROGRESS","state":"in","completed":false}},""" +
                    """"competitors":[{"homeAway":"home","type":"team","score":"$score","team":{"id":"h1","displayName":"Home 1"}},""" +
                    """{"homeAway":"away","type":"team","score":"3","team":{"id":"a1","displayName":"Away 1"}}]}]}]}"""
            return EspnHttpResponse(200, null, body)
        }
    }

    private fun TestScope.feed(t: EspnTransport, start: Long, active: Set<String>?): Pair<EspnSportsStatusFeed, () -> Long> {
        val clock = { start + testScheduler.currentTime }
        val cfg = SportsFeedConfig.DEFAULT
        val f = EspnSportsStatusFeed(
            t, { true }, clock, { m, v, n -> cfg.intervalMs(m, v, n) }, { emptySet() }, { true }, access = EspnAccess(EspnRequestBudget(6, 3)),
            active = { active }, config = { cfg }, scheduled = true, dispatcher = StandardTestDispatcher(testScheduler),
        )
        return f to clock
    }

    @Test fun unchangedAndZeroGameAnswersAreNotAnnounced_aChangedScoreIs() = runTest {
        val t = Nfl(score = "7")
        val (f, clock) = feed(t, ms("2026-12-08T15:00:00Z"), setOf("nfl"))
        suspend fun read() = runCatching { f.matches(setOf("nfl"), clock() - 21 * hour, clock() + 51 * hour) }.getOrDefault(emptyList())
        read()
        backgroundScope.launch { f.runScheduler() }
        advanceTimeBy(1 * min); runCurrent()
        assertEquals("yesterday, today, tomorrow asked once: ${t.urls}", 3, t.urls.size)
        val first = f.revision!!.value
        assertEquals("every first answer (the zero-game ones too) is announced", 3L, first)

        advanceTimeBy(12 * min); runCurrent()
        assertTrue("the live day was asked again: ${t.urls.size}", t.urls.size >= 6)
        assertEquals("unchanged answers are not announced", first, f.revision!!.value)
        assertEquals("7", read().single().home.score)

        t.score = "14"
        advanceTimeBy(3 * min); runCurrent()
        assertTrue("a changed score is announced", f.revision!!.value > first)
        assertEquals("14", read().single().home.score)
    }

    // ---- soccer look-ahead (SOC-LOOKAHEAD-001) ----

    private fun res(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name")) { name }.readText()

    /** The recorded eng.1 answer (its match-day calendar) with games moved to [day], or none. */
    private fun epl(day: String?): String {
        val root = JSONObject(res("backend/soccer_epl_matchday_final.json"))
        val src = root.getJSONArray("events")
        val events = JSONArray()
        if (day != null) for (i in 0 until src.length()) {
            val e = JSONObject(src.getJSONObject(i).toString())
            val at = "${day}T20:00Z"
            e.put("id", "9${day.replace("-", "")}$i").put("date", at)
            val c = e.getJSONArray("competitions").getJSONObject(0)
            c.put("date", at).put("status", JSONObject().put("type", JSONObject().put("name", "STATUS_SCHEDULED").put("state", "pre").put("completed", false)))
            events.put(e)
        }
        return root.put("events", events).toString()
    }

    private inner class Soccer : EspnTransport {
        val asked = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse {
            val d = url.substringAfter("dates=").take(8)
            asked += d
            val iso = "${d.take(4)}-${d.substring(4, 6)}-${d.substring(6)}"
            return EspnHttpResponse(200, null, epl(iso.takeIf { it == "2026-12-19" || it == "2026-12-26" }))
        }
    }

    @Test fun anUnchangedLookAheadAnswerIsNotAnnounced() = runTest {
        val t = Soccer()
        val (f, clock) = feed(t, ms("2026-12-15T15:00:00Z"), emptySet())
        val from = { clock() - SportsSlateLogic.DEVICE_FINAL_LOOKBACK_MS - SportsStatusOverlay.START_TOLERANCE_MS }
        val to = { clock() + SportsSlateLogic.EXTENDED_WINDOWS.getValue("soccer") + SportsStatusOverlay.START_TOLERANCE_MS }
        suspend fun read() = runCatching { f.matches(setOf("epl"), from(), to()) }.getOrDefault(emptyList())
        read()
        backgroundScope.launch { f.runScheduler() }
        advanceTimeBy(5 * min); runCurrent()
        read() // the look-ahead days are known now
        advanceTimeBy(5 * min); runCurrent()
        assertTrue("look-ahead asked: ${t.asked}", "20261219" in t.asked)
        val before = f.revision!!.value
        val askedBefore = t.asked.count { it == "20261219" }
        advanceTimeBy(70 * min); runCurrent()
        assertTrue("the look-ahead day was asked again: ${t.asked}", t.asked.count { it == "20261219" } > askedBefore)
        assertEquals("nothing changed: no announcement", before, f.revision!!.value)
        assertTrue(read().any { EspnScoreboard.espnDay(it.startTimeMs).toString() == "2026-12-19" })
    }
}
