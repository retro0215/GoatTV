package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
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
}
