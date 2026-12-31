package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import tv.own.owntv.BuildConfig
import tv.own.owntv.features.shell.MainSection
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Owner, 18 Dec 2026: Ask AI is always on only in GoatTV Test. Owner, 30 Dec 2026: the customer apps carry the service
 * client and the microphone permission, and show nothing until the service allows the customer.
 */
class AskAiFlagTest {
    private val testBuild = BuildConfig.BUILD_TYPE == "tutorialTest"

    @Test
    fun askAiIsAlwaysOnOnlyInTheTestBuildType_andOffByDefaultForCustomers() {
        assertEquals("ASK_AI in ${BuildConfig.FLAVOR}/${BuildConfig.BUILD_TYPE}", testBuild, BuildConfig.ASK_AI)
        assertEquals(!testBuild, BuildConfig.ASK_AI_CLIENT)
        AskAiAccess.current = null
        assertEquals(testBuild, MainSection.askAiEnabled)
    }

    @Test
    fun theTestBuildNeverHoldsTheProductionService_andNoBuildHoldsAStagingOne() {
        if (testBuild) assertEquals("", BuildConfig.ASK_AI_SERVICE_URL)
        assertTrue(BuildConfig.ASK_AI_SERVICE_URL.isEmpty() || Regex("^https://[a-z0-9.-]+$").matches(BuildConfig.ASK_AI_SERVICE_URL))
        assertFalse(Regex("stag|test|local").containsMatchIn(BuildConfig.ASK_AI_SERVICE_URL))
    }

    @Test
    fun theMicrophoneIsDeclaredForEveryBrand_andNeverRequiredToInstall() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        fun all(tag: String) = doc.getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as Element } }
        assertTrue(all("uses-permission").any { it.getAttribute("android:name") == "android.permission.RECORD_AUDIO" })
        assertEquals("false", all("uses-feature").single { it.getAttribute("android:name") == "android.hardware.microphone" }.getAttribute("android:required"))
        assertTrue(all("action").any { it.getAttribute("android:name") == "android.speech.RecognitionService" })
    }
}
