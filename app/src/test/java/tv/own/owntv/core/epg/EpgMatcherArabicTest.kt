package tv.own.owntv.core.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A7-ARABIC (22 Dec 2026, Android 7 check): the playlist's "قناة الجزيرة" ("Al Jazeera channel") was neither
 * auto-matched nor suggested for the guide's "الجزيرة". Arabic names are now normalised like Latin ones.
 */
class EpgMatcherArabicTest {

    private fun n(s: String) = EpgMatcher.normalizeForEpg(s)

    @Test fun `the leading word for channel is dropped, in both spellings`() {
        assertEquals(n("الجزيرة"), n("قناة الجزيرة"))
        assertEquals(n("الجزيرة"), n("قناه الجزيرة"))
        assertEquals(n("الجزيرة"), n("الجزيرة قناة"))
    }

    @Test fun `the channel word stays when nothing wordy would remain`() {
        assertEquals("قناه 2", n("قناة ٢"))
        assertEquals("قناه", n("قناة"))
    }

    @Test fun `vowel marks and the tatweel no longer split a word`() {
        assertEquals(n("الجزيرة"), n("الجَزِيرَة"))
        assertEquals(n("الجزيرة"), n("الجـــزيرة"))
        assertEquals(1, n("الجَزِيرَة").split(' ').size)
    }

    @Test fun `alef, ya and ta marbuta variants fold to one spelling`() {
        assertEquals(n("العربية"), n("العربيه"))
        assertEquals(n("الأولى"), n("الاولي"))
        assertEquals(n("إم بي سي"), n("ام بي سي"))
    }

    @Test fun `digits of every script are compared as numbers`() {
        assertEquals("mbc 2", n("MBC ٢"))
        assertEquals("mbc 3", n("MBC ۳")) // Persian digit
        assertNotEquals(n("قناة ٢"), n("قناة ٣"))
        assertTrue(EpgMatcher.scoreNormalized(n("MBC ٢"), n("MBC 3")) < EpgMatcher.REVIEW_THRESHOLD)
    }

    @Test fun `the Android 7 test channel now auto-matches its guide entry`() {
        val candidates = listOf(
            EpgMatcher.Candidate("aljazeera.qa", "الجزيرة"),
            EpgMatcher.Candidate("alarabiya.ae", "العربية"),
            EpgMatcher.Candidate("perviy.ru", "Первый канал"),
        )
        val result = EpgMatcher.bestEpgMatch("قناة الجزيرة", candidates)
        assertEquals("aljazeera.qa", result?.epgChannelId)
        assertTrue((result?.score ?: 0.0) >= EpgMatcher.AUTO_THRESHOLD)
    }

    @Test fun `different Arabic channels never auto-match`() {
        // Both start with the article "ال" and end in "ية", so Jaro-Winkler can still rate them worth a review
        // (as it did before this change); they must never be applied automatically.
        assertTrue(EpgMatcher.scoreNormalized(n("قناة الجزيرة"), n("العربية")) < EpgMatcher.AUTO_THRESHOLD)
        assertTrue(EpgMatcher.scoreNormalized(n("الجزيرة"), n("الجزيرة الوثائقية")) < EpgMatcher.AUTO_THRESHOLD)
    }

    @Test fun `Latin names are unchanged`() {
        assertEquals("fuss tv 3", n("DE| FUSS-TV 3 [HD]"))
        assertEquals("discovery channel", n("Discovery Channel"))
    }
}
