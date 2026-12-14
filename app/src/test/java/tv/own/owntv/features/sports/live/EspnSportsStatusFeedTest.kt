package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.time.Instant

/** The device-side ESPN feed with a fake transport serving SAVED responses. No network. */
class EspnSportsStatusFeedTest {

    private fun saved(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name.json")) { name }.readText()

    private val slateDay = Instant.parse("2026-02-14T23:00:00Z").toEpochMilli()
    private val from = slateDay - 18 * 3_600_000L
    private val to = slateDay + 48 * 3_600_000L

    private class FakeTransport(var answer: (String) -> EspnHttpResponse) : EspnTransport {
        val urls = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse { urls += url; return answer(url) }
    }

    private fun ok(body: String) = EspnHttpResponse(200, null, body)

    private fun feed(t: FakeTransport, now: () -> Long, allowed: () -> Boolean = { true }) =
        EspnSportsStatusFeed(t, allowed, now)

    private suspend fun EspnSportsStatusFeed.tryMatches(leagues: Set<String>): List<NativeSportsMatch>? =
        try { matches(leagues, from, to) } catch (_: IOException) { null }

    @Test fun networkGateOffMeansNoRequestAtAll() = runBlocking {
        val t = FakeTransport { fail("no request may be made"); error("") }
        assertEquals(emptyList<NativeSportsMatch>(), feed(t, { slateDay }, allowed = { false }).tryMatches(setOf("ncaab", "ncaaf")))
        assertTrue(t.urls.isEmpty())
    }

    @Test fun switchingOffDropsEarlierEspnDataAndMakesNoRequest() = runBlocking {
        val t = FakeTransport { ok(saved("scoreboard_ncaab_2026-02-14")) }
        var allowed = true
        var now = slateDay
        val f = feed(t, { now }, allowed = { allowed })
        assertEquals(4, f.matches(setOf("ncaab"), from, to).size)
        allowed = false // remote kill switch / gate off
        now += 1_000
        assertEquals(emptyList<NativeSportsMatch>(), f.matches(setOf("ncaab"), from, to)) // cached ESPN data not served
        assertEquals(2, t.urls.size) // one request per ESPN day: today and tomorrow (the window starts at 00:00 ET today)
        allowed = true // back on: the cache was dropped, so data only comes from new requests
        now += EspnSportsStatusFeed.MIN_INTERVAL_MS
        assertEquals(4, f.matches(setOf("ncaab"), from, to).size) // same games on every day's answer: kept once
        assertEquals(4, t.urls.size)
    }

    @Test fun parsesFiltersToTheWindowAndCachesPerLeague() = runBlocking {
        val t = FakeTransport { ok(saved("scoreboard_ncaab_2026-02-14")) }
        var now = slateDay
        val f = feed(t, { now })
        val first = f.matches(setOf("ncaab", "ncaaw"), from, to) // ncaaw: not an ESPN-layer league → never requested (WAS "epl")
        assertEquals(4, first.size)
        assertEquals(
            listOf("20260214", "20260215").map {
                "https://site.api.espn.com/apis/site/v2/sports/basketball/mens-college-basketball/scoreboard?dates=$it&groups=50"
            },
            t.urls,
        )
        now += 10_000
        assertEquals(4, f.matches(setOf("ncaab"), from, to).size)
        assertEquals(2, t.urls.size) // within MIN_INTERVAL_MS: served from the local cache
        now += EspnSportsStatusFeed.MIN_INTERVAL_MS
        f.matches(setOf("ncaab"), from, to)
        assertEquals(4, t.urls.size)
        // Outside the requested window → filtered out.
        assertTrue(f.matches(setOf("ncaab"), from + 10 * 86_400_000L, to + 10 * 86_400_000L).isEmpty())
    }

    @Test fun refusalStopsEveryRequestForTheRestOfTheSession() = runBlocking {
        var code = 200
        val t = FakeTransport { if (code == 200) ok(saved("scoreboard_ncaab_2026-02-14")) else EspnHttpResponse(code, null, "") }
        var now = slateDay
        val f = feed(t, { now })
        f.matches(setOf("ncaab"), from, to)
        code = 403
        now += EspnSportsStatusFeed.MIN_INTERVAL_MS
        assertEquals(4, f.matches(setOf("ncaab"), from, to).size) // refused → last good still shown
        assertTrue(f.refused)
        val after = t.urls.size
        code = 200
        now += EspnSportsStatusFeed.LAST_GOOD_MS + 1
        assertNull(f.tryMatches(setOf("ncaab", "nfl"))) // nothing fresh, last good too old → backend-only
        assertEquals(after, t.urls.size) // and never asked again, for any league
    }

    @Test fun rateLimitBacksOffAtLeastFiveMinutesOrRetryAfter() = runBlocking {
        var answer = EspnHttpResponse(429, 900, "")
        val t = FakeTransport { answer }
        var now = slateDay
        val f = feed(t, { now })
        assertNull(f.tryMatches(setOf("ncaab")))
        answer = ok(saved("scoreboard_ncaab_2026-02-14"))
        now += 6 * 60_000L
        assertNull(f.tryMatches(setOf("ncaab"))) // Retry-After 900 s still running
        assertEquals(1, t.urls.size)
        now = slateDay + 901_000L
        assertEquals(4, f.matches(setOf("ncaab"), from, to).size)
    }

    @Test fun oneFailingLeagueDoesNotHideTheOthers() = runBlocking {
        val t = FakeTransport { url ->
            when {
                "mens-college-basketball" in url -> ok(saved("scoreboard_ncaab_2026-02-14"))
                "football/nfl" in url -> throw IOException("timeout")
                else -> EspnHttpResponse(500, null, "")
            }
        }
        val ms = feed(t, { slateDay }).matches(setOf("ncaab", "nfl", "nba"), from, to)
        assertEquals(setOf("mens-college-basketball"), ms.map { it.leagueSlug }.toSet())
        assertEquals(6, t.urls.size) // 3 leagues x 2 days (today, tomorrow)
    }

    @Test fun updatedTimeMovesOnlyWhenTheGameChanges() = runBlocking {
        var body = saved("scoreboard_ncaab_2026-02-14")
        val t = FakeTransport { ok(body) }
        var now = slateDay
        val f = feed(t, { now })
        val a = f.matches(setOf("ncaab"), from, to).first { it.providerEventId == "401817516" }
        now += EspnSportsStatusFeed.MIN_INTERVAL_MS
        val b = f.matches(setOf("ncaab"), from, to).first { it.providerEventId == "401817516" }
        assertEquals(a.updatedAtMs, b.updatedAtMs)
        body = body.replace("\"score\": \"66\"", "\"score\": \"68\"")
        now += EspnSportsStatusFeed.MIN_INTERVAL_MS
        val c = f.matches(setOf("ncaab"), from, to).first { it.providerEventId == "401817516" }
        assertEquals("68", c.home.score); assertEquals(now, c.updatedAtMs)
    }

    // ---- OkHttp transport: what actually leaves the device -------------------------------------

    @Test fun transportSendsAnHonestAppUserAgentAndNothingAboutTheUser() = runBlocking {
        var captured: Request? = null
        // Mirrors the app's shared client: a default player-style UA for requests that set none.
        val shared = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val r = chain.request()
                chain.proceed(if (r.header("User-Agent").isNullOrBlank()) r.newBuilder().header("User-Agent", "VLC/3.0.20 LibVLC/3.0.20").build() else r)
            }
            .addInterceptor(Interceptor { chain ->
                captured = chain.request()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(saved("scoreboard_mlb_final").toResponseBody("application/json".toMediaType())).build()
            })
            .build()
        val ua = OkHttpEspnTransport.userAgent("GoatTV", "4.6.2")
        val transport = OkHttpEspnTransport(shared, ua, allowed = { true })
        val url = EspnScoreboard.url(EspnScoreboard.pathFor("mlb")!!, java.time.LocalDate.of(2026, 2, 14))
        val r = transport.get(url)
        assertEquals(200, r.code)
        val req = captured!!
        assertEquals("GoatTV/4.6.2 (Android; sports scores)", req.header("User-Agent"))
        assertEquals(setOf("User-Agent", "Accept"), req.headers.names())
        assertEquals(url, req.url.toString())
        assertEquals("site.api.espn.com", req.url.host)
        assertEquals(setOf("dates"), req.url.queryParameterNames)
        assertFalse(req.header("User-Agent")!!.contains("Mozilla") || req.header("User-Agent")!!.contains("VLC"))
    }
}
