package tv.own.owntv.features.sports.live

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * League logos (owner 14 Dec 2026, ESPN artwork authorized): the backend's `logoUrl` first; when the backend serves none,
 * the league logo from the device feed's own ESPN scoreboard (`leagues[0].logos`, "dark" variant first, a.espncdn.com
 * only, loaded on the device). The badge stays the fallback ([SportsArtworkLoad]). SAVED responses only: no network.
 */
class SportsLeagueLogoTest {

    @Before fun setUp() { SportsDeviceLeagueLogos.clear(); SportsArtworkPolicy.mode = SportsArtworkPolicy.Mode.SERVED }
    @After fun tearDown() { SportsDeviceLeagueLogos.clear(); SportsArtworkPolicy.mode = SportsArtworkPolicy.Mode.SERVED }

    private fun saved(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name.json")) { name }.readText()

    private fun logos(vararg entries: Pair<String, List<String>>) = JSONObject().put("leagues", org.json.JSONArray().put(
        JSONObject().put("logos", org.json.JSONArray().apply {
            entries.forEach { (href, rel) -> put(JSONObject().put("href", href).put("rel", org.json.JSONArray(rel))) }
        }),
    ))

    @Test fun savedScoreboardsGiveTheDarkLeagueLogo() {
        assertEquals("https://a.espncdn.com/i/teamlogos/leagues/500-dark/nfl.png", EspnScoreboard.leagueLogoOf(JSONObject(saved("board_nfl_20261207"))))
        for ((league, day) in listOf("ncaaf" to "20261205", "ncaab" to "20261207", "nfl" to "20261207", "nba" to "20261205",
            "wnba" to "20261205", "nhl" to "20261207", "mlb" to "20261205")) {
            EspnScoreboard.parse(saved("board_${league}_$day"), EspnScoreboard.pathFor(league)!!, 0L)
            val url = SportsDeviceLeagueLogos.forLeague(league)
            assertEquals("$league: an ESPN league logo is held", true, url?.startsWith("https://a.espncdn.com/"))
        }
    }

    @Test fun choiceAndHostRestriction() {
        val dark = "https://a.espncdn.com/i/teamlogos/leagues/500-dark/nba.png"
        val default = "https://a.espncdn.com/i/teamlogos/leagues/500/nba.png"
        assertEquals(dark, EspnScoreboard.leagueLogoOf(logos(default to listOf("full", "default"), dark to listOf("full", "dark"))))
        assertEquals(default, EspnScoreboard.leagueLogoOf(logos(default to listOf("full", "default"))))
        // other hosts, plain http, look-alike hosts and odd characters are never used
        assertNull(EspnScoreboard.leagueLogoOf(logos("https://evil.example/nba.png" to listOf("full", "dark"))))
        assertNull(EspnScoreboard.leagueLogoOf(logos("http://a.espncdn.com/nba.png" to listOf("full", "dark"))))
        assertNull(EspnScoreboard.leagueLogoOf(logos("https://a.espncdn.com.evil.example/nba.png" to listOf("dark"))))
        assertNull(EspnScoreboard.leagueLogoOf(logos("https://a.espncdn.com/x y.png" to listOf("dark"))))
        assertEquals(default, EspnScoreboard.leagueLogoOf(logos("https://evil.example/d.png" to listOf("dark"), default to listOf("default"))))
        assertNull(EspnScoreboard.leagueLogoOf(JSONObject("{}")))
        SportsDeviceLeagueLogos.record("nba", "https://evil.example/nba.png")
        assertNull(SportsDeviceLeagueLogos.forLeague("nba"))
    }

    @Test fun policyUsesTheBackendLogoFirstThenTheDeviceFeedLogo() {
        val nfl = SportsLeague("nfl", "NFL", "NFL", 1, "football", "team")
        assertNull("nothing held: the badge", SportsArtworkPolicy.leagueLogoUrl(nfl))
        EspnScoreboard.parse(saved("board_nfl_20261207"), EspnScoreboard.pathFor("nfl")!!, 0L)
        val espn = "https://a.espncdn.com/i/teamlogos/leagues/500-dark/nfl.png"
        assertEquals(espn, SportsArtworkPolicy.leagueLogoUrl(nfl))
        assertEquals("the backend's logo wins", "https://cdn.example/nfl.png", SportsArtworkPolicy.leagueLogoUrl(nfl.copy(logoUrl = "https://cdn.example/nfl.png")))
        assertNull("a league the feed does not cover", SportsArtworkPolicy.leagueLogoUrl(SportsLeague("epl", "Premier League", "EPL", 2, "soccer", "team")))
        assertNull(SportsArtworkPolicy.leagueLogoUrl(null))
        // switches: badges only, or approved-only (a feed logo is not "approved") → the badge
        SportsArtworkPolicy.mode = SportsArtworkPolicy.Mode.BADGE_ONLY
        assertNull(SportsArtworkPolicy.leagueLogoUrl(nfl))
        SportsArtworkPolicy.mode = SportsArtworkPolicy.Mode.APPROVED_ONLY
        assertNull(SportsArtworkPolicy.leagueLogoUrl(nfl))
        SportsArtworkPolicy.mode = SportsArtworkPolicy.Mode.SERVED
        // refused / switched off: forgotten
        SportsDeviceLeagueLogos.clear()
        assertNull(SportsArtworkPolicy.leagueLogoUrl(nfl))
    }

    /** Team logos, fighter flags and channel artwork are unchanged: no feed fallback for them. */
    @Test fun teamAndPersonArtworkUnchanged() {
        EspnScoreboard.parse(saved("board_nfl_20261207"), EspnScoreboard.pathFor("nfl")!!, 0L)
        assertNull(SportsArtworkPolicy.teamLogoUrl(SportsTeam("nfl.buf", "Buffalo Bills", "Bills", "BUF", logoUrl = null, score = null)))
        assertEquals("https://x.example/buf.png", SportsArtworkPolicy.teamLogoUrl(SportsTeam("nfl.buf", "Buffalo Bills", "Bills", "BUF", "https://x.example/buf.png", null)))
        assertNull(SportsArtworkPolicy.personImageUrl(null))
    }

    /** Every league chip / badge is drawn by SportsLeagueBadge with the policy's URL (source check). */
    @Test fun everyLeagueBadgeGoesThroughThePolicy() {
        fun src(name: String) = java.io.File("src/main/java/tv/own/owntv/features/sports/live/$name")
            .let { if (it.exists()) it else java.io.File("app/" + it.path) }.readText()
        val artwork = src("SportsArtwork.kt")
        assertEquals(true, artwork.contains("logoUrl = SportsArtworkPolicy.leagueLogoUrl(league),"))
        assertEquals(true, artwork.contains("SportsArtworkLoad.onError(state, SportsArtworkKind.LEAGUE"))
        assertEquals(true, src("SportsEventUi.kt").contains("logoUrl = SportsArtworkPolicy.leagueLogoUrl(league),")) // CompetitionChip
        for (name in listOf("SportsEventUi.kt", "SportsWatchUi.kt", "SportsFightUi.kt", "SportsGameCenterUi.kt")) {
            val s = src(name)
            // no league badge drawn with a raw URL
            assertEquals(name, false, Regex("SportsLeagueBadge\\([^)]*logoUrl = (?!SportsArtworkPolicy)").containsMatchIn(s))
            assertEquals(name, false, s.contains("league.logoUrl") || s.contains("league?.logoUrl"))
        }
    }
}
