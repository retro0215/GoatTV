package tv.own.owntv.core.database.recovery

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ANR-001: the cold-start database probe, without blocking the main thread.
 *
 * MainActivity used to open the database on a worker thread and then `join(5000)` it from onCreate, so a
 * slow open (a heavy upgrade migration on slow eMMC) froze the main thread for up to 5 s: a frozen splash
 * and an input ANR risk. The open still runs on its own thread, but the caller now suspends instead of
 * blocking, so the main thread keeps drawing the splash and handling input while it waits.
 *
 * Phase 9C: the probe waits for the open's real outcome. It used to give up after 5 s and report "healthy"
 * — the 5 s cap existed only because the old wait blocked the main thread. That started the app on a
 * database whose open had not finished: if that open then failed (a migration that runs out of storage
 * part-way, say), the failure reached whichever screen queried first, nothing recorded it, and the next
 * launch did the same — a crash loop. Now an unresolved open is never treated as healthy; after
 * [run]'s `slowAfterMs` the caller is only told the open is slow (the splash stays up meanwhile).
 *
 * One open per process: an Activity recreated while the probe runs joins the open in flight instead of
 * starting a second one, so a migration never runs twice at once.
 *
 * What the probe decides is unchanged: its error goes to [RecoveryStartup.decide] exactly as before.
 */
internal object StartupDatabaseProbe {
    sealed interface Outcome {
        data object Healthy : Outcome
        data class Failed(val error: Throwable) : Outcome
    }

    /**
     * The database opened cleanly earlier in this process. An Activity recreation (rotation, a language
     * change) used to probe again; the open is a no-op by then, so the probe is skipped.
     */
    @Volatile
    var healthyInProcess: Boolean = false
        private set

    private val lock = Any()
    private var inFlight: CompletableDeferred<Outcome>? = null

    /** Whether onCreate has to probe at all (the recovery state already decides some starts by itself). */
    fun needed(snapshot: DatabaseRecoveryState.Snapshot): Boolean =
        !snapshot.blocksOpen && snapshot.phase != DatabaseRecoveryState.Phase.RECOVERED && !healthyInProcess

    /**
     * Opens the database on its own thread (or joins the open already running) and suspends until it
     * succeeds or fails. [onSlow] runs once if that takes longer than [slowAfterMs]; the wait goes on.
     */
    suspend fun run(
        slowAfterMs: Long,
        open: () -> Unit,
        startThread: (Runnable) -> Unit = { Thread(it, "owntv-db-probe").start() },
        onSlow: () -> Unit = {},
    ): Outcome {
        val result = synchronized(lock) {
            inFlight ?: CompletableDeferred<Outcome>().also { pending ->
                inFlight = pending
                startThread {
                    val outcome = runCatching(open).fold({ Outcome.Healthy }, { Outcome.Failed(it) })
                    synchronized(lock) {
                        if (outcome == Outcome.Healthy) healthyInProcess = true
                        if (inFlight === pending) inFlight = null
                    }
                    pending.complete(outcome)
                }
            }
        }
        if (withTimeoutOrNull(slowAfterMs) { result.await() } == null) onSlow()
        return result.await()
    }

    /** The probe error [RecoveryStartup.decide] takes: none when healthy. */
    fun errorOf(outcome: Outcome): Throwable? = (outcome as? Outcome.Failed)?.error

    /** Tests only. */
    internal fun resetForTest() {
        synchronized(lock) { healthyInProcess = false; inFlight = null }
    }
}
