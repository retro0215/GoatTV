package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AskAiTitlesTest {
    @Test
    fun providerTagsInFrontOfANameAreIgnored() {
        assertEquals("ESPN 2 HD", AskAiTitles.withoutPrefix("ARG: ESPN 2 HD"))
        assertEquals("ESPN 30 For 30", AskAiTitles.withoutPrefix("24/7: ESPN 30 For 30"))
        assertEquals("ESPN", AskAiTitles.withoutPrefix("US | ESPN"))
        assertEquals("Un an plus tard", AskAiTitles.withoutPrefix("FR: Un an plus tard"))
        // Ordinary titles keep their words.
        assertEquals("Mission: Impossible", AskAiTitles.withoutPrefix("Mission: Impossible"))
        assertEquals("The Dark Knight", AskAiTitles.withoutPrefix("The Dark Knight"))
    }

    private data class Copy(val name: String, val sig: String, val year: Int?, val rank: Int)

    private fun preferred(rows: List<Copy>, want4k: Boolean) =
        AskAiTitles.preferredCopies(rows, { it.sig }, { it.year }, { it.rank }, want4k).map { it.name }

    @Test
    fun duplicatesOpenTheStandard1080pCopyUnless4kIsAsked() {
        val rows = listOf(
            Copy("4K: Groundhog Day", "groundhogday", 1993, 4),
            Copy("Groundhog Day (1993)", "groundhogday", 1993, 0),
            Copy("Groundhog Day 1080p", "groundhogday", null, 3),
        )
        assertEquals(listOf("Groundhog Day 1080p"), preferred(rows, want4k = false))
        assertEquals(listOf("4K: Groundhog Day"), preferred(rows, want4k = true))
        // No 1080p copy: the untagged standard one, never the 4K copy.
        assertEquals(listOf("Groundhog Day (1993)"), preferred(rows.take(2), want4k = false))
        // Only a 4K copy: it is still found (nothing is hidden).
        assertEquals(listOf("4K: Groundhog Day"), preferred(rows.take(1), want4k = false))
        // Asked for 4K but there is none: the best other copy.
        assertEquals(listOf("Groundhog Day 1080p"), preferred(rows.drop(1), want4k = true))
    }

    @Test
    fun differentReleasesOfOneTitleStaySeparate() {
        val rows = listOf(
            Copy("Dune (1984)", "dune", 1984, 0),
            Copy("4K: Dune (2021)", "dune", 2021, 4),
            Copy("Dune (2021)", "dune", 2021, 3),
        )
        assertEquals(listOf("Dune (1984)", "Dune (2021)"), preferred(rows, want4k = false))
    }

    private fun card(title: String, year: Int?, type: AskAiMediaType = AskAiMediaType.MOVIE) =
        AskAiCard(key = "$type:$title:$year", type = type, id = 1, title = title, year = year)

    @Test
    fun theNewXListsTheMostRecentReleaseFirst() {
        val found = listOf(
            0 to card("Dune", 1984), 0 to card("Dune", 2021), 1 to card("Dune: Part Two", 2024), 1 to card("Dune World", 2021),
            2 to card("Jodorowsky's Dune", 2025),
        )
        // Exact and starts-with matches newest first (exact first in a tie); weaker matches stay after them.
        assertEquals(
            listOf("Dune: Part Two", "Dune", "Dune World", "Dune", "Jodorowsky's Dune"),
            AskAiTitles.orderSearch(found, AskAiTitlePrefs(newest = true)).map { it.title },
        )
        assertEquals(listOf(2024, 2021, 2021, 1984, 2025), AskAiTitles.orderSearch(found, AskAiTitlePrefs(newest = true)).map { it.year })
        // Without "new" the earlier order is kept (exact first, then the shorter name).
        assertEquals(listOf(1984, 2021, 2021, 2024, 2025), AskAiTitles.orderSearch(found, AskAiTitlePrefs()).map { it.year })
    }

    @Test
    fun questionWordsSet4kAndNewest() {
        assertTrue(AskAiTitlePrefs.from("the new Dune movie").newest)
        assertTrue(AskAiTitlePrefs.from("la nueva película de Dune").newest)
        assertTrue(AskAiTitlePrefs.from("le dernier film Dune").newest)
        assertTrue(AskAiTitlePrefs.from("latest Batman").newest)
        assertFalse(AskAiTitlePrefs.from("Dune").newest)
        assertFalse(AskAiTitlePrefs.from("Renewal").newest)
        assertTrue(AskAiTitlePrefs.from("Dune in 4K").want4k)
        assertTrue(AskAiTitlePrefs.from("avatar uhd").want4k)
        assertTrue(AskAiTitlePrefs.from("Dune 2160p").want4k)
        assertFalse(AskAiTitlePrefs.from("Dune").want4k)
        assertFalse(AskAiTitlePrefs.from("Channel 4KIDS").want4k)
    }

    @Test
    fun describedTitlesLoseTheirDescriptiveWordsAndYear() {
        assertEquals("DeLorean", AskAiTitles.bareTitle("DeLorean 1981 documentary"))
        assertEquals("the John DeLorean", AskAiTitles.bareTitle("the 1981 John DeLorean documentary"))
        assertEquals("Dune", AskAiTitles.bareTitle("Dune movie in 4K"))
        assertEquals("Breaking Bad", AskAiTitles.bareTitle("Breaking Bad series"))
        assertEquals("nothing taken out", null, AskAiTitles.bareTitle("Dune"))
        assertEquals("nothing left", null, AskAiTitles.bareTitle("2049 movie"))
    }

    @Test
    fun aGivenYearPutsThatYearsTitleFirstAmongEqualMatches() {
        val found = listOf(0 to card("DeLorean", 2019), 0 to card("DeLorean", 1981), 2 to card("DeLorean: Back from the Brink", 1981))
        assertEquals(listOf(1981, 2019, 1981), AskAiTitles.orderSearch(found, AskAiTitlePrefs(year = 1981)).map { it.year })
        assertEquals(1981, AskAiTitlePrefs.from("DeLorean 1981 documentary").year)
        assertEquals("two years: none", null, AskAiTitlePrefs.from("movies from 1980 or 1990").year)
    }
}
