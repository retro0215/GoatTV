package tv.own.owntv.core.remote

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.remote.RemoteShortcutAction.CHANNEL_LIST
import tv.own.owntv.core.remote.RemoteShortcutAction.OPEN_GUIDE
import tv.own.owntv.core.remote.RemoteShortcutAction.OPEN_HOME
import tv.own.owntv.core.remote.RemoteShortcutAction.TOGGLE_FAVORITE
import tv.own.owntv.core.remote.RemoteShortcutPress.LONG
import tv.own.owntv.core.remote.RemoteShortcutPress.SHORT
import tv.own.owntv.core.remote.RemoteShortcutPresses.Outcome
import tv.own.owntv.core.remote.RemoteShortcutScope.BROWSE
import tv.own.owntv.core.remote.RemoteShortcutScope.NONE
import tv.own.owntv.core.remote.RemoteShortcutScope.PLAYER_LIVE
import tv.own.owntv.core.remote.RemoteShortcutScope.PLAYER_VOD

/** P2-D: press, hold, held and repeated buttons; one action per press, never two. */
class RemoteShortcutPressesTest {
    private val red = KeyEvent.KEYCODE_PROG_RED
    private val blue = KeyEvent.KEYCODE_PROG_BLUE
    private val ok = KeyEvent.KEYCODE_DPAD_CENTER
    private val presses = RemoteShortcutPresses()

    private fun down(b: List<RemoteShortcutBinding>, key: Int, at: Long, repeat: Int = 0, since: Long = at, scope: RemoteShortcutScope = BROWSE) =
        presses.onKeyDown(b, scope, key, repeat, since, at)
    private fun up(b: List<RemoteShortcutBinding>, key: Int, since: Long, at: Long, canceled: Boolean = false, scope: RemoteShortcutScope = BROWSE) =
        presses.onKeyUp(b, scope, key, canceled, since, at)

    /** Holds [key] from [from] for [ms], with the system's repeats every 50 ms; every outcome in order. */
    private fun hold(b: List<RemoteShortcutBinding>, key: Int, from: Long, ms: Long, scope: RemoteShortcutScope = BROWSE): List<Outcome> {
        val out = mutableListOf(down(b, key, from, scope = scope))
        var t = from + 400; var n = 1
        while (t < from + ms) { out += down(b, key, t, repeat = n++, since = from, scope = scope); t += 50 }
        out += up(b, key, from, from + ms, scope = scope)
        return out
    }
    private fun fired(o: List<Outcome>) = o.filterIsInstance<Outcome.Fire>().map { it.action }

    @Test fun `a press-only shortcut acts at once on the press, and its release does nothing more`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME))
        assertEquals(Outcome.Fire(OPEN_HOME), down(b, red, 1_000))
        assertEquals(Outcome.Consume, up(b, red, 1_000, 1_080))
    }

    @Test fun `holding a press-only button acts once, whatever the repeats`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME))
        val o = hold(b, red, 1_000, 3_000)
        assertEquals(listOf(OPEN_HOME), fired(o))
        assertEquals("every repeat and the release are swallowed", o.size - 1, o.count { it == Outcome.Consume })
    }

    @Test fun `press and hold on one button - a quick press does the first, a hold the second, never both`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME), RemoteShortcutBinding(red, LONG, OPEN_GUIDE))
        assertEquals(Outcome.Consume, down(b, red, 1_000))
        assertEquals(Outcome.Fire(OPEN_HOME), up(b, red, 1_000, 1_150))
        assertEquals(listOf(OPEN_GUIDE), fired(hold(b, red, 5_000, 2_000)))
    }

    @Test fun `a hold acts once while still held, as soon as it is long enough`() {
        val b = listOf(RemoteShortcutBinding(red, LONG, OPEN_GUIDE))
        assertEquals(Outcome.Consume, down(b, red, 1_000))
        assertEquals(Outcome.Consume, down(b, red, 1_400, repeat = 1, since = 1_000))
        assertEquals(Outcome.Fire(OPEN_GUIDE), down(b, red, 1_600, repeat = 2, since = 1_000))
        assertEquals(Outcome.Consume, down(b, red, 1_650, repeat = 3, since = 1_000))
        assertEquals(Outcome.Consume, up(b, red, 1_000, 2_500))
    }

    @Test fun `a quick press of a hold-only button does nothing`() {
        val b = listOf(RemoteShortcutBinding(red, LONG, OPEN_GUIDE))
        assertEquals(Outcome.Consume, down(b, red, 1_000))
        assertEquals(Outcome.Consume, up(b, red, 1_000, 1_200))
    }

    @Test fun `a hold that ends without repeats still counts as a hold on release`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME), RemoteShortcutBinding(red, LONG, OPEN_GUIDE))
        assertEquals(Outcome.Consume, down(b, red, 1_000))
        assertEquals(Outcome.Fire(OPEN_GUIDE), up(b, red, 1_000, 1_700))
    }

    @Test fun `the same press delivered twice acts once`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME))
        assertEquals(Outcome.Fire(OPEN_HOME), down(b, red, 1_000))
        assertEquals("the same DOWN again (same press time)", Outcome.Consume, down(b, red, 1_000, since = 1_000))
        assertEquals(Outcome.Consume, up(b, red, 1_000, 1_090))
        assertEquals(Outcome.Consume, up(b, red, 1_000, 1_090))
    }

    @Test fun `a bouncing button acts once, but a real second press acts again`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME))
        assertEquals(Outcome.Fire(OPEN_HOME), down(b, red, 1_000))
        assertEquals(Outcome.Consume, up(b, red, 1_000, 1_040))
        assertEquals("a second press 100 ms later is a bounce", Outcome.Consume, down(b, red, 1_100))
        assertEquals(Outcome.Consume, up(b, red, 1_100, 1_140))
        assertEquals(Outcome.Fire(OPEN_HOME), down(b, red, 1_600))
    }

    @Test fun `a canceled press does nothing`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME), RemoteShortcutBinding(red, LONG, OPEN_GUIDE))
        assertEquals(Outcome.Consume, down(b, red, 1_000))
        assertEquals(Outcome.Consume, up(b, red, 1_000, 1_100, canceled = true))
    }

    @Test fun `a release whose press was never seen never acts`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME))
        assertEquals(Outcome.Consume, up(b, red, 900, 1_000))
        assertEquals(Outcome.Pass, up(b, blue, 900, 1_000))
        assertEquals("repeats of a press that started elsewhere", Outcome.Consume, down(b, red, 1_000, repeat = 4, since = 500))
    }

    @Test fun `buttons with no shortcut pass through untouched, including hold-OK`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME))
        assertEquals(Outcome.Pass, down(b, ok, 1_000))
        assertEquals(Outcome.Pass, down(b, ok, 1_800, repeat = 5, since = 1_000))
        assertEquals(Outcome.Pass, up(b, ok, 1_000, 2_000))
        assertEquals(Outcome.Pass, down(b, blue, 3_000))
        assertEquals(Outcome.Pass, up(b, blue, 3_000, 3_100))
    }

    @Test fun `where shortcuts never act, the button passes through`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME), RemoteShortcutBinding(red, LONG, TOGGLE_FAVORITE))
        assertEquals(emptyList<RemoteShortcutAction>(), fired(hold(b, red, 1_000, 1_500, scope = NONE)))
        assertEquals(Outcome.Pass, down(b, red, 5_000, scope = NONE))
    }

    @Test fun `the place a press started decides it, even if the screen changes while held`() {
        val b = listOf(RemoteShortcutBinding(red, LONG, TOGGLE_FAVORITE), RemoteShortcutBinding(blue, SHORT, CHANNEL_LIST))
        // Started over a film: the hold toggles Favorites even if the player closes meanwhile.
        assertEquals(Outcome.Consume, down(b, red, 1_000, scope = PLAYER_VOD))
        assertEquals(Outcome.Fire(TOGGLE_FAVORITE), down(b, red, 1_700, repeat = 3, since = 1_000, scope = BROWSE))
        assertEquals(Outcome.Consume, up(b, red, 1_000, 1_800, scope = BROWSE))
        // The channel list is for live TV only: over a film the button is left alone.
        assertEquals(Outcome.Pass, down(b, blue, 3_000, scope = PLAYER_VOD))
        assertEquals(Outcome.Fire(CHANNEL_LIST), down(b, blue, 4_000, scope = PLAYER_LIVE))
    }

    @Test fun `another button in the middle of a hold does not lose it`() {
        val b = listOf(RemoteShortcutBinding(red, SHORT, OPEN_HOME), RemoteShortcutBinding(red, LONG, OPEN_GUIDE))
        assertEquals(Outcome.Consume, down(b, red, 1_000))
        assertEquals(Outcome.Pass, down(b, ok, 1_100))
        assertEquals("the press was replaced, so its release is swallowed but never acts", Outcome.Consume, up(b, red, 1_000, 1_200))
    }
}
