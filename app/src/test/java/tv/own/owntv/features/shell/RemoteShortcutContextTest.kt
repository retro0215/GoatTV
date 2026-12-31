package tv.own.owntv.features.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.remote.RemoteShortcutAction
import tv.own.owntv.core.remote.RemoteShortcutScope
import tv.own.owntv.features.settings.offeredShortcutActions

/** P2-D: where in the app shortcuts may act, and what each action opens. */
class RemoteShortcutContextTest {

    @Test fun `browse screens allow shortcuts, Multiscreen and Ask AI never do`() {
        for (s in MainSection.entries) {
            val expected = if (s == MainSection.MULTISCREEN || s == MainSection.ASK_AI) RemoteShortcutScope.NONE else RemoteShortcutScope.BROWSE
            assertEquals(s.name, expected, shortcutBrowseScope(s, askAiOpen = false))
            assertEquals("Ask AI over ${s.name}", RemoteShortcutScope.NONE, shortcutBrowseScope(s, askAiOpen = true))
        }
        // Sports and the TV Guide keep their own D-pad and OK handling; a shortcut there only uses its own buttons.
        assertEquals(RemoteShortcutScope.BROWSE, shortcutBrowseScope(MainSection.SPORTS, askAiOpen = false))
        assertEquals(RemoteShortcutScope.BROWSE, shortcutBrowseScope(MainSection.EPG, askAiOpen = false))
    }

    @Test fun `in the player - live and films differ, and a panel over the video stops shortcuts`() {
        assertEquals(RemoteShortcutScope.PLAYER_LIVE, shortcutPlayerScope(panelOpen = false, tunedLive = true))
        assertEquals(RemoteShortcutScope.PLAYER_VOD, shortcutPlayerScope(panelOpen = false, tunedLive = false))
        assertEquals(RemoteShortcutScope.NONE, shortcutPlayerScope(panelOpen = true, tunedLive = true))
        assertEquals(RemoteShortcutScope.NONE, shortcutPlayerScope(panelOpen = true, tunedLive = false))
    }

    @Test fun `every open action opens a screen, the player actions open none`() {
        for (a in RemoteShortcutAction.entries) {
            val section = shortcutSection(a)
            if (a.name.startsWith("OPEN_")) {
                assertTrue(a.name, section != null)
                assertTrue("${a.name} acts while browsing", RemoteShortcutScope.BROWSE in a.scopes)
            } else {
                assertNull(a.name, section)
                assertTrue("${a.name} acts only in the player", RemoteShortcutScope.BROWSE !in a.scopes)
            }
        }
        assertEquals(MainSection.EPG, shortcutSection(RemoteShortcutAction.OPEN_GUIDE))
        assertEquals(MainSection.SPORTS, shortcutSection(RemoteShortcutAction.OPEN_SPORTS))
    }

    @Test fun `the editor offers only screens the app has`() {
        val all = offeredShortcutActions(MainSection.allBrowse)
        assertTrue(RemoteShortcutAction.CHANNEL_LIST in all)
        assertTrue("Settings, Search and Multiscreen are not rail sections but always exist", RemoteShortcutAction.OPEN_SETTINGS in all)
        val withFavorites = offeredShortcutActions(MainSection.allBrowse + MainSection.FAVORITES)
        val noFavorites = offeredShortcutActions(MainSection.allBrowse - MainSection.FAVORITES)
        assertTrue(RemoteShortcutAction.OPEN_FAVORITES in withFavorites)
        assertTrue("a brand without Favorites is not offered it", RemoteShortcutAction.OPEN_FAVORITES !in noFavorites)
        assertEquals(withFavorites.size - 1, noFavorites.size)
    }
}
