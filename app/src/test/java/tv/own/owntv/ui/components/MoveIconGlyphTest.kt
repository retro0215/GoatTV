package tv.own.owntv.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A7-GLYPHS: Android 7 fonts have no U+2912/U+2913, so the "⤒"/"⤓" move buttons showed empty boxes. They are
 * drawn icons now; no screen may use those characters as a label again.
 */
class MoveIconGlyphTest {

    private val screens = listOf(
        "src/main/java/tv/own/owntv/features/customize/CustomizeItemsScreen.kt",
        "src/main/java/tv/own/owntv/features/customize/CustomizeScreen.kt",
        "src/main/java/tv/own/owntv/features/settings/HomeSettingsScreen.kt",
    )

    @Test fun `no source file uses the unsupported arrow characters`() {
        val offenders = File("src/main/java").walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.readText().let { "OwnTVButton(\"\u2912\"" in it || "OwnTVButton(\"\u2913\"" in it } }
            .map { it.name }.toList()
        assertEquals(emptyList<String>(), offenders)
    }

    @Test fun `each reorder screen uses the drawn move icons`() {
        for (path in screens) {
            val text = File(path).readText()
            assertTrue(path, "icon = OwnTVIcon.MOVE_TOP, onClick = onMoveTop" in text)
            assertTrue(path, "icon = OwnTVIcon.MOVE_BOTTOM, onClick = onMoveBottom" in text)
        }
    }

    @Test fun `the move icons exist`() {
        assertTrue(OwnTVIcon.values().map { it.name }.containsAll(listOf("MOVE_TOP", "MOVE_BOTTOM")))
    }
}
