package tv.own.owntv.features.sports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Test

class SportsViewModelTest {

    @Test
    fun testMatchSportsSection_Ncaaf() {
        val section = matchSportsSection("USA | NCAAF")
        assertNotNull(section)
        assertEquals(SportsSection.NCAAF, section)
    }

    @Test
    fun testMatchSportsSection_Nfl() {
        val section = matchSportsSection("USA | NFL")
        assertNotNull(section)
        assertEquals(SportsSection.NFL, section)
    }

    @Test
    fun testMatchSportsSection_Nba() {
        val section = matchSportsSection("USA | NBA")
        assertNotNull(section)
        assertEquals(SportsSection.NBA, section)
    }

    @Test
    fun testMatchSportsSection_Mlb() {
        val section = matchSportsSection("USA | MLB")
        assertNotNull(section)
        assertEquals(SportsSection.MLB, section)
    }

    @Test
    fun testMatchSportsSection_Wnba() {
        val section = matchSportsSection("USA | WNBA")
        assertNotNull(section)
        assertEquals(SportsSection.WNBA, section)
    }

    // ---- mixed provider categories (onn, 13 Dec 2026: "NFL Multi Screen / HDR" channels on the NCAAF shelf) ----------

    private fun ch(id: Long, cat: Long, name: String) =
        tv.own.owntv.core.database.entity.ChannelEntity(id = id, sourceId = 1, categoryId = cat, name = name, streamUrl = "http://provider.invalid/live/$id.ts")

    /** The captured category name (provider-catalog-20261213T2213Z, category 515) names both leagues. */
    @Test
    fun mixedCategoryNamesBothLeagues() {
        assertEquals(listOf(SportsSection.NFL, SportsSection.NCAAF), matchSportsSections("NFL & NCAAF Multi Screen \uD83C\uDFC8"))
        assertEquals(listOf(SportsSection.NCAAF), matchSportsSections("USA | NCAAF \uD83C\uDFC8"))
        assertEquals(listOf(SportsSection.WNBA), matchSportsSections("USA | WNBA \uD83C\uDFC0"))
        assertEquals(listOf(SportsSection.BOXING_MMA), matchSportsSections("Boxing / MMA"))
        assertEquals(emptyList<SportsSection>(), matchSportsSections("News & Weather"))
    }

    /**
     * The shelf defect: the mixed category's 20 "NFL Multi Screen / HDR nn" channels used to land on the NCAAF shelf
     * (NCAAF rule first, whole category to one section). Now each channel goes to the league its own name names; the
     * real college channels of "USA | NCAAF" stay on NCAAF; a channel naming neither league is left off both shelves.
     */
    @Test
    fun mixedCategory_channelsGoToTheirOwnLeagueShelf() = kotlinx.coroutines.runBlocking {
        val categories = listOf(515L to "NFL & NCAAF Multi Screen \uD83C\uDFC8", 149L to "USA | NCAAF \uD83C\uDFC8", 217L to "USA | NFL \uD83C\uDFC8")
        val byCat = mapOf(
            515L to (1L..5L).map { ch(it, 515, "NFL Multi Screen / HDR 0$it") } + ch(6, 515, "NCAAF Multi Screen 01") + ch(7, 515, "Multi Screen 99"),
            149L to listOf(ch(100, 149, "NCAAF 01: Prairie View A&M vs. Grambling")),
            217L to listOf(ch(200, 217, "NFL 01: Bills at Packers")),
        )
        val rows = buildSportsSections(categories) { byCat.getValue(it) }.associate { it.section to it.channels.map { c -> c.id } }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 200L), rows[SportsSection.NFL])
        assertEquals(listOf(6L, 100L), rows[SportsSection.NCAAF])
        assertTrue(rows.values.none { 7L in it })
    }

    @Test
    fun cfbAndCbbMatchOnlyAsWholeWords() {
        assertEquals(SportsSection.NCAAF, matchSportsSection("USA | CFB"))
        assertEquals(SportsSection.NCAAB, matchSportsSection("CBB Extra"))
        assertEquals(null, matchSportsSection("ABCFBX Movies"))
    }
}
