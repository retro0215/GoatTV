package tv.own.owntv.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Phase 10O Stage 6B-5 (RAPID-SEEK-MEM-001): fast-forward and rewind presses that arrive close together become one
 * seek. On the onn, 68 fast-forward presses about 0.4 s apart were 68 separate mpv seeks, each refilling the stream
 * cache: the app grew from ~290 to 445 MB and the low-memory killer cleared 28 background apps.
 *
 * Each press moves a pending target (from the position on screen at the first press, so presses add up exactly); the
 * caller shows that target at once, and the one real seek runs [windowMs] after the last press. A target is kept
 * inside the title, short of its very end ([END_GUARD_MS]): fast-forwarding into the end used to end the file at
 * once. A new title or a stop drops the pending seek ([cancel]).
 */
class SeekCoalescer(
    private val scope: CoroutineScope,
    private val windowMs: Long = WINDOW_MS,
    private val apply: (targetMs: Long) -> Unit,
) {
    private var target: Long? = null
    private var job: Job? = null

    /** The target on screen while a seek is pending, else null. */
    val pendingTarget: Long? @Synchronized get() = target

    /** Moves the pending target by [deltaMs] (starting from [currentMs]) and returns it, for the screen. */
    @Synchronized
    fun seekBy(deltaMs: Long, currentMs: Long, durationMs: Long): Long {
        val t = clamp((target ?: currentMs) + deltaMs, durationMs)
        target = t
        job?.cancel()
        job = scope.launch {
            delay(windowMs)
            fire()
        }
        return t
    }

    /** Drops a pending seek (a new title, a stop): nothing is applied. */
    @Synchronized
    fun cancel() {
        job?.cancel()
        job = null
        target = null
    }

    private fun fire() {
        val t = synchronized(this) {
            val pending = target
            target = null
            job = null
            pending
        } ?: return
        apply(t)
    }

    companion object {
        const val WINDOW_MS = 350L
        const val END_GUARD_MS = 2_000L

        fun clamp(targetMs: Long, durationMs: Long): Long {
            val upper = if (durationMs > 0) (durationMs - END_GUARD_MS).coerceAtLeast(0L) else Long.MAX_VALUE
            return targetMs.coerceIn(0L, upper)
        }
    }
}
