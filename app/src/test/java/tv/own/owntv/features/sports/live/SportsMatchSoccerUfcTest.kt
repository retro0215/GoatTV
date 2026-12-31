package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Base64

/**
 * 4.6.6 channel match for soccer and UFC device games (backend `GET /sports/channels/match`), guide-verified team channels
 * (`team_feed`), and primary / backup channel order (backend order end to end; an additive `language` field ignored).
 * Synthetic data only; no backend, ESPN or provider requests.
 */
class SportsMatchSoccerUfcTest {
    private val now0 = Instant.parse("2026-12-15T15:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val hour = 60 * minute

    private fun decode(q: String): String = String(Base64.getUrlDecoder().decode(q), Charsets.UTF_8)

    private fun soccer(league: String = "liga-portugal", home: String = "SL Benfica", away: String = "FC Porto", id: String = "740001", start: Long = now0 + 30 * hour): SportsLinkCandidate {
        val m = NativeSportsMatch(id, NativeLeagueMap.SOCCER.getValue(league), start, NativeMatchState.PRE, null,
            NativeCompetitor(home, null, "BEN", null), NativeCompetitor(away, null, "POR", null), now0, listOf(NativeBroadcast("Sport TV1", null)))
        return SportsLinkCandidate(SportsHybridDiscovery.toEvent(m, league)!!, m)
    }

    private fun fighter(name: String) = SportsFighter(null, name, null, null, null, null)
    private fun bout(order: Int, a: String, b: String, main: Boolean = false) =
        SportsBout(order, "LW", 3, null, SportsEventStatus.SCHEDULED, null, null, main, listOf(fighter(a), fighter(b)), null, null)

    private fun card(title: String? = "UFC 332: Silva vs. Wang", bouts: List<SportsBout> = listOf(bout(1, "Prelim One", "Prelim Two"), bout(2, "Charles Silva", "Wang Cong", main = true)), id: String = "600061182"): SportsLinkCandidate {
        val blank = NativeCompetitor("", null, null, null)
        val m = NativeSportsMatch(id, "ufc", now0 + 3 * 24 * hour, NativeMatchState.PRE, null, blank, blank, now0,
            listOf(NativeBroadcast("ESPN+", "N")), title = title, fight = SportsFight(bouts))
        return SportsLinkCandidate(SportsHybridDiscovery.toEvent(m, "ufc")!!, m)
    }

    // ---- request items ------------------------------------------------------------------------------------------

    @Test fun soccerGamesAreOfferedInTheTeamShape() {
        val item = SportsChannelMatch.item(soccer(), now0)!!
        // contract MATCH-ROUTE-SOCCER-UFC: the team shape, names as ESPN gives them, no "b" for soccer (networks unused)
        assertEquals("""{"l":"liga-portugal","s":"2026-12-16T21:00:00Z","t":0,"h":["SL Benfica","BEN"],"a":["FC Porto","POR"]}""", item)
        assertEquals(setOf("l", "s", "t", "h", "a"), JSONObject(item).keys().asSequence().toSet())
        assertFalse(item.contains("740001"))
        assertTrue(NativeLeagueMap.SOCCER.keys.all { it in NativeLeagueMap.matchLeagueIds })
        assertTrue("ufc" in NativeLeagueMap.matchLeagueIds)
        assertEquals(NativeLeagueMap.supportedLeagueIds, NativeLeagueMap.matchLeagueIds)
    }

    @Test fun aUfcCardNamesItsMainEventAndCardName() {
        val item = SportsChannelMatch.item(card(), now0)!!
        // contract MATCH-ROUTE-SOCCER-UFC: n = ESPN event name, m = main-event fighters, never h / a
        assertEquals("""{"l":"ufc","s":"2026-12-18T15:00:00Z","t":0,"n":"UFC 332: Silva vs. Wang","m":["Charles Silva","Wang Cong"]}""", item)
        assertFalse(item.contains("600061182"))
        // no flagged main event (the last competition was an unannounced bout, dropped by the parser): m is left out
        val noMain = SportsChannelMatch.item(card(bouts = listOf(bout(1, "A One", "B Two"), bout(2, "C Three", "D Four"))), now0)!!
        assertEquals("""{"l":"ufc","s":"2026-12-18T15:00:00Z","t":0,"n":"UFC 332: Silva vs. Wang"}""", noMain)
        // the same fighter twice, or a placeholder: m left out, the card still sent
        assertFalse(JSONObject(SportsChannelMatch.item(card(bouts = listOf(bout(1, "Same Name", "same name!", main = true))), now0)!!).has("m"))
        assertFalse(JSONObject(SportsChannelMatch.item(card(bouts = listOf(bout(1, "Real Name", "TBA", main = true))), now0)!!).has("m"))
        // a parsed ESPN card (featured main event) gives the same item shape
        val recorded = EspnScoreboard.parse(requireNotNull(javaClass.classLoader!!.getResource("sports/espn/backend/espn_scoreboard_ufc.json")).readText(),
            EspnScoreboard.pathFor("ufc")!!, now0).first()
        val parsed = SportsChannelMatch.item(SportsLinkCandidate(SportsHybridDiscovery.toEvent(recorded, "ufc")!!, recorded), recorded.startTimeMs)!!
        assertEquals(setOf("l", "s", "t", "n", "m"), JSONObject(parsed).keys().asSequence().toSet())
        // never sent: no card name, a name over 120 characters, outside the backend window
        assertNull(SportsChannelMatch.item(card(title = "U".repeat(121)), now0))
        val c = card()
        assertNull(SportsChannelMatch.item(c.copy(match = c.match.copy(startTimeMs = now0 + 14 * 24 * hour)), now0))
        assertNull(SportsChannelMatch.item(c.copy(match = c.match.copy(title = null), event = c.event.copy(title = null)), now0))
    }

    @Test fun cardsAndSoccerAreBatchedPerLeague() {
        val items = listOf(card(), soccer(), soccer(league = "epl", home = "Arsenal", away = "Chelsea", id = "2")).map { it to SportsChannelMatch.item(it, now0)!! }
        val batches = SportsChannelMatch.batches(items)
        assertEquals(3, batches.size)
        assertTrue(batches.all { b -> b.map { it.first.event.leagueId }.distinct().size == 1 })
        for (b in batches) assertEquals(b.size, JSONArray(decode(SportsChannelMatch.encode(b.map { it.second }))).length())
    }

    // ---- "league is not supported": silent and cached ---------------------------------------------------------------

    private class Backend(var reply: (String) -> SportsApiResult<List<SportsChannelMatch.Answer>>) {
        val requests = mutableListOf<String>()
        suspend fun call(q: String): SportsApiResult<List<SportsChannelMatch.Answer>> { requests += q; return reply(q) }
    }

    private fun leagueOf(q: String) = JSONArray(String(Base64.getUrlDecoder().decode(q), Charsets.UTF_8)).getJSONObject(0).getString("l")

    @Test fun anUnsupportedLeagueIsNotAskedAgainForAnHour() = runBlocking {
        var now = now0
        // The backend today: soccer flag off, UFC refused; team leagues answered.
        val b = Backend { q ->
            when (leagueOf(q)) {
                "ufc" -> SportsApiResult.Rejected(400, "q is invalid.")
                "liga-portugal", "epl" -> SportsApiResult.Rejected(400, "league is not supported.")
                else -> SportsApiResult.Success(List(JSONArray(decode(q)).length()) { SportsChannelMatch.Answer.NoChannels })
            }
        }
        val linker = BackendChannelMatchLinker(b::call) { now }
        val nba = SportsLinkCandidate(
            SportsHybridDiscovery.toEvent(NativeSportsMatch("n1", "nba", now0 + hour, NativeMatchState.PRE, null, NativeCompetitor("Boston Celtics", null, "BOS", null), NativeCompetitor("New York Knicks", null, "NY", null), now0), "nba")!!,
            NativeSportsMatch("n1", "nba", now0 + hour, NativeMatchState.PRE, null, NativeCompetitor("Boston Celtics", null, "BOS", null), NativeCompetitor("New York Knicks", null, "NY", null), now0),
        )
        val first = linker.link(listOf(soccer(), card(), nba))
        assertEquals(SportsLinkAnswer.Unresolvable, first[soccer().event.id])
        assertEquals(SportsLinkAnswer.Unresolvable, first[card().event.id])
        assertEquals(SportsLinkAnswer.Channels(emptyList()), first[nba.event.id])
        assertEquals(3, b.requests.size)
        assertTrue(linker.leagueOff("liga-portugal") && linker.leagueOff("ufc"))
        assertFalse(linker.leagueOff("epl"))
        assertEquals("the linker itself is not blocked", Long.MIN_VALUE, linker.blockedUntil)

        // New games of those leagues within the hour: answered locally, no request (no retry storm).
        now += 59 * minute
        val again = linker.link(listOf(soccer(id = "740002", home = "Sporting CP", away = "SC Braga"), card(id = "600061999")))
        assertEquals(setOf(SportsLinkAnswer.Unresolvable), again.values.toSet())
        assertEquals(3, b.requests.size)
        // Another soccer league is still asked once (its own answer decides).
        linker.link(listOf(soccer(league = "epl", home = "Arsenal", away = "Chelsea", id = "3")))
        assertEquals(4, b.requests.size)
        assertTrue(linker.leagueOff("epl"))

        // After the hour (the backend may have turned soccer on): asked again, and a match is used.
        now = now0 + 61 * minute
        b.reply = { q -> SportsApiResult.Success(List(JSONArray(decode(q)).length()) {
            SportsChannelMatch.Answer.Matched(listOf(SportsChannelRef("c1", "r1", null, "Benfica TV", null, null, null, 90, "event_channel")))
        }) }
        val on = linker.link(listOf(soccer()))
        assertEquals(listOf("c1"), (on[soccer().event.id] as SportsLinkAnswer.Channels).refs.map { it.channelId })
        assertFalse(linker.leagueOff("liga-portugal"))
        // A team-league 400 for another reason is handled as before: no league switch-off.
        b.reply = { SportsApiResult.Rejected(400, "start is outside the supported window.") }
        linker.link(listOf(nba))
        assertFalse(linker.leagueOff("nba"))
    }

    @Test fun aStoredCardAnswerIsAcceptedOnlyForTheSameCard() {
        val c = card().event
        val stored = c.copy(id = "evt_0123456789abcdef", startTimeMs = c.startTimeMs + hour)
        assertTrue(SportsHybridDiscovery.acceptsLink(c, stored))
        // the backend's card has no teams; same name, or same main event under another name
        assertTrue(SportsHybridDiscovery.acceptsLink(c, stored.copy(title = "UFC 332")))
        assertFalse(SportsHybridDiscovery.acceptsLink(c, stored.copy(title = "UFC 333", fight = SportsFight(listOf(bout(1, "Other One", "Other Two", main = true))))))
        assertFalse(SportsHybridDiscovery.acceptsLink(c, stored.copy(title = "UFC 333", fight = null)))
        assertFalse(SportsHybridDiscovery.acceptsLink(c, stored.copy(id = "dev_0123")))
        assertFalse(SportsHybridDiscovery.acceptsLink(c, stored.copy(startTimeMs = c.startTimeMs + 13 * hour)))
        assertFalse(SportsHybridDiscovery.acceptsLink(c, stored.copy(leagueId = "pfl")))
        assertFalse("a team game is never a card", SportsHybridDiscovery.acceptsLink(c, soccer().event.copy(id = "evt_0123456789abcdef", leagueId = "ufc", startTimeMs = c.startTimeMs)))
    }

    @Test fun soccerAndUfcAreAskedOnlyNearKickoffOrInView() {
        val far = soccer(start = now0 + 3 * 24 * hour)
        assertFalse(SportsChannelMatch.askNow(far, now0, emptySet()))
        assertTrue(SportsChannelMatch.askNow(far, now0, setOf("liga-portugal")))
        assertTrue(SportsChannelMatch.askNow(soccer(start = now0 + 23 * hour), now0, emptySet()))
        assertTrue(SportsChannelMatch.askNow(soccer(start = now0 - hour), now0, emptySet()))
        assertFalse(SportsChannelMatch.askNow(card(), now0, emptySet())) // 3 days ahead
        assertTrue(SportsChannelMatch.askNow(card(), now0, setOf("ufc")))
        // US team leagues: as in 4.6.5 (whenever the backend window allows)
        val m = NativeSportsMatch("n1", "nba", now0 + 5 * 24 * hour, NativeMatchState.PRE, null, NativeCompetitor("Boston Celtics", null, "BOS", null), NativeCompetitor("New York Knicks", null, "NY", null), now0)
        assertTrue(SportsChannelMatch.askNow(SportsLinkCandidate(SportsHybridDiscovery.toEvent(m, "nba")!!, m), now0, emptySet()))
    }

    // ---- team_feed, order, language ----------------------------------------------------------------------------------

    private fun ch(id: String, reason: String, conf: Int, language: String? = null) =
        """{"channelId":"$id","remoteId":"r$id","epgChannelId":null,"name":"N $id","category":null,"logoUrl":null,"networkKey":null,"confidence":$conf,"reason":"$reason"${language?.let { ",\"language\":\"$it\"" } ?: ""}}"""

    @Test fun guideVerifiedTeamChannelsAreAcceptedAtTheUsualConfidence() {
        assertTrue("team_feed" in SportsChannelMatch.ACCEPTED_REASONS)
        assertFalse("fuzzy" in SportsChannelMatch.ACCEPTED_REASONS)
        assertEquals(75, SportsChannelMatch.MIN_CONFIDENCE)
        assertEquals(10, SportsChannelMatch.MAX_CHANNELS)
        val body = """{"results":[{"status":"matched","channels":[${ch("a", "team_feed", 80)},${ch("b", "team_feed", 74)},${ch("c", "fuzzy", 99)},${ch("d", "event_channel", 90)}]}]}"""
        val r = SportsChannelMatch.parseResults(body)!!.single() as SportsChannelMatch.Answer.Matched
        assertEquals(listOf("a", "d"), r.channels.map { it.channelId })
    }

    @Test fun primaryAndBackupChannelsKeepTheBackendOrder_languageIgnored() {
        // Backend order: Portuguese primary, English backup, then more; an additive "language" field on some.
        val list = listOf(ch("pt1", "event_channel", 90, "pt"), ch("en1", "team_feed", 85, "en"), ch("pt2", "event_channel", 95)) +
            (1..10).map { ch("x$it", "network_exact", 99, "en") }
        val r = SportsChannelMatch.parseResults("""{"results":[{"status":"matched","channels":[${list.joinToString(",")}]}]}""")!!.single()
        val ids = (r as SportsChannelMatch.Answer.Matched).channels.map { it.channelId }
        assertEquals(listOf("pt1", "en1", "pt2", "x1", "x2", "x3", "x4", "x5", "x6", "x7"), ids) // no re-ranking by confidence
        // Embedded backend event channels: same order, language ignored, nothing filtered there.
        val event = JSONObject("""{"id":"evt_0123456789abcdef","leagueId":"liga-portugal","startTime":"2026-12-16T21:00:00Z",
            "home":{"name":"SL Benfica"},"away":{"name":"FC Porto"},"status":"SCHEDULED","channels":[${list.take(3).joinToString(",")}]}""")
        val parsed = SportsApiParser.parseEvent(event)
        assertNotNull(parsed)
        assertEquals(listOf("pt1", "en1", "pt2"), parsed!!.channels.map { it.channelId })
        assertEquals(SportsApiParser.parseChannels(JSONArray(list.take(3).map { it.replace(Regex(",\"language\":\"[a-z]+\""), "") }.toString())), parsed.channels)
    }
}
