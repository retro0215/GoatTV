package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.BuildConfig
import tv.own.owntv.features.shell.MainSection

/** Owner, 18 Dec 2026: Ask AI stays off for production customers; only the GoatTV Test build type has it. */
class AskAiFlagTest {
    @Test
    fun askAiIsOnlyInTheTestBuildType() {
        val testBuild = BuildConfig.BUILD_TYPE == "tutorialTest"
        assertEquals("ASK_AI in ${BuildConfig.FLAVOR}/${BuildConfig.BUILD_TYPE}", testBuild, BuildConfig.ASK_AI)
        assertEquals(testBuild, MainSection.askAiEnabled)
    }
}
