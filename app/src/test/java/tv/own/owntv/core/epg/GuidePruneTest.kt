package tv.own.owntv.core.epg

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 10O: the expired-programme prune as bounded, reported, stoppable work (see [GuidePrune]). */
class GuidePruneTest {

    private fun rows(total: Int, size: Int = 5): suspend () -> Int {
        var left = total
        return { minOf(size, left).also { left -= it } }
    }

    @Test fun `a backlog smaller than the budget is removed completely`() = runBlocking {
        val r = GuidePrune.run(GuidePrune.Budget(maxBatches = 10, maxMs = Long.MAX_VALUE), batchSize = 5, clock = { 0L }, batch = rows(23))
        assertEquals(GuidePrune.Result(removed = 23, batches = 5, complete = true, ms = 0), r)
    }

    @Test fun `a larger backlog stops at the batch budget and the next run continues`() = runBlocking {
        val batch = rows(100)
        val budget = GuidePrune.Budget(maxBatches = 4, maxMs = Long.MAX_VALUE)
        val first = GuidePrune.run(budget, 5, { 0L }, batch)
        assertEquals(20, first.removed); assertEquals(4, first.batches); assertFalse(first.complete)
        val second = GuidePrune.run(budget, 5, { 0L }, batch)
        assertEquals(20, second.removed)
    }

    /** The batch never comes back short, so only the budget ends it: the timeout turns a missing budget into a failure, not a hang. */
    @Test(timeout = 5_000) fun `it stops at the time budget`() = runBlocking {
        var now = 0L
        val r = GuidePrune.run(GuidePrune.Budget(maxBatches = 1_000, maxMs = 30), 5, { now }, batch = { now += 10; 5 })
        assertEquals(3, r.batches); assertFalse(r.complete); assertEquals(30, r.ms)
    }

    @Test fun `it reports progress as it goes`() = runBlocking {
        val reports = mutableListOf<Int>()
        GuidePrune.run(GuidePrune.Budget(maxBatches = 10, maxMs = Long.MAX_VALUE, reportEvery = 3), 5, { 0L }, rows(100), report = { reports += it.batches })
        assertEquals(listOf(3, 6, 9), reports)
    }

    @Test fun `a stop between batches ends it, with the batches already removed`() {
        var removed = 0
        var checks = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                GuidePrune.run(GuidePrune.Budget(maxBatches = 10, maxMs = Long.MAX_VALUE), 5, { 0L },
                    batch = { removed += 5; 5 }, afterBatch = { if (++checks == 2) throw IllegalStateException("storage low") })
            }
        }
        assertEquals(10, removed)
    }

    @Test fun `the last partial batch needs no check after it`() = runBlocking {
        var checks = 0
        val r = GuidePrune.run(GuidePrune.Budget(10, Long.MAX_VALUE), 5, { 0L }, rows(12), afterBatch = { checks++ })
        assertTrue(r.complete); assertEquals(2, checks)
    }

    /** Phase 10O: waiting for a catalogue sync's writes before a batch never uses up the time budget. The batch never comes
     * back short, so the timeout turns a missing budget into a failure, not a hang. */
    @Test(timeout = 5_000) fun `time spent waiting before batches does not count against the time budget`() = runBlocking {
        var now = 0L
        val r = GuidePrune.run(
            GuidePrune.Budget(maxBatches = 6, maxMs = 250), 5, { now },
            batch = { now += 10; 5 },
            pause = { now += 100; 100L },
        )
        assertEquals("6 batches of 10 ms of work: the 600 ms of waiting is not counted", 6, r.batches)
        assertEquals(60L, r.ms)
        assertEquals(600L, r.waitedMs)
    }
}
