package tv.own.owntv.core.startup

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.concurrent.thread

/** PERF-STARTUP-WORKER: workers wait for the first screen's warm-up only while the UI starts, and never for long. */
class StartupGateTest {
    @After fun tearDown() = StartupGate.reset()

    @Test fun aWorkerInABackgroundOnlyProcessNeverWaits() {
        assertEquals(0L, StartupGate.awaitForWorker(maxMs = 5_000, now = System::currentTimeMillis))
    }

    @Test fun aWorkerStartedWithTheUiWaitsForTheWarmUp() {
        StartupGate.uiStarting()
        var waited = -1L
        val worker = thread { waited = StartupGate.awaitForWorker(maxMs = 5_000, now = System::currentTimeMillis) }
        Thread.sleep(200)
        assertTrue("still held while the warm-up runs", worker.isAlive)
        StartupGate.warmupFinished()
        worker.join(2_000)
        assertTrue(waited in 150..2_000)
        // Later workers in the same process go straight ahead.
        assertTrue(StartupGate.awaitForWorker(maxMs = 5_000, now = System::currentTimeMillis) < 100)
    }

    @Test fun theWaitIsBounded() {
        StartupGate.uiStarting()
        val waited = StartupGate.awaitForWorker(maxMs = 300, now = System::currentTimeMillis)
        assertTrue(waited in 250..2_000)
    }

    @Test fun theWarmUpOpensTheGateEvenWhenATargetFails() = runBlocking {
        StartupGate.uiStarting()
        StartupWarmup(listOf(StartupWarmup.Target("boom") { error("constructor failed") })).run()
        assertTrue(StartupGate.awaitForWorker(maxMs = 5_000, now = System::currentTimeMillis) < 100)
    }

    @Test fun markReadyOpensTheGate() {
        StartupGate.uiStarting()
        StartupWarmup(emptyList()).markReady()
        assertTrue(StartupGate.awaitForWorker(maxMs = 5_000, now = System::currentTimeMillis) < 100)
    }

    private fun src(rel: String) = listOf(File("src/main/java/tv/own/owntv/$rel"), File("app/src/main/java/tv/own/owntv/$rel")).first { it.exists() }.readText()

    @Test fun wiring() {
        val factory = src("core/sync/work/KoinWorkerFactory.kt")
        assertTrue(factory.indexOf("StartupGate.awaitForWorker()") in 0 until factory.indexOf("GlobalContext.get()"))
        val activity = src("MainActivity.kt")
        val onCreate = activity.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {")
        assertTrue(onCreate.indexOf("StartupGate.uiStarting()") in 0 until onCreate.indexOf("super.onCreate(savedInstanceState)"))
    }
}
