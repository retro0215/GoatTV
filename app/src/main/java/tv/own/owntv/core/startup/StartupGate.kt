package tv.own.owntv.core.startup

import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * PERF-STARTUP-WORKER (4.6.6): a WorkManager job that starts with the UI (a pending sync rescheduled at process start)
 * used to build its dependency graph under Koin's lock while [StartupWarmup] built the same singletons for the first
 * screen. On the onn (16 Dec 2026 cold trace) the warm-up waited 2.8 s for a catalog sync worker, and the profile list
 * waited for the warm-up. While the UI is starting, a worker now waits for the warm-up first (at most [MAX_WAIT_MS]):
 * its dependencies are then already built and its lookups are instant. A worker in a process started without the UI
 * never waits. A few seconds later at most; no sync is skipped.
 */
object StartupGate {
    const val MAX_WAIT_MS = 15_000L

    @Volatile private var uiStarting = false
    @Volatile private var latch = CountDownLatch(1)

    /** The first screen is being prepared (MainActivity.onCreate, before its warm-up). */
    fun uiStarting() {
        uiStarting = true
    }

    /** The warm-up finished (or will not run): waiting workers go ahead. */
    fun warmupFinished() {
        latch.countDown()
    }

    /** Called before a worker resolves its dependencies; returns how long it waited (ms). */
    fun awaitForWorker(maxMs: Long = MAX_WAIT_MS, now: () -> Long = SystemClock::elapsedRealtime): Long {
        if (!uiStarting) return 0L
        val start = now()
        runCatching { latch.await(maxMs, TimeUnit.MILLISECONDS) }
        return now() - start
    }

    /** Tests only. */
    internal fun reset() {
        uiStarting = false
        latch = CountDownLatch(1)
    }
}
