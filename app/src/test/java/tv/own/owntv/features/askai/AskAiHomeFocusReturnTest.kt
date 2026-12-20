package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Closing the full-screen Ask AI returns focus to the Ask AI button in the top bar (owner, 20 Dec 2026), not to the
 * first card on Home that the system's default focus search picked before.
 */
class AskAiHomeFocusReturnTest {
    private fun src(path: String) = File("src/main/java/tv/own/owntv/$path").readText().replace("\r\n", "\n")

    @Test
    fun backAndGoBackBothCloseToTheAskAiButton() {
        val shell = src("features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("onBack = { closeAskAiToHome() }"))
        assertTrue(shell.contains("AskAiActionKind.GO_BACK -> { closeAskAiToHome(); true }"))
        assertEquals(1, Regex("""val closeAskAiToHome = \{""").findAll(shell).count())
        assertFalse("Ask AI's Back no longer just switches section", shell.contains("onBack = { onSelectSection(MainSection.HOME) }"))
    }

    @Test
    fun theRailTakesFocusFirstThenTheButton() {
        val shell = src("features/shell/OwnTVShell.kt")
        val body = shell.substringAfter("val closeAskAiToHome = {").substringBefore("\n    }\n")
        val rail = body.indexOf("sidebarFocus.requestFocus()")
        val button = body.indexOf("askAiPillFocus.requestFocus()")
        assertTrue(body.contains("onSelectSection(MainSection.HOME)"))
        assertTrue("the rail first: the button is focusable only while the rail holds focus", rail in 0 until button)
        assertTrue(shell.contains("askAiFocusRequester = askAiPillFocus,"))
    }

    @Test
    fun theTopBarButtonCarriesTheRequesterAndKeepsItsFocusRule() {
        val bar = src("features/shell/components/TopBar.kt")
        assertTrue(bar.contains("AskAiPill(onClick = onAskAiClick, visible = searchVisible, focusRequester = askAiFocusRequester)"))
        val pill = bar.substringAfter("private fun AskAiPill(").substringBefore("contentAlignment")
        assertTrue(pill.contains("Modifier.focusRequester(focusRequester)"))
        assertTrue(pill.contains(".focusProperties { canFocus = visible }"))
    }
}
