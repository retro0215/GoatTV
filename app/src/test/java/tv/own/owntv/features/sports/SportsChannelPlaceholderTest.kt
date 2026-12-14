package tv.own.owntv.features.sports

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * Placeholder channels on the league shelves (owner 14 Dec 2026). Channel names below are real provider names
 * (provider catalog captures of 2026-10-01 and 2026-12-13, numbers kept).
 */
class SportsChannelPlaceholderTest {

    private fun ch(id: Long, cat: Long, name: String, epg: String? = null) =
        ChannelEntity(id = id, sourceId = 1, categoryId = cat, name = name, streamUrl = "http://provider.invalid/live/$id.ts", epgChannelId = epg)

    @Test fun explicitPlaceholderNamesAreHidden() {
        for (name in listOf(
            "ESPN+ 400: NO EVENT", "NCAAB 250: NO EVENT", "NFL Game Pass 07: NO EVENT", "NHL 30: NO EVENT",
            "NBA League Pass 30: NO EVENT", "LIVE EVENT 25 - NO EVENT", "PRIME-CA | No Event", "DK | No Event",
            "Disney+ Events 432: NO EVENT", "FR: Luxe TV HD OFFLINE", "MLB 12: NO GAME", "NBA 05 | NO GAMES TODAY",
            "PPV 3: No Live Event",
        )) assertTrue(name, SportsChannelPlaceholder.isPlaceholder(name))
    }

    @Test fun channelsNamingAnEventAreNeverHidden() {
        for (name in listOf(
            "ESPN+ 102: NCAA Women's Soccer Trophy Presentation @ Dec 13 9:00PM ET",
            "NCAAB 30: North Carolina Central vs. Iowa State @ 13 Dec 06:00 PM ET",
            "NFL Multi Screen / HDR 20: RedZone, LAC @ LV, LAR @ SF, NYG @ SEA @ 13 Dec 04:05 PM ET",
            "NFL Game Pass 15: [4K] Buffalo Bills vs Green Bay Packers @ Dec 13 08:20 PM ET",
            // a marker left in the name next to a real upcoming event: the event wins
            "PPV 2: NO EVENT - UFC 332: Silva vs. Wang 10PM ET",
        )) assertFalse(name, SportsChannelPlaceholder.isPlaceholder(name))
    }

    @Test fun unknownOrQuietNamesAreNotGuessedAt() {
        // No explicit marker: never hidden by name ("no current programme" is not a placeholder).
        for (name in listOf("NHL Center Ice 16", "NFL Teams: FOX Vikings (KMSP) Minneapolis-St. Paul", "NFL 01: Bills at Packers",
            "US: Roar (TBD)", "ESPN 2", "NBA TV", "Eventos 03", "Gameday 1")) {
            assertFalse(name, SportsChannelPlaceholder.isPlaceholder(name))
            assertFalse(name, SportsChannelPlaceholder.isPlaceholder(name, guideTitles = emptyList()))
        }
    }

    @Test fun aGuideThatNamesAnEventBringsThePlaceholderBack() {
        val name = "ESPN+ 41: NO EVENT"
        assertTrue(SportsChannelPlaceholder.isPlaceholder(name, listOf("NO EVENT")))
        // upcoming broadcast, not started yet: shown
        assertFalse(SportsChannelPlaceholder.isPlaceholder(name, listOf("NO EVENT", "Duke vs. Kentucky")))
        assertFalse(SportsChannelPlaceholder.isPlaceholder(name, listOf("College Basketball")))
    }

    @Test fun aGuideOfOnlyPlaceholdersHidesAQuietName() {
        assertTrue(SportsChannelPlaceholder.isPlaceholder("ESPN+ 41", listOf("No Event", "NO EVENT")))
        assertFalse(SportsChannelPlaceholder.isPlaceholder("ESPN+ 41", listOf("No Event", "Lakers @ Celtics")))
        assertFalse("a guide without programmes says nothing", SportsChannelPlaceholder.isPlaceholder("ESPN+ 41", listOf("", " ")))
    }

    @Test fun leagueShelvesDropPlaceholdersAndChannelsComeBackWhenTheyNameAnEvent() = runBlocking {
        val categories = listOf(10L to "USA | NCAAB", 20L to "USA | NFL")
        var ncaab = listOf(ch(1, 10, "NCAAB 30: North Carolina Central vs. Iowa State @ 13 Dec 06:00 PM ET"), ch(2, 10, "NCAAB 250: NO EVENT"))
        val nfl = listOf(ch(3, 20, "NFL 01: NO EVENT"), ch(4, 20, "NFL 02: NO EVENT"))
        val build = suspend { SportsChannelPlaceholder.filter(buildSportsSections(categories) { if (it == 10L) ncaab else nfl }) }
        var rows = build().associate { it.section to it.channels.map { c -> c.id } }
        assertEquals(listOf(1L), rows[SportsSection.NCAAB])
        assertFalse("a shelf of placeholders only is dropped", SportsSection.NFL in rows)
        // The provider renames the channel for tonight's game: it is back on the shelf.
        ncaab = listOf(ncaab[0], ch(2, 10, "NCAAB 250: Duke vs. Kentucky @ 14 Dec 07:00 PM ET"))
        rows = build().associate { it.section to it.channels.map { c -> c.id } }
        assertEquals(listOf(1L, 2L), rows[SportsSection.NCAAB])
    }

    @Test fun guideTitlesArePerChannel() = runBlocking {
        val rows = buildSportsSections(listOf(10L to "USA | NCAAB")) {
            listOf(ch(1, 10, "NCAAB 01: NO EVENT", epg = "a"), ch(2, 10, "NCAAB 02: NO EVENT", epg = "b"))
        }
        val guide = mapOf("a" to listOf("Duke vs. Kentucky"), "b" to listOf("NO EVENT"))
        val kept = SportsChannelPlaceholder.filter(rows) { guide[it.epgChannelId].orEmpty() }.single().channels.map { it.id }
        assertEquals(listOf(1L), kept)
    }

    /** Unidentified channels of a mixed category stay off the league shelves (3da842c4), placeholders included. */
    @Test fun unidentifiedChannelsStayOffLeagueShelves() = runBlocking {
        val rows = buildSportsSections(listOf(515L to "NFL & NCAAF Multi Screen")) {
            listOf(ch(1, 515, "NFL Multi Screen / HDR 01"), ch(2, 515, "Multi Screen 99"), ch(3, 515, "NCAAF Multi Screen 02: NO EVENT"))
        }
        val shown = SportsChannelPlaceholder.filter(rows).flatMap { s -> s.channels.map { it.id } }
        assertEquals(listOf(1L), shown)
    }
}
