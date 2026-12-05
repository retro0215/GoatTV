package tv.own.owntv.features.settings.data

import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Phase 10O Stage 6A (PROFILE-BROWSE-ISOLATION-001, SEARCH-RECENT-SHARED-001): the customer's existing device-wide
 * browsing values (last categories, last channel, recent searches) become ONE non-Kids profile's, are never copied
 * into several profiles and never into a Kids profile, and a profile's own value always wins.
 */
class BrowseStateMigrationTest {
    private val legacyCat = stringPreferencesKey("last_movies_category")
    private val parentCat = stringPreferencesKey("last_movies_category_1")
    private val otherCat = stringPreferencesKey("last_movies_category_4")
    private val kidsCat = stringPreferencesKey("last_movies_category_2")
    private val legacyCh = longPreferencesKey("last_live_channel")
    private val parentCh = longPreferencesKey("last_live_channel_1")
    private val kidsCh = longPreferencesKey("last_live_channel_2")
    private val legacyRecents = stringPreferencesKey("recent_searches")
    private val parentRecents = stringPreferencesKey("recent_searches_1")
    private val otherRecents = stringPreferencesKey("recent_searches_4")

    @Test fun `the first non-Kids profile adopts the device-wide category and no one else gets it`() {
        val prefs = mutablePreferencesOf(legacyCat to "HIST")
        assertEquals("HIST", BrowseStateMigration.category(prefs, parentCat, legacyCat, adopt = true))
        assertNull("removed once adopted", prefs[legacyCat])
        assertEquals("a second adult profile starts on its own (All)", "", BrowseStateMigration.category(prefs, otherCat, legacyCat, adopt = true))
        assertEquals("HIST", prefs[parentCat])
    }

    @Test fun `a Kids profile neither reads nor removes the device-wide value`() {
        val prefs = mutablePreferencesOf(legacyCat to "FOLDER:11", legacyCh to 8861L)
        assertEquals("", BrowseStateMigration.category(prefs, kidsCat, legacyCat, adopt = false))
        assertEquals(-1L, BrowseStateMigration.channel(prefs, kidsCh, legacyCh, adopt = false))
        assertEquals("kept for the adult who opens the app next", "FOLDER:11", prefs[legacyCat])
        assertEquals(8861L, prefs[legacyCh])
        assertEquals("FOLDER:11", BrowseStateMigration.category(prefs, parentCat, legacyCat, adopt = true))
        assertEquals(8861L, BrowseStateMigration.channel(prefs, parentCh, legacyCh, adopt = true))
    }

    @Test fun `a profile's own value always wins and the old one is still retired`() {
        val prefs = mutablePreferencesOf(legacyCat to "HIST", parentCat to "FAV", legacyCh to 5L, parentCh to 9L)
        assertEquals("FAV", BrowseStateMigration.category(prefs, parentCat, legacyCat, adopt = true))
        assertEquals(9L, BrowseStateMigration.channel(prefs, parentCh, legacyCh, adopt = true))
        assertNull(prefs[legacyCat]); assertNull(prefs[legacyCh])
    }

    @Test fun `adoption is idempotent and an empty store stays empty`() {
        val prefs = mutablePreferencesOf()
        assertEquals("", BrowseStateMigration.category(prefs, parentCat, legacyCat, adopt = true))
        assertEquals(-1L, BrowseStateMigration.channel(prefs, parentCh, legacyCh, adopt = true))
        assertEquals("", BrowseStateMigration.category(prefs, parentCat, legacyCat, adopt = true))
        assertEquals(0, prefs.asMap().size)
    }

    @Test fun `a blank device-wide category is not adopted`() {
        val prefs = mutablePreferencesOf(legacyCat to "  ")
        assertEquals("", BrowseStateMigration.category(prefs, parentCat, legacyCat, adopt = true))
        assertNull(prefs[parentCat])
    }

    @Test fun `device-wide recents go to one profile, after its own terms, without duplicates, capped`() {
        val prefs = mutablePreferencesOf(legacyRecents to "home alone\nSeverance\nDune Part Two\nmobla", parentRecents to "severance\nCNN")
        BrowseStateMigration.recents(prefs, parentRecents, legacyRecents, max = 4)
        assertEquals(listOf("severance", "CNN", "home alone", "Dune Part Two"), BrowseStateMigration.split(prefs[parentRecents]))
        assertNull(prefs[legacyRecents])
        BrowseStateMigration.recents(prefs, otherRecents, legacyRecents, max = 12)
        assertNull("nothing left to copy into a second profile", prefs[otherRecents])
    }

    @Test fun `a search is filed under its own profile only`() {
        val prefs = mutablePreferencesOf(otherRecents to "news")
        BrowseStateMigration.pushRecent(prefs, parentRecents, "  Dune  ", max = 12)
        BrowseStateMigration.pushRecent(prefs, parentRecents, "dune", max = 12)
        BrowseStateMigration.pushRecent(prefs, parentRecents, "x", max = 12)
        assertEquals(listOf("dune"), BrowseStateMigration.split(prefs[parentRecents]))
        assertEquals(listOf("news"), BrowseStateMigration.split(prefs[otherRecents]))
    }
}
