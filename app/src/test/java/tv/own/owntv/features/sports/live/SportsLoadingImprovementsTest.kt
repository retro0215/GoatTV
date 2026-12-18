package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 4.6.5 Sports loading improvements (owner 14 Dec 2026), found on the HK1 at 17:58 ET: with the backend ingest down
 * every league counted as "inactive", so the device feed asked ~22 leagues alphabetically, NBA today took 60 s and
 * yesterday's NBA finals 3 min 20 s, and every row said "No games scheduled" meanwhile.
 *  1. request order: US leagues' today first, then their recent finals, then the rest; same requests, same budget;
 *  2. loading / empty / stale / unavailable per league; "No games scheduled" only after an answer confirms it;
 *  3. the persistent cache keeps what a card shows (v2), bounded, newest kept.
 * No network.
 */
class SportsLoadingImprovementsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val sec = 1_000L
    private val min = 60 * sec
    private val hour = 60 * min
    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()

    private class Counting(var code: Int = 200, val body: (String) -> String = { "{\"events\":[]}" }) : EspnTransport {
        val urls = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse { urls += url; return EspnHttpResponse(code, null, if (code == 200) body(url) else "") }
    }

    private val us = listOf("nfl", "nba", "nhl", "ncaab", "ncaaf", "mlb", "wnba")
    private val soccer = listOf("epl", "laliga")
    private fun leagueOf(url: String) = EspnScoreboard.supportedLeagueIds.first {
        EspnScoreboard.url(EspnScoreboard.pathFor(it)!!, java.time.LocalDate.of(2026, 1, 1)).substringBefore("?") == url.substringBefore("?")
    }
    private fun day(url: String) = url.substringAfter("dates=").take(8)

    // 17:58 ET Monday 14 Dec 2026: yesterday (13th), today (14th) and tomorrow (15th) in the window.
    private val at = ms("2026-12-14T22:58:00Z")
    private fun window(now: Long) = (now - 21 * hour) to (now + 51 * hour)

    // ---- 1. request order ------------------------------------------------------------------------------------

    /** 4.6.7 (owner 18 Dec 2026): upcoming fixtures before historical results. */
    @Test fun withTheBackendDownUsTodayComesFirstThenUpcomingThenRecentFinals() = runBlocking {
        val t = Counting()
        val f = EspnSportsStatusFeed(t, { true }, { at }, EspnPollingPolicy::intervalMs, active = { emptySet() }) // backend: no games anywhere
        val (from, to) = window(at)
        runCatching { f.matches((us + soccer).toSet(), from, to) }
        val asked = t.urls.map { leagueOf(it) to day(it) }
        assertEquals(us.map { it to "20261214" }, asked.take(7)) // every US league's today, in-season order
        assertEquals(soccer.map { it to "20261214" }, asked.subList(7, 9)) // then upcoming: soccer's today...
        assertEquals(us.map { it to "20261215" }, asked.subList(9, 16)) // ...and tomorrow
        assertEquals(us.map { it to "20261213" }, asked.drop(16)) // then yesterday: recent completed games
        assertEquals(asked.size, asked.toSet().size) // each league-day once
    }

    @Test fun aLeagueLookingLiveOnTheBackendOrInTheCacheLeads() = runBlocking {
        val t = Counting()
        val f = EspnSportsStatusFeed(t, { true }, { at }, EspnPollingPolicy::intervalMs, active = { emptySet() }, liveHint = { setOf("epl") })
        val (from, to) = window(at)
        runCatching { f.matches((us + soccer).toSet(), from, to) }
        assertEquals("epl" to "20261214", leagueOf(t.urls.first()) to day(t.urls.first()))
        assertEquals("nfl", leagueOf(t.urls[1]))
    }

    @Test fun anInSeasonLeagueTheBackendKnowsGoesBeforeAnOffSeasonOne() = runBlocking {
        val t = Counting()
        val f = EspnSportsStatusFeed(t, { true }, { at }, EspnPollingPolicy::intervalMs, active = { setOf("mlb") })
        val (from, to) = window(at)
        runCatching { f.matches(setOf("nba", "mlb"), from, to) }
        assertEquals(listOf("mlb", "nba"), t.urls.take(2).map(::leagueOf))
    }

    @Test fun sameRequestVolumeWithinTheBudgetAndNoLeagueStarves() = runBlocking {
        var clock = at
        val t = Counting()
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, { emptySet() }, { true }, EspnRequestBudget(6, 3), active = { emptySet() })
        val stamps = mutableListOf<Long>()
        repeat(60) { // 10 minutes, a refresh every 10 s
            val before = t.urls.size
            val (from, to) = window(clock)
            runCatching { f.matches((us + soccer).toSet(), from, to) }
            repeat(t.urls.size - before) { stamps += clock }
            clock += 10 * sec
        }
        for (s in stamps) assertTrue(stamps.count { it in s until s + 60_000 } <= 3 + 6) // the 6/min, burst 3 ceiling
        val asked = t.urls.map { leagueOf(it) to day(it) }.toSet()
        // Every league-day (7 US x 3 days + 2 soccer today) asked within the 10 minutes, and nothing more (no extra
        // volume: an answered inactive league-day waits the hour).
        assertEquals(23, asked.size)
        assertEquals(23, t.urls.size)
    }

    @Test fun anOffSeasonLeagueWhoseFirstRequestFailedIsRetriedSoonNotInAnHour() = runBlocking {
        var clock = at
        val t = Counting(code = 500)
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, active = { emptySet() })
        val (from, to) = window(clock)
        runCatching { f.matches(setOf("nba"), from, to) }
        assertEquals(3, t.urls.size)
        t.code = 200
        clock += 2 * min
        runCatching { f.matches(setOf("nba"), from + 2 * min, to + 2 * min) }
        assertEquals(6, t.urls.size) // retried at the no-data pace
        clock += 2 * min
        runCatching { f.matches(setOf("nba"), from + 4 * min, to + 4 * min) }
        assertEquals(6, t.urls.size) // answered: back to hourly discovery
    }

    // ---- 2. loading / empty / stale / unavailable ---------------------------------------------------------------

    @Test fun statusIsLoadingUntilEveryNeededDayIsAnsweredThenAnsweredOrFailed() = runBlocking {
        var clock = at
        val t = Counting()
        t.code = 200
        var status: Map<String, SportsFeedLeagueStatus> = emptyMap()
        val failing = object : EspnTransport {
            override suspend fun get(url: String): EspnHttpResponse =
                if (leagueOf(url) == "nhl") EspnHttpResponse(500, null, "") else t.get(url)
        }
        val budget = EspnRequestBudget(6, 3)
        val f = EspnSportsStatusFeed(failing, { true }, { clock }, EspnPollingPolicy::intervalMs, { emptySet() }, { true }, budget,
            active = { emptySet() }, onLeagueStatus = { status = it })
        val (from, to) = window(clock)
        runCatching { f.matches(setOf("nba", "nhl"), from, to) } // 3 tokens: nba today, nhl today, nba yesterday
        assertEquals(SportsFeedLeagueStatus.LOADING, status["nba"]) // tomorrow not answered yet
        assertEquals(SportsFeedLeagueStatus.LOADING, status["nhl"])
        repeat(6) { clock += 10 * sec; runCatching { f.matches(setOf("nba", "nhl"), from, to) } }
        assertEquals(SportsFeedLeagueStatus.ANSWERED, status["nba"]) // every day answered (no games): "No games scheduled"
        assertEquals(SportsFeedLeagueStatus.FAILED, status["nhl"]) // never answered: "temporarily unavailable"
    }

    @Test fun noGrantMeansNoDeviceStatusAndARefusalMarksEveryLeagueFailed() = runBlocking {
        var allowed = true
        var status: Map<String, SportsFeedLeagueStatus> = mapOf("x" to SportsFeedLeagueStatus.ANSWERED)
        val t = Counting(code = 403)
        val f = EspnSportsStatusFeed(t, { allowed }, { at }, EspnPollingPolicy::intervalMs, active = { emptySet() }, onLeagueStatus = { status = it })
        val (from, to) = window(at)
        runCatching { f.matches(setOf("nba", "epl"), from, to) }
        assertEquals(mapOf("nba" to SportsFeedLeagueStatus.FAILED, "epl" to SportsFeedLeagueStatus.FAILED), status)
        allowed = false
        runCatching { f.matches(setOf("nba", "epl"), from, to) }
        assertEquals(emptyMap<String, SportsFeedLeagueStatus>(), status) // the backend alone decides again
    }

    @Test fun anOldRestoredAnswerIsStaleUntilRefreshed() = runBlocking {
        val disk = object : SportsScoreCache {
            override fun load() = listOf("2026-12-13", "2026-12-14", "2026-12-15").map { d ->
                SportsScoreCacheDay("nba", d, at - 5 * hour, emptyList())
            }
            override fun save(days: List<SportsScoreCacheDay>) = Unit
            override fun clear() = Unit
        }
        var status: Map<String, SportsFeedLeagueStatus> = emptyMap()
        val budget = EspnRequestBudget(6, 3)
        repeat(3) { budget.tryTake(at) } // no token left: nothing can be refreshed yet
        val f = EspnSportsStatusFeed(Counting(), { true }, { at }, EspnPollingPolicy::intervalMs, { emptySet() }, { true }, budget,
            active = { setOf("nba") }, onLeagueStatus = { status = it }, persist = { true }, scoreCache = disk,
            io = kotlinx.coroutines.Dispatchers.Unconfined)
        val (from, to) = window(at)
        runCatching { f.matches(setOf("nba"), from, to) }
        assertEquals(SportsFeedLeagueStatus.STALE, status["nba"])
    }

    // ---- empty-row wording -------------------------------------------------------------------------------------

    private fun league(id: String, sport: String, state: SportsLeagueDataState = SportsLeagueDataState.UNKNOWN) =
        SportsLeague(id, id.uppercase(), id.uppercase(), 1, sport, "team", dataState = state)
    private fun row(vararg leagues: SportsLeague) = if (leagues.size == 1) SportsEventSection("league:${leagues[0].id}", "x", leagues[0], emptyList())
    else SportsEventSection("sport:soccer", "Soccer", null, emptyList(), leagues.toList())

    @Test fun noGamesScheduledOnlyAfterAnAnswerConfirmsIt() {
        val nba = row(league("nba", "basketball"))
        val loading = mapOf("nba" to SportsFeedLeagueStatus.LOADING)
        assertEquals(SportsEmptyReason.LOADING, SportsSlateLogic.emptyReason(nba, appStale = false, feed = loading))
        assertEquals(SportsEmptyReason.LOADING, SportsSlateLogic.emptyReason(nba, appStale = true, feed = loading))
        assertEquals(SportsEmptyReason.NO_GAMES, SportsSlateLogic.emptyReason(nba, appStale = false, feed = mapOf("nba" to SportsFeedLeagueStatus.ANSWERED)))
        assertEquals(SportsEmptyReason.STALE, SportsSlateLogic.emptyReason(nba, appStale = false, feed = mapOf("nba" to SportsFeedLeagueStatus.STALE)))
        assertEquals(SportsEmptyReason.UNAVAILABLE, SportsSlateLogic.emptyReason(nba, appStale = false, feed = mapOf("nba" to SportsFeedLeagueStatus.FAILED)))
        // A current device answer is evidence even when the backend's data for the league is down.
        val down = row(league("nba", "basketball", SportsLeagueDataState.UNAVAILABLE))
        assertEquals(SportsEmptyReason.NO_GAMES, SportsSlateLogic.emptyReason(down, appStale = true, feed = mapOf("nba" to SportsFeedLeagueStatus.ANSWERED)))
        // Without device status the earlier backend rules apply unchanged.
        assertEquals(SportsEmptyReason.NO_GAMES, SportsSlateLogic.emptyReason(nba, appStale = false))
        assertEquals(SportsEmptyReason.UNAVAILABLE, SportsSlateLogic.emptyReason(down, appStale = false))
    }

    @Test fun aSportGroupIsLoadingWhileAnyCompetitionIs() {
        val group = row(league("epl", "soccer"), league("laliga", "soccer"))
        assertEquals(SportsEmptyReason.LOADING, SportsSlateLogic.emptyReason(group, false,
            mapOf("epl" to SportsFeedLeagueStatus.ANSWERED, "laliga" to SportsFeedLeagueStatus.LOADING)))
        assertEquals(SportsEmptyReason.PARTLY_UNAVAILABLE, SportsSlateLogic.emptyReason(group, false,
            mapOf("epl" to SportsFeedLeagueStatus.ANSWERED, "laliga" to SportsFeedLeagueStatus.FAILED)))
        assertEquals(SportsEmptyReason.STALE, SportsSlateLogic.emptyReason(group, false,
            mapOf("epl" to SportsFeedLeagueStatus.ANSWERED, "laliga" to SportsFeedLeagueStatus.STALE)))
    }

    @Test fun theRowAndScreenUseTheLoadingAndStaleWording() {
        val ui = File(listOf("src", "app/src").first { File(it).exists() }, "main/java/tv/own/owntv/features/sports/live/SportsEventUi.kt").readText()
        assertTrue(ui.contains("SportsEmptyReason.LOADING -> R.string.sports_events_loading"))
        assertTrue(ui.contains("SportsEmptyReason.STALE -> R.string.sports_league_no_games_stale"))
        val screen = File(listOf("src", "app/src").first { File(it).exists() }, "main/java/tv/own/owntv/features/sports/SportsScreen.kt").readText()
        assertTrue(screen.contains("SportsFeedFocus.leagueStatus.collectAsStateWithLifecycle()"))
        assertTrue(screen.contains("emptyReasons.values.any { it == SportsEmptyReason.LOADING } -> R.string.sports_events_loading"))
        val flags = File(listOf("src", "app/src").first { File(it).exists() }, "main/java/tv/own/owntv/features/sports/live/SportsFeedFlags.kt").readText()
        assertTrue(flags.contains("onLeagueStatus = { SportsFeedFocus.leagueStatus.value = it }"))
    }

    // ---- 3. persistent cache v2 -------------------------------------------------------------------------------

    @Test fun theCacheKeepsWhatACardShowsSoARestoredCardLooksAndLinksTheSame() {
        val m = NativeSportsMatch(
            "401", "nba", at, NativeMatchState.POST, "Final",
            NativeCompetitor("Brooklyn Nets", "Nets", "BKN", "101", "8-16", listOf("20", "30", null), "https://a.espncdn.com/i/teamlogos/nba/500/bkn.png",
                listOf(NativeProbable("Starter", "Someone", "1-0"))),
            NativeCompetitor("Detroit Pistons", "Pistons", "DET", "99", "15-9", logoUrl = "https://evil.example/logo.png"),
            updatedAtMs = at, broadcasts = listOf(NativeBroadcast("YES", "home"), NativeBroadcast("ESPN", null)), venue = "Barclays Center", title = "NBA Cup",
        )
        val back = FileSportsScoreCache.decode(FileSportsScoreCache.encode(listOf(SportsScoreCacheDay("nba", "2026-12-14", at, listOf(m))))).single().matches.single()
        assertEquals(m.copy(cachedAtMs = at, away = m.away.copy(logoUrl = null)), back) // only ESPN's image CDN is kept
    }

    @Test fun anOversizedCacheKeepsTheNewestDaysInsteadOfAnOlderFile() {
        val file = File(tmp.root, FileSportsScoreCache.FILE_NAME)
        val f = FileSportsScoreCache(file)
        fun day(d: String, atMs: Long, n: Int) = SportsScoreCacheDay("nba", d, atMs, (1..n).map {
            NativeSportsMatch("$d-$it", "nba", atMs, NativeMatchState.POST, "Final", NativeCompetitor("H".repeat(60), null, null, "1"),
                NativeCompetitor("A".repeat(60), null, null, "2"), updatedAtMs = atMs)
        })
        f.save(listOf(day("2026-12-13", 1L, 10)))
        val old = day("2026-12-13", at - hour, 2500)
        val new = day("2026-12-14", at, 10)
        f.save(listOf(old, new))
        assertEquals(listOf("2026-12-14"), f.load().map { it.day }) // the newest answer fits; the oldest is left out
    }
}
