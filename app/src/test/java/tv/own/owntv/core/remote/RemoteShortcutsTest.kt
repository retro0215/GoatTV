package tv.own.owntv.core.remote

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.remote.RemoteShortcutAction.CHANNEL_LIST
import tv.own.owntv.core.remote.RemoteShortcutAction.OPEN_GUIDE
import tv.own.owntv.core.remote.RemoteShortcutAction.OPEN_HOME
import tv.own.owntv.core.remote.RemoteShortcutAction.OPEN_SPORTS
import tv.own.owntv.core.remote.RemoteShortcutAction.RECENT_CHANNELS
import tv.own.owntv.core.remote.RemoteShortcutAction.TOGGLE_FAVORITE
import tv.own.owntv.core.remote.RemoteShortcutPress.LONG
import tv.own.owntv.core.remote.RemoteShortcutPress.SHORT
import tv.own.owntv.core.remote.RemoteShortcutScope.BROWSE
import tv.own.owntv.core.remote.RemoteShortcutScope.NONE
import tv.own.owntv.core.remote.RemoteShortcutScope.PLAYER_LIVE
import tv.own.owntv.core.remote.RemoteShortcutScope.PLAYER_VOD

/** P2-D: shortcut assignments, conflicts, reserved buttons and stored/backed-up values. */
class RemoteShortcutsTest {
    private val red = KeyEvent.KEYCODE_PROG_RED
    private val blue = KeyEvent.KEYCODE_PROG_BLUE

    @Test fun `nothing is assigned by default, so the remote works as before`() {
        assertEquals(emptyList<RemoteShortcutBinding>(), RemoteShortcuts.defaults)
        assertEquals(RemoteShortcuts.defaults, RemoteShortcuts.decode(null))
        assertEquals(RemoteShortcuts.defaults, RemoteShortcuts.decode(emptySet()))
        for (scope in RemoteShortcutScope.entries) for (key in RemoteShortcuts.assignableKeys) {
            assertFalse(RemoteShortcuts.handles(RemoteShortcuts.defaults, key, scope))
        }
    }

    @Test fun `GoatTV's own buttons can never be assigned`() {
        val reserved = listOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, // OK and hold-OK (Ask AI)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_ASSIST,
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_3,
        )
        for (key in reserved) {
            assertFalse("key $key", RemoteShortcuts.isAssignable(key))
            assertSame(RemoteShortcuts.Assignment.ReservedKey, RemoteShortcuts.assign(emptyList(), RemoteShortcutBinding(key, SHORT, OPEN_HOME)))
        }
    }

    @Test fun `a second action for the same button and press replaces the first and says what it replaced`() {
        val first = (RemoteShortcuts.assign(emptyList(), RemoteShortcutBinding(red, SHORT, OPEN_HOME)) as RemoteShortcuts.Assignment.Ok)
        assertNull(first.replaced)
        val second = RemoteShortcuts.assign(first.bindings, RemoteShortcutBinding(red, SHORT, OPEN_SPORTS)) as RemoteShortcuts.Assignment.Ok
        assertEquals(RemoteShortcutBinding(red, SHORT, OPEN_HOME), second.replaced)
        assertEquals(listOf(RemoteShortcutBinding(red, SHORT, OPEN_SPORTS)), second.bindings)
    }

    @Test fun `press and hold of one button are separate, and the same action twice is no conflict`() {
        var b = (RemoteShortcuts.assign(emptyList(), RemoteShortcutBinding(red, SHORT, OPEN_HOME)) as RemoteShortcuts.Assignment.Ok).bindings
        val hold = RemoteShortcuts.assign(b, RemoteShortcutBinding(red, LONG, OPEN_GUIDE)) as RemoteShortcuts.Assignment.Ok
        assertNull(hold.replaced)
        b = hold.bindings
        assertEquals(2, b.size)
        val again = RemoteShortcuts.assign(b, RemoteShortcutBinding(red, LONG, OPEN_GUIDE)) as RemoteShortcuts.Assignment.Ok
        assertNull("the same assignment again replaces nothing", again.replaced)
        assertEquals(2, again.bindings.size)
        val other = RemoteShortcuts.assign(b, RemoteShortcutBinding(blue, SHORT, OPEN_HOME)) as RemoteShortcuts.Assignment.Ok
        assertNull("one action on two buttons is allowed", other.replaced)
        assertEquals(3, other.bindings.size)
    }

    @Test fun `removing a shortcut leaves the other press of the button`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME), RemoteShortcutBinding(red, LONG, OPEN_GUIDE))
        assertEquals(listOf(RemoteShortcutBinding(red, LONG, OPEN_GUIDE)), RemoteShortcuts.remove(b, b[0]))
    }

    @Test fun `stored values round-trip`() {
        val b = listOf(
            RemoteShortcutBinding(red, SHORT, OPEN_HOME),
            RemoteShortcutBinding(red, LONG, OPEN_GUIDE),
            RemoteShortcutBinding(KeyEvent.KEYCODE_INFO, SHORT, CHANNEL_LIST),
            RemoteShortcutBinding(KeyEvent.KEYCODE_F1, LONG, TOGGLE_FAVORITE),
        )
        assertEquals(b.toSet(), RemoteShortcuts.decode(RemoteShortcuts.encode(b)).toSet())
    }

    @Test fun `a restored backup can never bring in a conflict, a reserved button or an unknown action`() {
        val restored = setOf(
            "$red|SHORT|OPEN_HOME",
            "$red|SHORT|OPEN_SPORTS", // a second action for the same button and press
            "${KeyEvent.KEYCODE_DPAD_CENTER}|LONG|OPEN_HOME", // hold-OK belongs to Ask AI
            "${KeyEvent.KEYCODE_CHANNEL_UP}|SHORT|OPEN_GUIDE", // channel switching
            "${KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE}|SHORT|OPEN_HOME", // playback
            "$blue|SHORT|SOMETHING_NEWER", // a newer version's action
            "$blue|TRIPLE|OPEN_HOME",
            "not a number|SHORT|OPEN_HOME",
            "$blue|SHORT",
            "",
            "$blue|LONG|RECENT_CHANNELS",
        )
        val b = RemoteShortcuts.decode(restored)
        assertEquals(2, b.size)
        assertEquals(1, b.count { it.keyCode == red && it.press == SHORT })
        assertTrue(RemoteShortcutBinding(blue, LONG, RECENT_CHANNELS) in b)
        assertEquals("one result whatever order the set comes in", b, RemoteShortcuts.decode(restored.reversed().toSet()))
    }

    @Test fun `each action only acts where it makes sense`() {
        val b = listOf(
            RemoteShortcutBinding(red, SHORT, OPEN_HOME),
            RemoteShortcutBinding(red, LONG, OPEN_GUIDE),
            RemoteShortcutBinding(blue, SHORT, CHANNEL_LIST),
            RemoteShortcutBinding(blue, LONG, TOGGLE_FAVORITE),
        )
        // Browsing: the screens, but no player actions.
        assertEquals(OPEN_HOME, RemoteShortcuts.find(b, red, SHORT, BROWSE)?.action)
        assertEquals(OPEN_GUIDE, RemoteShortcuts.find(b, red, LONG, BROWSE)?.action)
        assertNull(RemoteShortcuts.find(b, blue, SHORT, BROWSE))
        assertNull(RemoteShortcuts.find(b, blue, LONG, BROWSE))
        assertFalse(RemoteShortcuts.handles(b, blue, BROWSE))
        // Live TV in the player: the guide, the channel list and Favorites; leaving for a screen is not a shortcut.
        assertNull(RemoteShortcuts.find(b, red, SHORT, PLAYER_LIVE))
        assertEquals(OPEN_GUIDE, RemoteShortcuts.find(b, red, LONG, PLAYER_LIVE)?.action)
        assertEquals(CHANNEL_LIST, RemoteShortcuts.find(b, blue, SHORT, PLAYER_LIVE)?.action)
        assertEquals(TOGGLE_FAVORITE, RemoteShortcuts.find(b, blue, LONG, PLAYER_LIVE)?.action)
        // A film or episode: only Favorites; no guide, no channel list.
        assertFalse(RemoteShortcuts.handles(b, red, PLAYER_VOD))
        assertNull(RemoteShortcuts.find(b, blue, SHORT, PLAYER_VOD))
        assertEquals(TOGGLE_FAVORITE, RemoteShortcuts.find(b, blue, LONG, PLAYER_VOD)?.action)
        // Multiscreen, Ask AI, a panel over the video: nothing.
        for (key in listOf(red, blue)) {
            assertFalse(RemoteShortcuts.handles(b, key, NONE))
            for (p in RemoteShortcutPress.entries) assertNull(RemoteShortcuts.find(b, key, p, NONE))
        }
    }

    @Test fun `no action is allowed everywhere, and none acts in NONE`() {
        for (a in RemoteShortcutAction.entries) {
            assertTrue(a.name, a.scopes.isNotEmpty())
            assertFalse(a.name, NONE in a.scopes)
        }
        assertEquals(setOf(BROWSE, PLAYER_LIVE), OPEN_GUIDE.scopes)
        assertEquals(setOf(PLAYER_LIVE), RECENT_CHANNELS.scopes)
    }
}
