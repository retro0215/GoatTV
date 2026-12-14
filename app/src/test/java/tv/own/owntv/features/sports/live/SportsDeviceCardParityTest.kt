package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-c (owner 14 Dec 2026, ESPN parity): a device-discovered card carries the venue, the bowl / playoff / tournament
 * title, the broadcasts ESPN lists and ESPN's team logo (when the backend team directory has none), as the backend event
 * did before 2 Dec. Genuine recorded scoreboards only; no network.
 */
class SportsDeviceCardParityTest {

    private fun saved(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name.json")) { name }.readText()

    private fun parse(name: String, league: String) = EspnScoreboard.parse(saved(name), EspnScoreboard.pathFor(league)!!, 0L)

    @Test fun deviceCardCarriesVenueTitleBroadcastsAndLogos() {
        val mlb = parse("scoreboard_mlb_final", "mlb").single()
        assertEquals("Truist Park", mlb.venue)
        assertEquals("NLWC - Game 2", mlb.title)
        val e = SportsHybridDiscovery.toEvent(mlb, "mlb")!!
        assertEquals("Truist Park", e.venueName)
        assertEquals("NLWC - Game 2", e.title)
        assertEquals(mlb.broadcasts.map { it.name }, e.broadcasts.map { it.name })
        assertTrue("ESPN listed broadcasts: no more \"No broadcasts\"", e.broadcasts.isNotEmpty())
        assertTrue(e.broadcasts.all { it.type == "TV" && it.market in setOf("NATIONAL", "HOME", "AWAY", "REGIONAL") })
        assertEquals("https://a.espncdn.com/i/teamlogos/mlb/500/scoreboard/atl.png", e.home!!.logoUrl)
        assertTrue(e.away!!.logoUrl!!.startsWith("https://a.espncdn.com/"))
        assertEquals(e.home!!.logoUrl, SportsArtworkPolicy.teamLogoUrl(e.home))

        val ncaab = parse("scoreboard_ncaab_2026-02-14", "ncaab").first { it.providerEventId == "401817516" }
        assertEquals("Bridgestone Arena", ncaab.venue)
        assertEquals("Nashville Hoops Showdown", ncaab.title)

        val nfl = parse("board_nfl_20261207", "nfl").first { it.providerEventId == "401873108" }
        assertEquals("Lumen Field", nfl.venue)
        assertNull("no note, no title", nfl.title)
    }

    @Test fun teamLogoIsHostRestricted() {
        assertEquals("https://a.espncdn.com/x.png", EspnScoreboard.teamLogoOf(JSONObject().put("logo", "https://a.espncdn.com/x.png")))
        assertEquals("https://a.espncdn.com/y.png", EspnScoreboard.teamLogoOf(JSONObject().put("logos", org.json.JSONArray().put(JSONObject().put("href", "https://a.espncdn.com/y.png")))))
        assertNull(EspnScoreboard.teamLogoOf(JSONObject().put("logo", "https://evil.example/x.png")))
        assertNull(EspnScoreboard.teamLogoOf(JSONObject().put("logo", "http://a.espncdn.com/x.png")))
        assertNull(EspnScoreboard.teamLogoOf(JSONObject()))
    }

    /** The backend directory's logo wins; with no directory logo (or no match) ESPN's logo stays. */
    @Test fun directoryLogoFirstThenEspn() = runBlocking {
        val m = parse("scoreboard_mlb_final", "mlb").single()
        val e = SportsHybridDiscovery.toEvent(m, "mlb")!!
        val withLogo = SportsTeam("mlb.atl", m.home.displayName, m.home.shortDisplayName, m.home.abbreviation, "https://cdn.example/atl.png", null)
        val noLogo = SportsTeam("mlb.phi", m.away.displayName, m.away.shortDisplayName, m.away.abbreviation, null, null)
        val dir = SportsTeamDirectory { league, _ -> SportsApiResult.Success(listOf(SportsDirectoryTeam(league, withLogo), SportsDirectoryTeam(league, noLogo))) }
        val out = dir.resolve(listOf(e), 0L, askBackend = true).single()
        assertEquals("https://cdn.example/atl.png", out.home!!.logoUrl)
        assertEquals("mlb.phi", out.away!!.id)
        assertEquals(e.away!!.logoUrl, out.away!!.logoUrl)
    }
}
