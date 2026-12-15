package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Remote Sports configuration (`deviceFeed.config`): strict validation, local defaults for anything unusable, and
 * the guarantee that a remote value can only keep or reduce device ESPN traffic (rate, intervals, leagues).
 */
class SportsFeedConfigTest {
    private val min = 60_000L
    private val hour = 60 * min

    @After fun tearDown() = SportsDeviceFeedRemote.reset()

    private fun cfg(json: String) = SportsFeedConfig.parse(JSONObject(json))

    @Test fun missingUnknownOrUnversionedConfigKeepsEveryDefault() {
        assertEquals(SportsFeedConfig.DEFAULT, SportsFeedConfig.parse(null))
        assertEquals(SportsFeedConfig.DEFAULT, cfg("""{"perMinute":2}""")) // no version
        assertEquals(SportsFeedConfig.DEFAULT, cfg("""{"version":2,"perMinute":2}"""))
        assertEquals(SportsFeedConfig.DEFAULT, cfg("""{"version":"1","perMinute":2}"""))
    }

    @Test fun theRateCanOnlyBeLowered() {
        assertEquals(2, cfg("""{"version":1,"perMinute":2}""").perMinute)
        assertEquals(6, cfg("""{"version":1,"perMinute":12}""").perMinute) // above the ceiling: default
        assertEquals(6, cfg("""{"version":1,"perMinute":0}""").perMinute)
        assertEquals(6, cfg("""{"version":1,"perMinute":"2"}""").perMinute) // wrong type
        assertEquals(6, cfg("""{"version":1,"perMinute":2.5}""").perMinute)
        assertEquals(1, cfg("""{"version":1,"burst":1}""").burst)
        assertEquals(3, cfg("""{"version":1,"burst":5}""").burst)
    }

    @Test fun intervalsCanOnlyBeLengthened() {
        assertEquals(EspnPollingPolicy.LIVE_MS, cfg("""{"version":1,"liveMs":5000}""").liveMs) // shorter than default
        assertEquals(EspnPollingPolicy.LIVE_IN_VIEW_MS, cfg("""{"version":1,"liveInViewMs":20000}""").liveInViewMs)
        assertEquals(180_000L, cfg("""{"version":1,"liveMs":180000}""").liveMs)
        assertEquals(EspnPollingPolicy.QUIET_MS, cfg("""{"version":1,"quietMs":999999999999}""").quietMs) // above 6 h
        assertEquals(2 * hour, cfg("""{"version":1,"quietMs":7200000}""").quietMs)
        assertEquals(EspnSportsStatusFeed.INACTIVE_INTERVAL_MS, cfg("""{"version":1,"inactiveMs":60000}""").inactiveMs)
        // every field of the default table is at least its local default, whatever is sent
        val all = listOf("liveInViewMs", "liveMs", "soonInViewMs", "soonMs", "laterInViewMs", "laterMs", "quietMs", "noDataInViewMs", "noDataMs")
        val c = cfg("""{"version":1,${all.joinToString(",") { "\"$it\":1" }}}""")
        assertEquals(SportsFeedConfig.DEFAULT, c)
    }

    @Test fun leagueListsAcceptOnlySupportedIds() {
        assertEquals(listOf("nba", "nfl"), cfg("""{"version":1,"leaguePriority":["nba","nfl","nba"]}""").leaguePriority)
        assertEquals(emptyList<String>(), cfg("""{"version":1,"leaguePriority":["nba","ncaaw"]}""").leaguePriority) // unknown id (WAS "epl", supported since 14 Dec 2026)
        assertEquals(setOf("wnba", "mlb"), cfg("""{"version":1,"disabledLeagues":["wnba","mlb"]}""").disabledLeagues)
        assertEquals(emptySet<String>(), cfg("""{"version":1,"disabledLeagues":["wnba",3]}""").disabledLeagues)
        assertEquals(emptySet<String>(), cfg("""{"version":1,"disabledLeagues":"wnba"}""").disabledLeagues)
        val c = cfg("""{"version":1,"includeTomorrow":false,"todayFirst":false,"includeInactive":"no"}""")
        assertFalse(c.includeTomorrow); assertFalse(c.todayFirst); assertTrue(c.includeInactive) // "no" is not a boolean
    }

    @Test fun theBudgetNeverExceedsItsCeilingWhateverTheLimitsSay() {
        var limits = 60 to 30
        val b = EspnRequestBudget(6, 3, limits = { limits })
        var t = 0L
        assertEquals(3, (1..10).count { b.tryTake(t) })
        var taken = 0
        repeat(600) { t += 1_000; if (b.tryTake(t)) taken++ }
        assertEquals(60, taken) // still 6 a minute
        limits = 2 to 1
        t += 10 * min
        assertEquals(1, (1..10).count { b.tryTake(t) }) // a lowered burst applies at once
        taken = 0
        repeat(600) { t += 1_000; if (b.tryTake(t)) taken++ }
        assertEquals(20, taken) // lowered to 2 a minute
        assertEquals(Long.MAX_VALUE, b.millisUntilToken(t, keep = 1)) // burst 1 cannot keep one back
        limits = 6 to 3
        assertEquals(0L, EspnRequestBudget(6, 3).millisUntilToken(0L))
        val drained = EspnRequestBudget(6, 3)
        repeat(3) { drained.tryTake(0L) }
        assertEquals(10_000L, drained.millisUntilToken(0L)) // one token every 10 s
        assertEquals(20_000L, drained.millisUntilToken(0L, keep = 1))
    }

    @Test fun aThrowingLimitsSourceFallsBackToTheCeiling() {
        val b = EspnRequestBudget(6, 3, limits = { error("boom") })
        assertEquals(3, (1..10).count { b.tryTake(0L) })
    }

    @Test fun theGrantCarriesSettingsOnlyForItsLifetime() {
        var now = 1_000L
        SportsDeviceFeedRemote.reset { now }
        val c = SportsFeedConfig(perMinute = 3)
        SportsDeviceFeedRemote.update(SportsDeviceFeedGrant(120_000, c))
        assertEquals(c, SportsDeviceFeedRemote.config())
        now += 121_000
        assertEquals(SportsFeedConfig.DEFAULT, SportsDeviceFeedRemote.config()) // expired: local defaults
        SportsDeviceFeedRemote.update(SportsDeviceFeedGrant(120_000, c))
        SportsDeviceFeedRemote.update(null) // withdrawn
        assertEquals(SportsFeedConfig.DEFAULT, SportsDeviceFeedRemote.config())
        assertFalse(SportsDeviceFeedRemote.allowed())
    }

    @Test fun configNeverGrantsAndAnInvalidConfigKeepsTheGrant() {
        fun grant(body: String) = SportsApiParser.parseDeviceFeed(JSONObject(body))
        // enabled:false stays off whatever the config says
        assertNull(grant("""{"deviceFeed":{"enabled":false,"issuedAt":"2026-12-08T15:00:00Z","expiresAt":"2026-12-08T15:02:00Z","config":{"version":1}}}"""))
        // a valid grant with an unusable config is still a grant, with local defaults
        val g = grant("""{"deviceFeed":{"enabled":true,"issuedAt":"2026-12-08T15:00:00Z","expiresAt":"2026-12-08T15:02:00Z","config":"fast"}}""")
        assertNotNull(g); assertEquals(SportsFeedConfig.DEFAULT, g!!.config); assertEquals(120_000L, g.lifetimeMs)
        val parsed = grant("""{"deviceFeed":{"enabled":true,"issuedAt":"2026-12-08T15:00:00Z","expiresAt":"2026-12-08T15:02:00Z","config":{"version":1,"perMinute":4}}}""")
        assertEquals(4, parsed!!.config.perMinute)
        // the lifetime cap is unchanged by a config
        assertNull(grant("""{"deviceFeed":{"enabled":true,"issuedAt":"2026-12-08T15:00:00Z","expiresAt":"2026-12-08T16:00:00Z","config":{"version":1}}}"""))
    }

    // ---- league enablement --------------------------------------------------------------------------------------

    private class Counting(val body: (String) -> String = { "{\"events\":[]}" }) : EspnTransport {
        val urls = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse { urls += url; return EspnHttpResponse(200, null, body(url)) }
    }

    @Test fun aDisabledLeagueIsNeverAskedForScoreboards() = runBlocking {
        val now = java.time.Instant.parse("2026-12-08T15:00:00Z").toEpochMilli()
        val t = Counting()
        val config = SportsFeedConfig(disabledLeagues = setOf("nba"))
        val f = EspnSportsStatusFeed(t, { true }, { now }, config = { config })
        runCatching { f.matches(setOf("nba", "nhl"), now - 18 * hour, now + 48 * hour) }
        assertTrue(t.urls.isNotEmpty())
        assertTrue(t.urls.none { it.contains("basketball/nba") })
    }

    @Test fun aDisabledLeagueIsNeverAskedForGameCenterSummaries() = runBlocking {
        val t = Counting()
        val c = EspnSummaryClient(t, EspnAccess(), networkAllowed = { true }, clock = { 0L }, settle = {}, leagueAllowed = { it != "nba" })
        val r = c.summary(SportsEspnRefs.Ref("nba", "401", NativeMatchState.IN, 0L), "evt_1")
        assertEquals(EspnSummaryClient.Result.None, r)
        assertTrue(t.urls.isEmpty())
    }

    @Test fun productionWiringReadsTheGrantsSettings() {
        val flags = java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsFeedFlags.kt").readText()
        assertTrue(flags.contains("config = SportsDeviceFeedRemote::config"))
        assertTrue(flags.contains("leagueAllowed = { SportsDeviceFeedRemote.config().allows(it) }"))
        assertTrue(flags.contains("private fun remoteLimits(): Pair<Int, Int> = SportsDeviceFeedRemote.config().let { it.perMinute to it.burst }"))
    }

    /** SOC-LOOKAHEAD-001: soccer look-ahead settings (optional, bounded, 0 = the 4.6.5 behaviour). */
    @Test fun soccerLookAheadSettings() {
        val d = SportsFeedConfig.DEFAULT
        assertEquals(13, d.lookAheadDays)
        assertEquals(3, d.lookAheadMatchDays)
        assertEquals(hour, d.lookAheadMs)
        assertEquals(15 * min, d.lookAheadInViewMs)
        assertTrue(d.lookAheadOn)
        // missing / unknown fields keep the defaults (a 4.6.5-shaped config is the 4.6.6 default)
        assertEquals(d, cfg("""{"version":1,"lookAheadSomethingNew":4}"""))
        // bounds: days 0..13, match days 0..5; out of range or wrong type keeps the default
        assertEquals(7, cfg("""{"version":1,"lookAheadDays":7}""").lookAheadDays)
        assertEquals(13, cfg("""{"version":1,"lookAheadDays":14}""").lookAheadDays)
        assertEquals(13, cfg("""{"version":1,"lookAheadDays":-1}""").lookAheadDays)
        assertEquals(13, cfg("""{"version":1,"lookAheadDays":"7"}""").lookAheadDays)
        assertEquals(5, cfg("""{"version":1,"lookAheadMatchDays":5}""").lookAheadMatchDays)
        assertEquals(3, cfg("""{"version":1,"lookAheadMatchDays":6}""").lookAheadMatchDays)
        assertEquals(3, cfg("""{"version":1,"lookAheadMatchDays":2.5}""").lookAheadMatchDays)
        // 0 switches the look-ahead off
        assertFalse(cfg("""{"version":1,"lookAheadDays":0}""").lookAheadOn)
        assertFalse(cfg("""{"version":1,"lookAheadMatchDays":0}""").lookAheadOn)
        // intervals can only be lengthened (at most 6 h)
        assertEquals(hour, cfg("""{"version":1,"lookAheadMs":60000}""").lookAheadMs)
        assertEquals(3 * hour, cfg("""{"version":1,"lookAheadMs":10800000}""").lookAheadMs)
        assertEquals(hour, cfg("""{"version":1,"lookAheadMs":99999999999}""").lookAheadMs)
        assertEquals(15 * min, cfg("""{"version":1,"lookAheadInViewMs":1000}""").lookAheadInViewMs)
        assertEquals(30 * min, cfg("""{"version":1,"lookAheadInViewMs":1800000}""").lookAheadInViewMs)
        // the shared budget ceiling is unchanged
        assertEquals(6, cfg("""{"version":1,"lookAheadMatchDays":5,"perMinute":60}""").perMinute)
    }
}
