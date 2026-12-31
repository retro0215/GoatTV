package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * Sports repair, Android side (13 Dec 2026): stuck-game expiry (P0-c), per-league empty states, team artwork for
 * device games from the backend directory (P1-d), fallbacks, league / channel artwork and catalog (TV listings) games.
 * Pure rules only; the same in every brand.
 */
class SportsParityRepairTest {
    private val h = 3_600_000L
    private val min = 60_000L
    private val now = 1_800_000_000_000L
    private val nba = SportsLeague("nba", "NBA", "NBA", 3, "basketball", "team")
    private val nfl = SportsLeague("nfl", "NFL", "NFL", 1, "football", "team")
    private val epl = SportsLeague("eng.1", "Premier League", "EPL", 10, "soccer", "team")
    private val ucl = SportsLeague("uefa.champions", "Champions League", "UCL", 11, "soccer", "team")
    private val mlb = SportsLeague("mlb", "MLB", "MLB", 8, "baseball", "team")

    private fun team(name: String, short: String? = null, abbr: String? = null, id: String? = null, logo: String? = null) =
        SportsTeam(id = id, name = name, shortName = short, abbreviation = abbr, logoUrl = logo, score = null)

    private fun event(
        id: String,
        league: String = "nba",
        status: SportsEventStatus = SportsEventStatus.LIVE,
        start: Long = now - h,
        updated: Long = now - min,
        home: SportsTeam = team("Boston Celtics", "Celtics", "BOS"),
        away: SportsTeam = team("Miami Heat", "Heat", "MIA"),
        source: String? = null,
    ) = SportsEvent(id, league, null, away, home, start, status, null, null, 10, emptyList(), updated, source = source)

    private fun slate(vararg events: SportsEvent, leagues: List<SportsLeague> = listOf(nfl, nba, epl, ucl, mlb)) =
        SportsSlate(leagues, emptyList(), events.associateBy { it.id }, "c", now, now)

    // ---- requirement 3: stuck games -----------------------------------------------------------------------------

    @Test fun aStuckLiveGameExpiresLikeTheBackendRule() {
        // NBA: 3.5 h + 2 h margin = 5.5 h after the start, and no change for 30 min.
        assertFalse(SportsGameExpiry.isExpired(event("a", start = now - 5 * h), "basketball", now - 0))
        assertTrue(SportsGameExpiry.isExpired(event("a", start = now - 6 * h, updated = now - h), "basketball", now))
        // Still changing (a real marathon game): kept.
        assertFalse(SportsGameExpiry.isExpired(event("a", start = now - 6 * h, updated = now - 10 * min), "basketball", now))
        // DELAYED doubles the maximum length: 7 h + 2 h.
        assertFalse(SportsGameExpiry.isExpired(event("a", status = SportsEventStatus.DELAYED, start = now - 8 * h, updated = now - 3 * h), "basketball", now))
        assertTrue(SportsGameExpiry.isExpired(event("a", status = SportsEventStatus.DELAYED, start = now - 10 * h, updated = now - 3 * h), "basketball", now))
        // Finished states are never expired (and nothing is ever turned into FINAL).
        for (s in listOf(SportsEventStatus.FINAL, SportsEventStatus.CANCELED, SportsEventStatus.POSTPONED)) {
            assertFalse(SportsGameExpiry.isExpired(event("a", status = s, start = now - 20 * h, updated = now - 20 * h), "basketball", now))
        }
        // Unknown sport: the backend's 4 h default.
        assertFalse(SportsGameExpiry.isExpired(event("a", league = "xyz", start = now - 5 * h - 59 * min, updated = 0), null, now))
        assertTrue(SportsGameExpiry.isExpired(event("a", league = "xyz", start = now - 6 * h - min, updated = 0), null, now))
        // League → sport from the backend list, else the device leagues it knows.
        assertEquals("soccer", SportsGameExpiry.sportOf("eng.1", listOf(epl)))
        assertEquals("football", SportsGameExpiry.sportOf("ncaaf", emptyList()))
    }

    @Test fun stuckGamesLeaveTheSlateAndAreNeverListedAsLive() {
        val stuck = event("stuck", start = now - 7 * h, updated = now - 6 * h)
        val fresh = event("fresh", start = now - h)
        val longLive = event("marathon", league = "mlb", start = now - 19 * h, updated = now - 5 * min) // still changing
        val pruned = SportsSlateLogic.prune(mapOf("stuck" to stuck, "fresh" to fresh, "marathon" to longLive), now, listOf(nba, mlb))
        assertEquals(setOf("fresh", "marathon"), pruned.keys)
        // Kept as last-known-good but expired since: no section lists it (also Popular).
        val s = slate(stuck, fresh).copy(popularIds = listOf("stuck", "fresh"))
        val sections = SportsSlateLogic.sections(s, "", "Popular", nowMs = now)
        assertTrue(sections.flatMap { it.events }.none { it.id == "stuck" })
        assertEquals(listOf("fresh"), sections.first { it.key == SportsSlateLogic.POPULAR_KEY }.events.map { it.id })
        // /home: never enters the slate.
        val home = SportsHomePayload(0, "c", listOf(nba), emptyList(), listOf(stuck, fresh))
        assertEquals(setOf("fresh"), SportsSlateLogic.fromHome(home, now).eventsById.keys)
    }

    private fun competitor(name: String, short: String, abbr: String, score: String? = null) = NativeCompetitor(name, short, abbr, score)

    private fun match(id: String, state: NativeMatchState, start: Long, updated: Long, cachedAt: Long? = null) = NativeSportsMatch(
        providerEventId = id, leagueSlug = "nba", startTimeMs = start, state = state, detail = "Q4 0:01",
        home = competitor("Boston Celtics", "Celtics", "BOS", "99"), away = competitor("Miami Heat", "Heat", "MIA", "98"),
        updatedAtMs = updated, cachedAtMs = cachedAt,
    )

    @Test fun stuckDeviceGamesAreNeverDiscoveredOrUsed() {
        val window = mapOf("nba" to (now - 18 * h)..(now + 48 * h))
        val stuck = match("1", NativeMatchState.IN, now - 7 * h, now - 6 * h)
        val live = match("2", NativeMatchState.IN, now - h, now - min)
        assertTrue(SportsGameExpiry.isExpired(stuck, "nba", now))
        assertFalse(SportsGameExpiry.isExpired(live, "nba", now))
        assertEquals(emptyList<SportsHybridDiscovery.Discovered>(), SportsHybridDiscovery.discover(emptyList(), listOf(stuck), window, now))
        assertEquals(1, SportsHybridDiscovery.discover(emptyList(), listOf(live), window, now).size)
        // A cached copy counts from when it was fetched, not from a later re-read.
        assertTrue(SportsGameExpiry.isExpired(match("3", NativeMatchState.IN, now - 7 * h, updated = now - min, cachedAt = now - 5 * h), "nba", now))
        // Finished device games are not "stuck".
        assertFalse(SportsGameExpiry.isExpired(match("4", NativeMatchState.POST, now - 20 * h, now - 20 * h), "nba", now))
    }

    // ---- requirement 2: per-league empty states -----------------------------------------------------------------

    @Test fun emptyLeaguesKeepARowAfterTheRowsWithGames() {
        val s = slate(event("g1", league = "nba", status = SportsEventStatus.SCHEDULED, start = now + h))
        val rows = SportsSlateLogic.sections(s, "", "Popular", mapOf("soccer" to "Soccer"), nowMs = now, includeEmptyLeagues = true)
        assertEquals(listOf("league:nba", "league:nfl", "sport:soccer", "league:mlb"), rows.map { it.key })
        assertFalse(rows[0].isEmptyLeague)
        assertTrue(rows.drop(1).all { it.isEmptyLeague && it.events.isEmpty() })
        // An empty sport group lists all of its competitions (subtitle) and keeps its localized title.
        val soccer = rows.first { it.key == "sport:soccer" }
        assertEquals("Soccer", soccer.title)
        assertEquals(listOf("eng.1", "uefa.champions"), soccer.competitions.map { it.id })
        // Default (and while searching): empty leagues are omitted as before.
        assertEquals(listOf("league:nba"), SportsSlateLogic.sections(s, "", "Popular", nowMs = now).map { it.key })
        assertEquals(listOf("league:nba"), SportsSlateLogic.sections(s, "celtics", "Popular", nowMs = now, includeEmptyLeagues = false).map { it.key })
        // Popular is never an "empty league".
        assertFalse(SportsEventSection(SportsSlateLogic.POPULAR_KEY, "Popular", null, emptyList()).isEmptyLeague)
    }

    @Test fun aLeagueWhoseOnlyGameIsStuckShowsTheEmptyState() {
        val s = slate(event("stuck", start = now - 7 * h, updated = now - 6 * h), leagues = listOf(nba))
        val rows = SportsSlateLogic.sections(s, "", "Popular", nowMs = now, includeEmptyLeagues = true)
        assertEquals(listOf("league:nba"), rows.map { it.key })
        assertTrue(rows.single().isEmptyLeague)
    }

    // 14 Dec (owner-approved fix): the non-focusable empty row was never scrolled into view on the onn, so empty
    // leagues were unreachable. The row now holds exactly one focusable status card; see SportsEmptyLeagueAccessTest.
    @Test fun theEmptyRowIsLocalizedAndReachable() {
        val strings = java.io.File("src/main/res/values/strings.xml").readText()
        // 4.6.6: the empty row says upcoming fixtures will appear (soccer look-ahead fills it, SOC-LOOKAHEAD-001).
        assertTrue(strings.contains("<string name=\"sports_league_no_games\">No games today. Upcoming fixtures will appear here.</string>"))
        assertTrue(strings.contains("<string name=\"sports_source_tv_listings\">Schedule from TV listings</string>"))
        val ui = java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsEventUi.kt").readText()
        val row = ui.substringAfter("fun SportsEmptyLeagueRow(").substringBefore("\n}\n")
        assertTrue(row.contains("R.string.sports_league_no_games"))
        assertEquals("exactly one focusable card", 1, Regex("FocusableSurface\\(").findAll(row).count())
    }

    // ---- requirement 4: team identity + artwork from the backend directory ------------------------------------

    private val celtics = team("Boston Celtics", "Celtics", "BOS", id = "nba.bos", logo = "https://api.example/teams/nba.bos.png")
    private val heat = team("Miami Heat", "Heat", "MIA", id = "nba.mia", logo = null)
    private val miamiOh = team("Miami (OH) RedHawks", "Miami (OH)", "MIA", id = "ncaab.miami-oh")

    @Test fun directoryMatchUsesTheTeamIdentityRuleNeverAnAbbreviationAlone() {
        assertSame(celtics, SportsTeamDirectory.match(team("Boston Celtics"), listOf(celtics, heat)))
        assertSame(heat, SportsTeamDirectory.match(team("Heat of Miami", "Heat", "MIA"), listOf(celtics, heat))) // abbr AND short name
        assertNull(SportsTeamDirectory.match(team("Miami Hurricanes", "Hurricanes", "MIA"), listOf(heat, miamiOh))) // abbreviation alone
        // Two directory teams with the same identity: ambiguous, nothing attached.
        assertNull(SportsTeamDirectory.match(team("Boston Celtics"), listOf(celtics, celtics.copy(id = "nba.bos2"))))
        assertEquals("Boston Celtics", SportsTeamDirectory.query(team("Boston  Celtics%")))
        assertNull(SportsTeamDirectory.query(team("x")))
    }

    private fun devEvent(home: SportsTeam, away: SportsTeam, league: String = "nba") =
        event("dev_0123456789abcdef0123", league = league, home = home, away = away)

    @Test fun deviceGamesGetTheBackendIdentityAndOnlyTheServedLogo() = runBlocking {
        val asked = ArrayList<Pair<String, String?>>()
        val directory = SportsTeamDirectory { league, q ->
            asked += league to q
            SportsApiResult.Success(listOf(SportsDirectoryTeam("nba", celtics), SportsDirectoryTeam("nba", heat)))
        }
        val backendGame = event("evt_0123456789abcdef0123", home = team("Boston Celtics"), away = team("Miami Heat"))
        val dev = devEvent(team("Boston Celtics", "Celtics", "BOS"), team("Miami Heat", "Heat", "MIA"))
        // A device-only update never sends anything.
        assertEquals(listOf(dev, backendGame), directory.resolve(listOf(dev, backendGame), now, askBackend = false))
        assertEquals(0, directory.requests)
        val out = directory.resolve(listOf(dev, backendGame), now, askBackend = true)
        assertEquals(listOf("nba" to null), asked)
        val r = out[0]
        assertEquals("nba.bos", r.home!!.id); assertEquals("https://api.example/teams/nba.bos.png", r.home!!.logoUrl)
        assertEquals("nba.mia", r.away!!.id); assertNull(r.away!!.logoUrl) // the backend serves none: fallback badge
        assertSame(backendGame, out[1]) // backend games keep the backend's own record
        // Cached for hours: the next refresh asks nothing.
        directory.resolve(listOf(dev), now + h, askBackend = true)
        assertEquals(1, asked.size)
    }

    @Test fun longCollegeDirectoriesAreAskedByNameAFewAtATime() = runBlocking {
        val asked = ArrayList<String?>()
        val filler = (1..100).map { SportsDirectoryTeam("ncaab", team("School $it", id = "ncaab.s$it")) }
        val directory = SportsTeamDirectory { _, q ->
            asked += q
            if (q == null) SportsApiResult.Success(filler)
            else if (q == "Duke Blue Devils") SportsApiResult.Success(listOf(SportsDirectoryTeam("ncaab", team("Duke Blue Devils", "Duke", "DUKE", id = "ncaab.duke", logo = "https://api.example/duke.png"))))
            else SportsApiResult.Unavailable(SportsApiResult.Reason.SERVER)
        }
        val games = (1..10).map { i -> devEvent(team("Duke Blue Devils", "Duke", "DUKE"), team("Away $i"), "ncaab").copy(id = "dev_%020x".format(i)) }
        val out = directory.resolve(games, now, askBackend = true)
        assertEquals(null, asked.first())
        assertTrue(asked.size - 1 <= SportsTeamDirectory.MAX_LOOKUPS_PER_PASS)
        assertEquals("https://api.example/duke.png", out.first().home!!.logoUrl)
        // Failures are kept too (no hammering): the same refresh again asks nothing new for the same names.
        val before = asked.size
        directory.resolve(games.take(1), now + min, askBackend = true)
        assertEquals(before, asked.size)
    }

    @Test fun aFailingDirectoryChangesNothing() = runBlocking {
        val directory = SportsTeamDirectory { _, _ -> SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK) }
        val dev = devEvent(team("Boston Celtics"), team("Miami Heat"))
        assertEquals(listOf(dev), directory.resolve(listOf(dev), now, askBackend = true))
    }

    @Test fun teamsPageParsingAndPath() {
        val body = JSONObject().put("teams", JSONArray(listOf(
            SportsFixtures.team("nba.bos", "Boston Celtics", "Celtics", "BOS").put("leagueId", "nba").put("art", JSONObject("""{"abbr":"BOS","palette":7}""")),
            SportsFixtures.team("nba.x", "No League", "X", "X"), // no leagueId: dropped
            SportsFixtures.team("nba.bad", "Bad Logo", "B", "BAD", logo = "ftp://x").put("leagueId", "nba").put("art", JSONObject("""{"palette":99}""")),
        ))).toString()
        val teams = SportsApiParser.parseTeamsPage(body)!!
        assertEquals(listOf("nba.bos", "nba.bad"), teams.map { it.team.id })
        assertEquals(7, teams[0].team.paletteIndex); assertEquals("BOS", teams[0].team.artAbbreviation)
        assertNull(teams[1].team.logoUrl); assertNull(teams[1].team.paletteIndex)
        assertEquals("/sports/teams?league=ncaab&q=Duke+Blue+Devils", SportsApiClient.teamsPath("ncaab", "Duke Blue Devils"))
        assertEquals("/sports/teams?league=nba", SportsApiClient.teamsPath("nba", null))
    }

    // ---- requirements 5 + 6: fallbacks ---------------------------------------------------------------------------

    @Test fun fallbackTextAndColoursAreDeterministic() {
        assertEquals("BOS", SportsArtworkStyle.teamBadge(team("Boston Celtics", "Celtics", "BOS")))
        assertEquals("UCON", SportsArtworkStyle.teamBadge(team("UConn Huskies", abbr = "UCONN")))
        assertEquals("DBD", SportsArtworkStyle.teamBadge(team("Duke Blue Devils")))
        assertEquals("CELT", SportsArtworkStyle.teamBadge(team("Boston Celtics", "Celtics")))
        assertEquals("X", SportsArtworkStyle.teamBadge(team("Boston", abbr = "BOS").copy(artAbbreviation = "X")))
        assertEquals("E2", SportsArtworkStyle.channelInitials("US: ESPN 2 HD"))
        assertEquals("SS", SportsArtworkStyle.channelInitials("Sky Sports Main Event FHD"))
        assertEquals("TS", SportsArtworkStyle.channelInitials("TSN1"))
        assertEquals("", SportsArtworkStyle.channelInitials("|||"))
        // Same input → same slot, on every device and brand; always inside the palette.
        val a = SportsArtworkStyle.paletteIndex("nba.bos")
        assertEquals(a, SportsArtworkStyle.paletteIndex(" NBA.BOS "))
        assertTrue((0 until 500).map { SportsArtworkStyle.paletteIndex("team-$it") }.all { it in 0 until SportsArtworkStyle.PALETTE_SIZE })
        assertEquals(SportsArtworkStyle.PALETTE_SIZE, SportsArtworkStyle.PALETTE.size)
        assertEquals(3, SportsArtworkStyle.teamPalette(team("Boston").copy(paletteIndex = 3)))
        assertEquals(SportsArtworkStyle.paletteIndex("nba.bos"), SportsArtworkStyle.teamPalette(team("Boston Celtics", id = "nba.bos")))
        assertEquals(0xFFFFFFFF, SportsArtworkStyle.textOn(0xFF1E4E8C))
        assertEquals(0xFF111111, SportsArtworkStyle.textOn(0xFFF2F4F5))
    }

    @Test fun failuresAreCountedByKindAndReasonWithoutUrlsAndNotRetried() {
        SportsArtworkFailures.reset()
        try {
            val url = "https://provider.example/logo.png?username=secret"
            assertEquals(url, sportsArtworkUrl(url))
            SportsArtworkFailures.record(SportsArtworkKind.CHANNEL, SportsArtworkStyle.reasonOf(java.net.UnknownHostException("x")), url)
            assertNull(sportsArtworkUrl(url)) // suppressed for the session
            assertEquals(mapOf("channel/dns" to 1), SportsArtworkFailures.snapshot())
            assertTrue(SportsArtworkFailures.snapshot().keys.none { it.contains("provider") || it.contains("secret") })
            assertNull(sportsArtworkUrl("ftp://x")); assertNull(sportsArtworkUrl(" ")); assertNull(sportsArtworkUrl(null))
            assertEquals("tls", SportsArtworkStyle.reasonOf(javax.net.ssl.SSLHandshakeException("x")))
            assertEquals("timeout", SportsArtworkStyle.reasonOf(java.net.SocketTimeoutException()))
            assertEquals("decode", SportsArtworkStyle.reasonOf(IllegalStateException("bad image")))
            class HttpException(m: String) : RuntimeException(m)
            assertEquals("http4xx", SportsArtworkStyle.reasonOf(HttpException("HTTP 404")))
            assertEquals("http5xx", SportsArtworkStyle.reasonOf(HttpException("HTTP 503")))
            // Bounded keys.
            repeat(200) { SportsArtworkFailures.record(SportsArtworkKind.TEAM, "r$it", "https://x/$it") }
            assertTrue(SportsArtworkFailures.snapshot().size <= SportsArtworkFailures.MAX_KEYS)
        } finally {
            SportsArtworkFailures.reset()
        }
    }

    @Test fun everySportsImageSiteUsesTheFallbackFirstPrimitive() {
        val root = java.io.File("src/main/java/tv/own/owntv/features/sports")
        val bare = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "SportsArtwork.kt" }
            .filter { it.readText().contains("AsyncImage(") }.map { it.name }.toList()
        assertEquals(emptyList<String>(), bare)
        // No brand-specific artwork code: nothing in a flavor source set overrides it.
        val flavors = listOf("goat", "allaccess", "fivestar", "supreme").map { java.io.File("src/$it/java") }.filter { it.exists() }
        assertTrue(flavors.flatMap { d -> d.walkTopDown().filter { it.isFile }.toList() }.none { it.readText().contains("SportsArtwork") })
    }

    @Test fun leagueLogosAreParsedAndOptional() {
        val home = SportsApiParser.parseHome(JSONObject().put("cursor", "c").put("events", JSONArray())
            .put("leagues", JSONArray(listOf(
                JSONObject("""{"id":"nfl","name":"NFL","shortName":"NFL","order":1,"sport":"football","logoUrl":"https://api.example/leagues/nfl.png"}"""),
                JSONObject("""{"id":"nba","name":"NBA","shortName":"NBA","order":2,"sport":"basketball","logoUrl":null}"""),
                JSONObject("""{"id":"nhl","name":"NHL","order":3,"logoUrl":"javascript:x"}"""),
            ))).toString())!!
        assertEquals(listOf("https://api.example/leagues/nfl.png", null, null), home.leagues.map { it.logoUrl })
    }

    @Test fun whereToWatchShowsTheCustomersOwnChannelLogo() {
        val local = ChannelEntity(id = 5, sourceId = 7, name = "ESPN HD", logoUrl = "https://provider.example/espn.png", streamUrl = "local", remoteId = "r5")
        val ref = SportsChannelRef("ch1", "r5", null, "ESPN HD", "USA | Sports", null, "espn", 90, "exact")
        val rows = SportsWatchPresentation.rows(event("evt_0123456789abcdef0123"), listOf(ResolvedSportsChannel(ref, local)), null)
        assertEquals("https://provider.example/espn.png", rows.single().logoUrl)
        val noLogo = SportsWatchPresentation.rows(event("evt_0123456789abcdef0123"), listOf(ResolvedSportsChannel(ref, local.copy(logoUrl = null))), null)
        assertNull(noLogo.single().logoUrl)
        assertEquals("EE", SportsArtworkStyle.channelInitials("ESPN HD Extra")) // the row's fallback when the logo is missing or broken
    }

    // ---- requirement 7: catalog (TV listings) games and channel links ------------------------------------------

    private fun catalogJson(status: String, stale: Boolean = false) = SportsFixtures.event(
        "evt_cat0123456789abcdef0123", league = "nba", status = status,
        home = SportsFixtures.team("nba.bos", "Boston Celtics", "Celtics", "BOS", score = "101"),
        away = SportsFixtures.team("nba.mia", "Miami Heat", "Heat", "MIA", score = "99"),
        broadcasts = emptyList(),
        channels = JSONArray(listOf(JSONObject("""{"channelId":"c1","remoteId":"123","epgChannelId":"espn.us","name":"ESPN","category":"USA Sports","logoUrl":null,"networkKey":"espn","confidence":95,"reason":"catalog-slot"}"""))),
    ).put("source", "catalog").put("sourceNote", "Schedule from TV listings").apply { if (stale) put("statusStale", true).put("providerStatus", "SCHEDULED") }

    @Test fun catalogGamesNeverShowAScoreOrLiveBadge() {
        for (status in listOf("SCHEDULED", "UNKNOWN", "LIVE", "FINAL", "DELAYED")) {
            val e = SportsFixtures.parsed(catalogJson(status, stale = status == "UNKNOWN"))
            assertTrue(status, e.isListingOnly)
            assertFalse(status, e.showsScores)
            assertFalse(status, e.isLive)
            assertNull(e.home!!.score); assertNull(e.away!!.score)
            assertTrue(status, e.status == SportsEventStatus.SCHEDULED || e.status == SportsEventStatus.UNKNOWN)
            assertEquals(SportsEventPresentation.Status.Scheduled, SportsEventPresentation.status(e))
            assertTrue(SportsEventPresentation.fromTvListings(e))
            assertEquals("Schedule from TV listings", e.sourceNote)
        }
        assertTrue(SportsFixtures.parsed(catalogJson("UNKNOWN", stale = true)).statusStale)
        // Ingested games are unaffected.
        val normal = SportsFixtures.parsed(SportsFixtures.event("evt_0123456789abcdef0123", status = "LIVE", home = SportsFixtures.team("nfl.phi", "Philadelphia Eagles", "Eagles", "PHI", score = "7")))
        assertFalse(normal.isListingOnly); assertTrue(normal.showsScores); assertFalse(SportsEventPresentation.fromTvListings(normal))
    }

    /**
     * WAS: catalog games were never overlaid by device data. R3 (owner, 14 Dec 2026): the device feed (ESPN) pairs with a
     * catalog game of the SAME teams within 3 h and applies its start, live state and score; the listing channels stay.
     */
    @Test fun catalogGamesKeepTheirChannelLinksAndTakeTheFeedsLiveStateWhenPaired() {
        val e = SportsFixtures.parsed(catalogJson("SCHEDULED")).copy(startTimeMs = now - 10 * min, updatedAtMs = now - h)
        assertEquals(listOf("123"), e.channels.map { it.remoteId })
        assertEquals(
            listOf(SportsEventAction.WATCH, SportsEventAction.ADD_TO_MULTISCREEN, SportsEventAction.CLOSE),
            SportsEventPresentation.detailActions(verifiedChannelCount = 1, channelsEnabled = true),
        )
        val live = match("9", NativeMatchState.IN, now - 10 * min, now)
        assertEquals(e.id, SportsStatusOverlay.pair(listOf(e), listOf(live)).keys.single())
        val confirmed = SportsStatusOverlay.overlay(listOf(e), listOf(live)).single()
        assertTrue(confirmed.isLive); assertTrue(confirmed.showsScores); assertTrue(confirmed.feedConfirmed)
        assertEquals("99", confirmed.home!!.score)
        assertEquals(listOf("123"), confirmed.channels.map { it.remoteId })
        // A different matchup (other teams) never pairs with the catalog game.
        val other = live.copy(home = competitor("Chicago Bulls", "Bulls", "CHI", "1"))
        assertSame(e, SportsStatusOverlay.overlay(listOf(e), listOf(other)).single())
        // The same game from an ingested source IS overlaid (control).
        val ingested = e.copy(id = "evt_0123456789abcdef0123", source = null, sourceNote = null)
        assertNotEquals(ingested, SportsStatusOverlay.overlay(listOf(ingested), listOf(live)).single())
        // Catalog games are not Game Center events (no request is ever made for them).
        assertFalse(GameCenterApi.EVENT_ID.matches(e.id))
    }
}
