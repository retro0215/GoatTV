package tv.own.owntv.features.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/**
 * A7-SHOWALL: the Guide option only re-shows guide channels that have no programmes in the loaded period
 * ([GuideNav.visibleChannels]); it never adds playlist channels without a guide match. The label must say so.
 */
class GuideShowAllLabelTest {

    private val strings = File("src/main/res/values/strings_content.xml").readText()

    private fun string(name: String): String =
        Regex("<string name=\"$name\">([^<]*)</string>").find(strings)!!.groupValues[1]

    @Test fun `the toggle names what it shows and hides`() {
        assertEquals("Show channels with no listings", string("content_epg_show_all_channels"))
        assertEquals("Hide channels with no listings", string("content_epg_hide_empty_channels"))
        assertEquals("Channels with no listings are hidden", string("content_epg_empty_hidden"))
    }

    @Test fun `no Guide label promises every channel`() {
        val epgLabels = Regex("<string name=\"content_epg_[a-z_]+\">([^<]*)</string>").findAll(strings).map { it.groupValues[1] }
        assertFalse(epgLabels.any { it.contains("all channels", ignoreCase = true) })
    }
}
