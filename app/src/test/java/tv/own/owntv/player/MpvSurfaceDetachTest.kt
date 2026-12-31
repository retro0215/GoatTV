package tv.own.owntv.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** PLAY-ANR-001: leaving a 4K title that is still opening must not hold the main thread in libmpv. */
class MpvSurfaceDetachTest {

    @Test fun `a free mpv thread detaches before the call returns`() {
        val executor = Executors.newSingleThreadExecutor()
        var ran = false
        assertTrue(MpvSurfaceDetach.runBounded(executor, 1_000) { ran = true })
        assertTrue(ran)
        executor.shutdownNow()
    }

    @Test fun `a busy mpv thread is waited for only briefly`() {
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        executor.execute { release.await() } // the core is busy: the command thread is stuck in libmpv
        val started = System.nanoTime()
        assertFalse(MpvSurfaceDetach.runBounded(executor, 200) {})
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("waited $waitedMs ms", waitedMs < 1_000)
        release.countDown()
        executor.shutdownNow()
    }

    @Test fun `a detach that throws or cannot be queued never blocks`() {
        val executor = Executors.newSingleThreadExecutor()
        assertTrue(MpvSurfaceDetach.runBounded(executor, 1_000) { error("mpv gone") })
        executor.shutdownNow()
        assertFalse(MpvSurfaceDetach.runBounded({ throw RejectedExecutionException() }, 1_000) {})
    }

    @Test fun `the wait stays far below Android's 5 s input timeout`() {
        assertTrue(OwnTVPlayer.SURFACE_DETACH_WAIT_MS in 500L..2_000L)
    }

    @Test fun `the surface entry points never call libmpv on the main thread`() {
        val src = File("src/main/java/tv/own/owntv/player/OwnTVPlayer.kt").readText()
        val attach = src.substring(src.indexOf("fun attachSurface(surface: Surface)"), src.indexOf("fun setSurfaceSize("))
        val detach = src.substring(src.indexOf("fun detachSurface() {"), src.indexOf("// --- Audio Mode"))
        val direct = Regex("""mpv\?\.(set|get|attach|detach|command)""")
        assertFalse("attachSurface calls libmpv directly", direct.containsMatchIn(attach))
        assertFalse("detachSurface calls libmpv directly", direct.containsMatchIn(detach))
        assertTrue(detach.contains("MpvSurfaceDetach.runBounded(mpvExecutor, SURFACE_DETACH_WAIT_MS)"))
    }
}
