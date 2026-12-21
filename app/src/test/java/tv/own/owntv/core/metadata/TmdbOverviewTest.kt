package tv.own.owntv.core.metadata

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** WP-D (from OwnTV Core 2fb81d12): a title with no plot in the app language falls back to TMDB's English one. */
class TmdbOverviewTest {
    private fun details(overview: String?, vararg tr: Triple<String, String, String?>) = JSONObject().apply {
        if (overview == null) put("overview", JSONObject.NULL) else put("overview", overview)
        put("translations", JSONObject().put("translations", org.json.JSONArray().apply {
            tr.forEach { (lang, country, text) ->
                put(JSONObject().put("iso_639_1", lang).put("iso_3166_1", country)
                    .put("data", JSONObject().apply { if (text == null) put("overview", JSONObject.NULL) else put("overview", text) }))
            }
        }))
    }

    @Test fun `the localized overview wins`() =
        assertEquals("Hola", TmdbOverview.of(details("Hola", Triple("en", "US", "Hello"))))

    @Test fun `a blank localized overview falls back to en-US`() =
        assertEquals("Hello US", TmdbOverview.of(details("", Triple("en", "GB", "Hello GB"), Triple("en", "US", "Hello US"))))

    @Test fun `without en-US the first English one is used`() =
        assertEquals("Hello GB", TmdbOverview.of(details(null, Triple("fr", "FR", "Bonjour"), Triple("en", "GB", "Hello GB"))))

    @Test fun `blank or null English entries are skipped, nothing found is null`() {
        assertNull(TmdbOverview.of(details("", Triple("en", "US", ""), Triple("en", "GB", null), Triple("de", "DE", "Hallo"))))
        assertNull(TmdbOverview.of(JSONObject().put("overview", "")))
    }
}
