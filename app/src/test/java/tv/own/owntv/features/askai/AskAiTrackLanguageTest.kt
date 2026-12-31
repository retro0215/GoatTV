package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.player.TrackOption

class AskAiTrackLanguageTest {
    private fun t(label: String, id: Int, lang: String? = null, selected: Boolean = false) = TrackOption(label, id, selected, lang = lang)

    @Test
    fun bothIsoSpellingsMatch() {
        // MKV files often say "fre"/"ger" (ISO 639-2/B); others "fra"/"deu" or "fr"/"de".
        assertEquals(2, AskAiTrackLanguage.find(listOf(t("A", 1, "eng"), t("B", 2, "fre")), "fr")?.mpvId)
        assertEquals(2, AskAiTrackLanguage.find(listOf(t("A", 1, "eng"), t("B", 2, "ger")), "de")?.mpvId)
        assertEquals(2, AskAiTrackLanguage.find(listOf(t("A", 1, "en"), t("B", 2, "es-419")), "es")?.mpvId)
    }

    @Test
    fun aLanguageInTheLabelMatchesWhenTheFieldIsEmpty() {
        // Seen on the onn: audio "AC3-GER" / "AC3-ENG" with no usable language field.
        val tracks = listOf(t("AC3-GER", 1, selected = true), t("AC3-ENG", 2))
        assertEquals(2, AskAiTrackLanguage.find(tracks, "en")?.mpvId)
        assertEquals(1, AskAiTrackLanguage.find(tracks, "de")?.mpvId)
        assertEquals(3, AskAiTrackLanguage.find(listOf(t("English", 1, "und"), t("Latino", 3)), "es")?.mpvId)
        assertEquals(4, AskAiTrackLanguage.find(listOf(t("Français (VFF)", 4)), "fr")?.mpvId)
    }

    @Test
    fun aTrackThatSaysNothingIsNeverGuessed_theCustomerPicks() {
        // Seen on the onn: subtitles "FORCED" and "Subtitle 2", no language anywhere.
        val subs = listOf(t("FORCED", 1), t("Subtitle 2", 2))
        assertNull(AskAiTrackLanguage.find(subs, "en"))
        assertEquals(subs, AskAiTrackLanguage.toPick(subs, "en"))
    }

    @Test
    fun noPickerWhenEveryTrackNamesItsLanguage_orTheLanguageIsThere() {
        val named = listOf(t("AC3-GER", 1), t("AC3-ENG", 2))
        assertTrue("Spanish really is missing: say so", AskAiTrackLanguage.toPick(named, "es").isEmpty())
        assertTrue(AskAiTrackLanguage.toPick(listOf(t("English", 1, "eng"), t("Track 2", 2)), "en").isEmpty())
        assertTrue("one track: nothing to choose", AskAiTrackLanguage.toPick(listOf(t("Track 1", 1)), "en").isEmpty())
    }

    @Test
    fun wordsInsideOtherWordsDoNotCount() {
        // "Descriptive" contains "es", "Commentary" nothing: neither is Spanish.
        assertNull(AskAiTrackLanguage.find(listOf(t("Descriptive audio", 1), t("Commentary", 2)), "es"))
    }
}
