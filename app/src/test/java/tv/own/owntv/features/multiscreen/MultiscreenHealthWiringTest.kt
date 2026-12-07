package tv.own.owntv.features.multiscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 10O Stage 6B-1 / 6B-2: the screen-level wiring a JVM test cannot compose. The tile health logic itself is
 * covered by [MultiscreenTileHealthTest]; this checks the screen feeds it and shows what it reports.
 */
class MultiscreenHealthWiringTest {

    private fun read(path: String) =
        (File(path).takeIf { it.exists() } ?: File("app/$path")).readText().replace("\r\n", "\n")

    private val screen by lazy { read("src/main/java/tv/own/owntv/features/multiscreen/MultiscreenScreen.kt") }
    private val app by lazy { read("src/main/java/tv/own/owntv/OwnTVApp.kt") }
    private val strings by lazy { read("src/main/res/values/strings_content.xml") }

    @Test fun `a new tile's decoder waits for the laid-out grid`() {
        val gate = screen.substringAfter("startGate = {").substringBefore("},")
        assertEquals(2, Regex("withFrameNanos").findAll(gate).count())
    }

    @Test fun `the grid reports fullscreen and every tile's size to the state`() {
        assertTrue("LaunchedEffect(fullscreenId, tileHeightsPx) { msState.onLayout(fullscreenId, tileHeightsPx) }" in screen)
    }

    @Test fun `each tile shows its own buffering, reconnecting and capacity state`() {
        assertTrue("status = msState.statusOf(channel.id)," in screen)
        assertTrue("R.string.player_tune_reconnecting" in screen)
        assertTrue("MultiscreenTileRecovery.Failure.CAPACITY -> R.string.content_multiscreen_tile_capacity" in screen)
        assertTrue("name=\"content_multiscreen_tile_capacity\"" in strings)
    }

    @Test fun `memory warnings reach the open screen only, and the screen lets go of them`() {
        val effect = screen.substringAfter("DisposableEffect(msState) {\n        val onTrim").substringBefore("\n    }")
        assertTrue("MultiscreenMemoryPressure.register(onTrim)" in effect)
        assertTrue("onDispose { MultiscreenMemoryPressure.unregister(onTrim) }" in effect)
        val onTrim = app.substringAfter("override fun onTrimMemory(").substringBefore("\n    }")
        assertTrue("MultiscreenMemoryPressure.onTrimMemory(level)" in onTrim)
    }

    @Test fun `the memory registry holds one screen and a stale screen cannot unregister the new one`() {
        val seen = mutableListOf<String>()
        val old: (Int) -> Unit = { seen += "old$it" }
        val new: (Int) -> Unit = { seen += "new$it" }
        MultiscreenMemoryPressure.register(old)
        MultiscreenMemoryPressure.register(new)
        MultiscreenMemoryPressure.unregister(old)
        MultiscreenMemoryPressure.onTrimMemory(15)
        MultiscreenMemoryPressure.unregister(new)
        MultiscreenMemoryPressure.onTrimMemory(15)
        assertEquals(listOf("new15"), seen)
    }
}
