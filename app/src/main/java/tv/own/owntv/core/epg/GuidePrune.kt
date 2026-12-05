package tv.own.owntv.core.epg

/**
 * The expired-programme prune as bounded work. Phase 10O on the onn: run before every import, it deleted in 5,000-row
 * batches for 18 minutes without finishing, logging nothing, until the device ran out of storage. Now each run stops
 * after [Budget.maxBatches] batches or [Budget.maxMs]; what is left is removed by the next import or maintenance run.
 * It reports progress every [Budget.reportEvery] batches, and [afterBatch] may stop it (storage, see WalGuard).
 */
object GuidePrune {

    data class Budget(val maxBatches: Int, val maxMs: Long, val reportEvery: Int = 20)

    /** [ms] excludes [waitedMs], the time spent giving way to other writes before batches (see [run]'s pause). */
    data class Result(val removed: Int, val batches: Int, val complete: Boolean, val ms: Long, val waitedMs: Long = 0L)

    /** [pause] runs before every batch and returns how long it waited; that wait never counts against [Budget.maxMs]. */
    suspend fun run(
        budget: Budget,
        batchSize: Int,
        clock: () -> Long,
        batch: suspend () -> Int,
        afterBatch: () -> Unit = {},
        report: (Result) -> Unit = {},
        pause: suspend () -> Long = { 0L },
    ): Result {
        val startedAt = clock()
        var removed = 0
        var batches = 0
        var waited = 0L
        while (true) {
            waited += pause()
            val n = batch()
            removed += n
            batches++
            if (n < batchSize) return Result(removed, batches, complete = true, ms = clock() - startedAt - waited, waitedMs = waited)
            afterBatch()
            val elapsed = clock() - startedAt - waited
            if (batches % budget.reportEvery == 0) report(Result(removed, batches, complete = false, ms = elapsed, waitedMs = waited))
            if (batches >= budget.maxBatches || elapsed >= budget.maxMs) {
                return Result(removed, batches, complete = false, ms = elapsed, waitedMs = waited)
            }
        }
    }
}
