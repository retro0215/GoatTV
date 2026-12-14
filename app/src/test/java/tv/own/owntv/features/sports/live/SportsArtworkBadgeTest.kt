package tv.own.owntv.features.sports.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.BuildConfig
import tv.own.owntv.ui.theme.AccentColor

/**
 * Owner artwork decisions, 13 and 14 Dec 2026: league badges, custom team badges (colour from the verified team id),
 * channel badges, the approval-gated logo hook and the failure counter. Pure rules only; the same in every brand.
 */
class SportsArtworkBadgeTest {
    private fun team(name: String, short: String? = null, abbr: String? = null, id: String? = null, logo: String? = null) =
        SportsTeam(id = id, name = name, shortName = short, abbreviation = abbr, logoUrl = logo, score = null)

    private fun fixtureLeagueIds(): List<Pair<String, String>> =
        javaClass.classLoader!!.getResourceAsStream("sports/league-ids.txt")!!.bufferedReader().readLines()
            .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { it.split(Regex("\\s+")).let { p -> p[0] to p[1] } }

    // ---- league badges (13 Dec) ---------------------------------------------------------------------------------

    @Test fun everyLeagueIdInTheFixtureGetsABadge() {
        val ids = fixtureLeagueIds()
        assertTrue("fixture must list every backend league", ids.size >= 50)
        val expected = mapOf(
            "basketball" to SportsVisualKind.BASKETBALL, "football" to SportsVisualKind.FOOTBALL,
            "hockey" to SportsVisualKind.HOCKEY, "baseball" to SportsVisualKind.BASEBALL,
            "soccer" to SportsVisualKind.SOCCER, "mma" to SportsVisualKind.MMA,
        )
        SportsDeviceLeagueLogos.clear() // no device-feed league logo held (other tests parse saved scoreboards)
        for ((id, sport) in ids) {
            // With the backend's league record (no name, no logo: ids only) ...
            val league = SportsLeague(id, "", "", 0, sport, null)
            val label = SportsLeagueBadgeStyle.label(league, id)
            assertTrue("label for $id", label.isNotBlank())
            val glyph = SportsLeagueBadgeStyle.glyph(league, id)
            if (id == "ncaaf") assertEquals(SportsVisualKind.COLLEGE_FOOTBALL, glyph) else assertEquals("glyph for $id", expected.getValue(sport), glyph)
            // ... and without any record at all: still a label and a glyph (trophy for an unknown sport), never empty.
            assertTrue(SportsLeagueBadgeStyle.label(null, id).isNotBlank())
            SportsLeagueBadgeStyle.glyph(null, id)
            // A served league logo is requested (ESPN artwork authorized, 14 Dec); none served and no device-feed logo →
            // the badge.
            assertEquals("https://a.example/$id.png", SportsArtworkPolicy.leagueLogoUrl(league.copy(logoUrl = "https://a.example/$id.png")))
            assertNull(SportsArtworkPolicy.leagueLogoUrl(league))
        }
    }

    @Test fun badgesUseTheShortNameAndTheTrophyForUnknownSports() {
        val epl = SportsLeague("epl", "Premier League", "EPL", 1, "soccer", "team")
        assertEquals("EPL", SportsLeagueBadgeStyle.label(epl, "epl"))
        assertEquals("NBA", SportsLeagueBadgeStyle.label(null, "nba"))
        assertEquals(SportsVisualKind.BASKETBALL, SportsLeagueBadgeStyle.glyph(null, "nba")) // known league, no record
        assertEquals(SportsVisualKind.GENERIC, SportsLeagueBadgeStyle.glyph(null, "darts-world"))
        assertEquals(SportsVisualKind.BOXING, SportsLeagueBadgeStyle.glyph(SportsLeague("box", "Boxing", "Boxing", 1, "boxing", null), "box"))
        assertEquals(SportsVisualKind.GENERIC, SportsLeagueBadgeStyle.glyph(SportsLeague("x", "X", "X", 1, "cricket", null), "x"))
    }

    @Test fun eachBrandThemeGivesTheBadgeItsOwnColours() {
        // Each brand's default theme accent, as configured in the build script (DEFAULT_ACCENT per flavor).
        val script = java.io.File("build.gradle.kts").readText()
        val defaultAccent = Regex("""buildConfigField\("String", "DEFAULT_ACCENT", "\\"(\w+)\\""\)""").find(script)!!.groupValues[1]
        fun brandAccent(brand: String): String {
            val block = script.substringAfter("productFlavors {").substringAfter("create(\"$brand\") {").substringBefore("\n        }")
            return Regex("""DEFAULT_ACCENT", "\\"(\w+)\\""""").find(block)?.groupValues?.get(1) ?: defaultAccent
        }
        val brands = listOf("goat", "allaccess", "fivestar", "supreme").associateWith { AccentColor.valueOf(brandAccent(it)) }
        assertEquals(AccentColor.RED, brands["supreme"])
        // The running build's own brand uses exactly its configured accent.
        assertTrue(AccentColor.valueOf(BuildConfig.DEFAULT_ACCENT) in brands.values)
        for (dark in listOf(true, false)) {
            val colours = brands.mapValues { SportsLeagueBadgeStyle.colors(it.value, dark) }
            for ((brand, accent) in brands) assertEquals(brand, accent.primaryContainer(dark) to accent.onPrimaryContainer(dark), colours[brand])
            // Supreme's theme gives different badge colours from the TEAL brands (GoatTV / AllAccess / 5Star share TEAL).
            assertNotEquals(colours["supreme"], colours["goat"])
            // Every theme accent the customer can pick gives its own tile.
            assertEquals(AccentColor.entries.size, AccentColor.entries.map { SportsLeagueBadgeStyle.colors(it, dark) }.toSet().size)
        }
    }

    // ---- team badges (13 / 14 Dec) ------------------------------------------------------------------------------

    @Test fun teamColourComesFromTheStableIdNotTheAbbreviation() {
        val celta = team("Celta Vigo", "Celta", "CEL", id = "soccer.celta-vigo")
        val celtic = team("Celtic", "Celtic", "CEL", id = "soccer.celtic")
        assertEquals("CEL", SportsArtworkStyle.teamBadge(celta)); assertEquals("CEL", SportsArtworkStyle.teamBadge(celtic))
        assertNotEquals(SportsArtworkStyle.teamPalette(celta), SportsArtworkStyle.teamPalette(celtic))
        // Stable: same id → same colour whatever the names or abbreviation say.
        assertEquals(SportsArtworkStyle.teamPalette(celta), SportsArtworkStyle.teamPalette(celta.copy(name = "RC Celta", abbreviation = "RCC")))
        repeat(3) { assertEquals(9, SportsArtworkStyle.teamPalette(celta)) }
        // Badge text comes from the team record (the directory's abbreviation), never left empty for a real name.
        assertTrue(listOf("Boston Celtics", "Duke", "Paris Saint-Germain", "1. FC Köln").all { SportsArtworkStyle.teamBadge(team(it)).isNotEmpty() })
        assertEquals("Celta Vigo", SportsArtworkStyle.displayName(celta, roomChars = 20))
        assertEquals("Celta", SportsArtworkStyle.displayName(celta, roomChars = 6))
        assertEquals("Celtic", SportsArtworkStyle.displayName(team("Celtic"), roomChars = 2)) // no short name: the full one
    }

    @Test fun deviceGamesTakeTheBadgeTextAndColourFromTheDirectoryRecord() = kotlinx.coroutines.runBlocking {
        val record = team("Celtic", "Celtic", "CEL", id = "soccer.celtic", logo = "https://api.example/celtic.png")
        val directory = SportsTeamDirectory { _, _ -> SportsApiResult.Success(listOf(SportsDirectoryTeam("spfl", record))) }
        val dev = SportsEvent(
            "dev_0123456789abcdef0123", "spfl", null, team("Rangers", "Rangers"), team("Celtic", "Celtic"),
            1_800_000_000_000L, SportsEventStatus.LIVE, null, null, 10, emptyList(), 1_800_000_000_000L,
        )
        val home = directory.resolve(listOf(dev), 1_800_000_000_000L, askBackend = true)[0].home!!
        assertEquals("soccer.celtic", home.id)
        assertEquals("CEL", SportsArtworkStyle.teamBadge(home))
        assertEquals(SportsArtworkStyle.paletteIndex("soccer.celtic"), SportsArtworkStyle.teamPalette(home))
        // The directory record's logo (the 970 stored team-logo mappings) is the device game's primary artwork.
        assertEquals("https://api.example/celtic.png", SportsArtworkPolicy.teamLogoUrl(home))
    }

    // ---- logo policy (owner 14 Dec: ESPN data and artwork authorized; real logos primary, badges fallback) --------

    @Test fun servedEspnLogosArePrimaryAndBadgesAreTheFallback() {
        val mode = SportsArtworkPolicy.mode
        try {
            assertEquals(SportsArtworkPolicy.Mode.SERVED, mode) // the default in every brand
            val espn = team("Boston Celtics", id = "nba.bos", logo = "https://a.espncdn.com/i/teamlogos/nba/500/bos.png")
            assertEquals("https://a.espncdn.com/i/teamlogos/nba/500/bos.png", SportsArtworkPolicy.teamLogoUrl(espn))
            assertNull(SportsArtworkPolicy.teamLogoUrl(espn.copy(logoUrl = null))) // no logo → badge
            assertEquals("https://a.example/flag.png", SportsArtworkPolicy.personImageUrl("https://a.example/flag.png"))
            val approved = espn.copy(logoUrl = "https://art.example/nba.bos.png", logoApproved = true)
            // The older switches still work.
            SportsArtworkPolicy.mode = SportsArtworkPolicy.Mode.APPROVED_ONLY
            assertNull(SportsArtworkPolicy.teamLogoUrl(espn))
            assertEquals("https://art.example/nba.bos.png", SportsArtworkPolicy.teamLogoUrl(approved))
            assertNull(SportsArtworkPolicy.personImageUrl("https://a.example/flag.png"))
            SportsArtworkPolicy.mode = SportsArtworkPolicy.Mode.BADGE_ONLY
            assertNull(SportsArtworkPolicy.teamLogoUrl(approved))
            assertNull(SportsArtworkPolicy.personImageUrl("https://a.example/flag.png"))
        } finally {
            SportsArtworkPolicy.mode = mode
        }
    }

    @Test fun theApprovalHintIsParsedStrictly() {
        fun parsed(json: String) = SportsApiParser.parseTeam(JSONObject(json))!!.logoApproved
        assertFalse(parsed("""{"name":"A","logoUrl":"https://x.example/a.png"}"""))
        assertTrue(parsed("""{"name":"A","logoUrl":"https://x.example/a.png","logoApproved":true}"""))
        assertFalse(parsed("""{"name":"A","logoApproved":"true"}""")) // a string is not a boolean
        assertFalse(parsed("""{"name":"A","logoApproved":1}"""))
        assertTrue(parsed("""{"name":"A","art":{"source":"approved"}}"""))
        assertFalse(parsed("""{"name":"A","art":{"source":"espn"}}"""))
        assertFalse(parsed("""{"name":"A","art":"approved"}"""))
        val home = SportsApiParser.parseHome(
            """{"cursor":"c","events":[],"leagues":[{"id":"nba","name":"NBA","logoUrl":"https://x.example/nba.png","logoApproved":true},{"id":"nfl","name":"NFL","logoUrl":"https://x.example/nfl.png"}]}""",
        )!!
        assertEquals(listOf(true, false), home.leagues.map { it.logoApproved })
        // Default mode: both served league logos are used, approved or not.
        assertEquals("https://x.example/nba.png", SportsArtworkPolicy.leagueLogoUrl(home.leagues[0]))
        assertEquals("https://x.example/nfl.png", SportsArtworkPolicy.leagueLogoUrl(home.leagues[1]))
    }

    @Test fun everyScreenTakesTeamArtworkThroughThePolicy() {
        val root = java.io.File("src/main/java/tv/own/owntv/features/sports")
        val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        // Team artwork and accents go through the policy: no screen passes team.logoUrl to an image or the accent loader.
        val offenders = files.filter { f ->
            val t = f.readText()
            Regex("""rememberTeamAccent\(\s*[\w.?!]+\.logoUrl""").containsMatchIn(t) || Regex("""url\s*=\s*team\.logoUrl""").containsMatchIn(t)
        }.map { it.name }
        assertEquals(emptyList<String>(), offenders)
        val art = java.io.File(root, "live/SportsArtwork.kt").readText()
        assertTrue(art.contains("url = SportsArtworkPolicy.teamLogoUrl(team)"))
        // The same badge component on every Sports surface.
        val ui = files.associate { it.name to it.readText() }
        assertTrue(ui.getValue("SportsEventUi.kt").contains("SportsTeamBadge(team, size)"))
        assertTrue(ui.getValue("SportsFightUi.kt").contains("SportsPersonBadge("))
        assertTrue(ui.getValue("SportsGameCenterUi.kt").contains("SportsPersonBadge("))
        assertTrue(ui.getValue("SportsWatchUi.kt").contains("TeamLogo(it, size = 36.dp)"))
        assertTrue(ui.getValue("SportsWatchUi.kt").contains("SportsChannelArtwork("))
        listOf("SportsEventUi.kt", "SportsFightUi.kt", "SportsGameCenterUi.kt").forEach { assertTrue(it, ui.getValue(it).contains("CompetitionChip(")) }
        assertTrue(ui.getValue("SportsEventUi.kt").contains("fun CompetitionChip(label: String, league: SportsLeague?, leagueId: String)"))
    }

    // ---- fallback on failure + failure counter ------------------------------------------------------------------

    @Test fun anImageFailureKeepsTheFallbackAndIsNotRetried() {
        SportsArtworkFailures.reset()
        try {
            val url = "https://art.example/nba.bos.png"
            var s = SportsArtworkLoad.State()
            assertTrue(SportsArtworkLoad.fallbackVisible(s)) // loading: badge visible
            assertTrue(SportsArtworkLoad.imageAttempted(url, s))
            assertFalse(SportsArtworkLoad.imageAttempted(null, s)) // no URL: nothing asked
            s = SportsArtworkLoad.onError(s, SportsArtworkKind.TEAM, java.io.IOException("reset"), url)
            assertTrue(SportsArtworkLoad.fallbackVisible(s)) // failure: badge stays, never a broken image
            assertFalse(SportsArtworkLoad.imageAttempted(url, s))
            assertNull(sportsArtworkUrl(url)) // suppressed for the session
            assertFalse(SportsArtworkLoad.fallbackVisible(SportsArtworkLoad.onSuccess(SportsArtworkLoad.State()))) // only a success hides it
        } finally {
            SportsArtworkFailures.reset()
        }
    }

    @Test fun theFailureCounterNeverHoldsCredentialsAddressesOrUrls() {
        SportsArtworkFailures.reset()
        try {
            val secret = "http://john:hunter2@192.168.1.20:25461/images/espn.png?username=john&password=hunter2"
            class HttpException(m: String) : RuntimeException(m)
            val errors = listOf(
                java.net.UnknownHostException("192.168.1.20"),
                HttpException("HTTP 401: $secret"),
                java.io.IOException("failed to connect to /10.0.0.5:8080 $secret"),
                javax.net.ssl.SSLHandshakeException(secret),
                IllegalStateException(secret),
                RuntimeException(secret, java.net.SocketTimeoutException(secret)),
            )
            for (kind in SportsArtworkKind.entries) for (e in errors) SportsArtworkLoad.onError(SportsArtworkLoad.State(), kind, e, secret)
            val reasons = setOf("dns", "tls", "timeout", "http4xx", "http5xx", "http", "network", "decode")
            val keys = SportsArtworkFailures.snapshot().keys
            assertTrue(keys.isNotEmpty())
            for (k in keys) {
                val (kind, reason) = k.split('/')
                assertTrue(k, SportsArtworkKind.entries.any { it.name.lowercase() == kind })
                assertTrue(k, reason in reasons)
                assertFalse(k, Regex("""\d+\.\d+|:|@|//|https?:|john|hunter|password|username""").containsMatchIn(k))
            }
            // Nothing in the artwork code writes to the log.
            val art = java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsArtwork.kt").readText()
            assertFalse(Regex("""\bLog\.|Timber|println""").containsMatchIn(art))
        } finally {
            SportsArtworkFailures.reset()
        }
    }
}
