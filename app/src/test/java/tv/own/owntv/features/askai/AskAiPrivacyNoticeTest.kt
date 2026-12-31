package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AskAiPrivacyNoticeTest {
    private fun file(path: String) = (File(path).takeIf(File::exists) ?: File("app/$path")).readText()
    private fun texts(lang: String): Map<String, String> =
        Regex("""<string name="(ask_ai_privacy_\w+)">(.*?)</string>""").findAll(file("src/main/res/values$lang/strings_features.xml"))
            .associate { it.groupValues[1] to it.groupValues[2] }

    @Test
    fun `the notice is complete in English, Spanish and French`() {
        val en = texts("")
        assertEquals(AskAiPrivacy.SECTIONS.size * 2 + 3, en.size) // title, introduction, hint
        assertEquals(AskAiPrivacy.SECTIONS.size, AskAiPrivacy.SECTIONS.flatMap { listOf(it.first, it.second) }.toSet().size / 2)
        for (lang in listOf("-es", "-fr")) {
            val t = texts(lang)
            assertEquals(lang, en.keys, t.keys)
            en.forEach { (k, v) ->
                assertEquals("$lang $k names the app equally often", v.split("%1\$s").size, t.getValue(k).split("%1\$s").size)
                assertTrue("$lang $k is translated", t.getValue(k) != v)
            }
        }
    }

    @Test
    fun `no address, placeholder or link is left in the notice`() {
        for (lang in listOf("", "-es", "-fr")) texts(lang).forEach { (k, v) ->
            assertFalse("$lang $k", v.contains('@') || v.contains('{') || v.contains("http") || v.contains("privacy_email"))
        }
    }

    @Test
    fun `it is due once, and again only for a changed text`() {
        assertTrue(AskAiPrivacy.due(0))
        assertFalse(AskAiPrivacy.due(AskAiPrivacy.VERSION))
        assertTrue(AskAiPrivacy.due(AskAiPrivacy.VERSION - 1))
    }

    @Test
    fun `the OK that opened Ask AI does not close the notice`() {
        val p = FreshPress()
        assertFalse(p.accepts(down = true, repeat = 3)) // still held down
        assertFalse(p.accepts(down = false, repeat = 0)) // its release
        assertTrue(p.accepts(down = true, repeat = 0))
        assertTrue(p.accepts(down = false, repeat = 0))
    }

    @Test
    fun `both ways into Ask AI wait behind the notice`() {
        val dir = "src/main/java/tv/own/owntv/features/askai"
        for ((name, content) in listOf("AskAiScreen" to "AskAiScreenContent(", "AskAiPlayerOverlay" to "AskAiPlayerOverlayContent(")) {
            val code = file("$dir/$name.kt")
            assertTrue(name, Regex("AskAiPrivacyGate\\(onLeave = .+\\) \\{ ${Regex.escape(content)}").containsMatchIn(code))
            assertEquals("$name: the content is only reached through the gate", 2, code.split(content).size - 1)
        }
        assertTrue("leaving drops a voice-key request", file("$dir/AskAiScreen.kt").contains("onLeave = { vm.takeListenRequest(); actions.onBack() }"))
        assertTrue(file("$dir/AskAiPrefsPanel.kt").contains("AskAiPrivacyNotice("))
        assertTrue(file("src/main/java/tv/own/owntv/features/shell/components/SettingsScreen.kt").contains("askai.AskAiPrivacyNotice("))
    }
}
