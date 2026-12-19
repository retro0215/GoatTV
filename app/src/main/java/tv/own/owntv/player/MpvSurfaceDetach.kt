package tv.own.owntv.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * PLAY-ANR-001: the main thread hands mpv's surface work to the mpv command thread and waits a bounded time, instead
 * of calling libmpv itself (a call that blocks for as long as the core is busy).
 */
internal object MpvSurfaceDetach {
    /**
     * Runs [block] on [executor] and waits up to [waitMs] for it. True when it finished in time (also when it threw:
     * a failed detach must not block either); false when it is still queued or running, or could not be queued.
     */
    fun runBounded(executor: Executor, waitMs: Long, block: () -> Unit): Boolean {
        val done = CountDownLatch(1)
        val queued = runCatching {
            executor.execute {
                try { runCatching(block) } finally { done.countDown() }
            }
        }.isSuccess
        if (!queued) return false
        return try {
            done.await(waitMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** Runs [block] on a short-lived thread of its own, so a blocked mpv command thread cannot hold it up. */
    fun abortOpen(block: () -> Unit) {
        Thread({ block() }, "mpv-abort").apply { isDaemon = true }.start()
    }
}
