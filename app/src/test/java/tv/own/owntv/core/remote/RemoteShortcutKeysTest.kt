package tv.own.owntv.core.remote

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P2-D: a shortcut can only go on a button GoatTV does not use itself. This scans the app's sources for every place
 * a button is handled (Compose `Key.X` and `KeyEvent.KEYCODE_X`) and fails when one of the assignable buttons is
 * handled anywhere, so a later feature cannot end up fighting with a customer's shortcut.
 */
class RemoteShortcutKeysTest {
    private val main = File("src/main/java/tv/own/owntv")

    /** Each assignable button: its KeyEvent name and its Compose name. */
    private val names: Map<Int, Pair<String, String>> = mapOf(
        KeyEvent.KEYCODE_GUIDE to ("GUIDE" to "Guide"),
        KeyEvent.KEYCODE_INFO to ("INFO" to "Info"),
        KeyEvent.KEYCODE_CAPTIONS to ("CAPTIONS" to "Captions"),
        KeyEvent.KEYCODE_PROG_RED to ("PROG_RED" to "ProgramRed"),
        KeyEvent.KEYCODE_PROG_GREEN to ("PROG_GREEN" to "ProgramGreen"),
        KeyEvent.KEYCODE_PROG_YELLOW to ("PROG_YELLOW" to "ProgramYellow"),
        KeyEvent.KEYCODE_PROG_BLUE to ("PROG_BLUE" to "ProgramBlue"),
        KeyEvent.KEYCODE_BOOKMARK to ("BOOKMARK" to "Bookmark"),
        KeyEvent.KEYCODE_LAST_CHANNEL to ("LAST_CHANNEL" to "LastChannel"),
        KeyEvent.KEYCODE_TV to ("TV" to "Tv"),
        KeyEvent.KEYCODE_DVR to ("DVR" to "Dvr"),
        KeyEvent.KEYCODE_WINDOW to ("WINDOW" to "Window"),
        KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK to ("MEDIA_AUDIO_TRACK" to "MediaAudioTrack"),
        KeyEvent.KEYCODE_TV_TELETEXT to ("TV_TELETEXT" to "TvTeletext"),
        KeyEvent.KEYCODE_TV_ZOOM_MODE to ("TV_ZOOM_MODE" to "TvZoomMode"),
        KeyEvent.KEYCODE_F1 to ("F1" to "F1"),
        KeyEvent.KEYCODE_F2 to ("F2" to "F2"),
        KeyEvent.KEYCODE_F3 to ("F3" to "F3"),
        KeyEvent.KEYCODE_F4 to ("F4" to "F4"),
        KeyEvent.KEYCODE_BUTTON_1 to ("BUTTON_1" to "Button1"),
        KeyEvent.KEYCODE_BUTTON_2 to ("BUTTON_2" to "Button2"),
        KeyEvent.KEYCODE_BUTTON_3 to ("BUTTON_3" to "Button3"),
        KeyEvent.KEYCODE_BUTTON_4 to ("BUTTON_4" to "Button4"),
    )

    /** The shortcut feature itself names these buttons (the list and their labels); nothing else may. */
    private val shortcutFiles = setOf("RemoteShortcuts.kt", "RemoteShortcutsSettingsScreen.kt")

    @Test fun `the test knows every assignable button`() {
        assertEquals(RemoteShortcuts.assignableKeys, names.keys)
    }

    @Test fun `no assignable button is handled anywhere else in GoatTV`() {
        val sources = main.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name !in shortcutFiles }.toList()
        assertTrue("sources found", sources.size > 200)
        val hits = mutableListOf<String>()
        for (f in sources) {
            val text = f.readText()
            for ((keyName, composeName) in names.values) {
                if (Regex("""KEYCODE_$keyName\b""").containsMatchIn(text) || Regex("""\bKey\.$composeName\b""").containsMatchIn(text)) {
                    hits += "${f.relativeTo(main)}: $keyName"
                }
            }
        }
        assertEquals("assignable buttons GoatTV now handles itself; take them off RemoteShortcuts.assignableKeys", emptyList<String>(), hits)
    }

    @Test fun `the manifest declares no handler for an assignable button either`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        for ((keyName, _) in names.values) assertTrue(keyName, !Regex("""KEYCODE_$keyName\b""").containsMatchIn(manifest))
    }
}
