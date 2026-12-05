package tv.own.owntv.core.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.WalGuard
import tv.own.owntv.core.database.dao.SortOrderMove
import tv.own.owntv.core.sync.ProviderPositions.NEW

/**
 * Phase 10O: the provider-position planner. On the onn a provider removed nine titles near the top of a 277,650-title
 * list and the re-sync rewrote 202,650 positions; only relative order is ever read, so stored values only have to keep
 * it. Synthetic data only.
 */
class ProviderPositionsTest {

    private val gap = 1024L

    private fun spaced(n: Int) = LongArray(n) { it * gap }

    private fun assertStrictlyIncreasing(v: IntArray) {
        for (i in 1 until v.size) assertTrue("value $i (${v[i]}) after ${v[i - 1]}", v[i] > v[i - 1])
    }

    private fun writes(stored: LongArray, plan: ProviderPositions.Plan) = plan.changed(stored).size

    @Test fun `an identical catalogue writes nothing`() {
        val s = spaced(50_000)
        val p = ProviderPositions.plan(s)
        assertEquals(0, writes(s, p))
        assertFalse(p.renumbered)
    }

    @Test fun `an identical densely numbered catalogue also writes nothing`() {
        val s = LongArray(50_000) { it.toLong() }
        assertEquals(0, writes(s, ProviderPositions.plan(s)))
    }

    @Test fun `titles removed near the start move nothing`() {
        val before = spaced(50_000).toMutableList()
        listOf(40, 900, 901, 12_000).sortedDescending().forEach { before.removeAt(it) }
        val s = before.toLongArray()
        val p = ProviderPositions.plan(s)
        assertEquals(0, writes(s, p))
        assertStrictlyIncreasing(p.values)
    }

    @Test fun `titles inserted near the start write only themselves`() {
        val list = spaced(50_000).toMutableList()
        repeat(8) { list.add(100 + it, NEW) }
        val s = list.toLongArray()
        val p = ProviderPositions.plan(s)
        assertEquals(8, writes(s, p))
        assertStrictlyIncreasing(p.values)
        assertFalse(p.renumbered)
    }

    @Test fun `arbitrary provider reordering writes only the moved titles and follows the new order`() {
        val rnd = java.util.Random(5)
        val list = spaced(20_000).toMutableList()
        repeat(30) { val x = list.removeAt(rnd.nextInt(list.size)); list.add(rnd.nextInt(list.size), x) }
        val s = list.toLongArray()
        val p = ProviderPositions.plan(s)
        assertTrue("about the moved titles: ${writes(s, p)}", writes(s, p) in 1..30)
        assertStrictlyIncreasing(p.values)
    }

    @Test fun `a reversed catalogue is renumbered once and is then stable`() {
        val s = LongArray(5_000) { (5_000 - it) * gap }
        val p = ProviderPositions.plan(s)
        assertTrue(p.renumbered)
        assertStrictlyIncreasing(p.values)
        val next = LongArray(p.values.size) { p.values[it].toLong() }
        assertEquals(0, writes(next, ProviderPositions.plan(next)))
    }

    @Test fun `an exhausted gap is repaired locally, without a global renumber`() {
        val list = spaced(50_000).toMutableList()
        repeat(2_000) { list.add(1_000, NEW) } // more than the 1,024 room between two titles
        val s = list.toLongArray()
        val p = ProviderPositions.plan(s)
        assertFalse(p.renumbered)
        assertStrictlyIncreasing(p.values)
        assertTrue("the 2,000 new titles and a few neighbours: ${writes(s, p)}", writes(s, p) in 2_000..2_010)
    }

    @Test fun `values never overflow - a list near the Int limit is renumbered into range`() {
        val s = LongArray(3_000) { Int.MAX_VALUE.toLong() - 2_999 + it }.toMutableList().also { repeat(5_000) { _ -> it.add(NEW) } }.toLongArray()
        val p = ProviderPositions.plan(s)
        assertStrictlyIncreasing(p.values)
        assertTrue(p.values.all { it in Int.MIN_VALUE..Int.MAX_VALUE })
    }

    @Test fun `equal stored values (collisions) end up distinct and in order`() {
        val s = LongArray(3_000) { (it / 3).toLong() } // three titles share each value
        val p = ProviderPositions.plan(s)
        assertStrictlyIncreasing(p.values)
    }

    @Test fun `the plan is deterministic`() {
        val rnd = java.util.Random(9)
        val s = LongArray(10_000) { if (rnd.nextInt(20) == 0) NEW else rnd.nextInt(1_000_000).toLong() }
        assertArrayEquals(ProviderPositions.plan(s).values, ProviderPositions.plan(s.copyOf()).values)
    }

    @Test fun `the first sync of a densely numbered catalogue renumbers once, then later syncs write only what changed`() {
        // The onn's shape: dense values, nine removals near the top, eight insertions further down.
        val n = 30_000
        val list = LongArray(n) { it.toLong() }.toMutableList()
        listOf(85, 86, 111, 289, 945, 949, 952, 1_053, 1_091).sortedDescending().forEach { list.removeAt(it) }
        listOf(10_920, 10_921, 10_922, 13_020, 13_021, 13_022, 13_023, 14_528).forEach { list.add(it, NEW) }
        val first = list.toLongArray()
        val p1 = ProviderPositions.plan(first)
        assertTrue("dense values: renumbered once", p1.renumbered)
        assertStrictlyIncreasing(p1.values)
        // The next sync: the same kind of change again.
        val list2 = p1.values.map { it.toLong() }.toMutableList()
        listOf(85, 86, 111, 289, 945, 949, 952, 1_053, 1_091).sortedDescending().forEach { list2.removeAt(it) }
        listOf(10_920, 10_921, 10_922, 13_020, 13_021, 13_022, 13_023, 14_528).forEach { list2.add(it, NEW) }
        val second = list2.toLongArray()
        val p2 = ProviderPositions.plan(second)
        assertFalse(p2.renumbered)
        assertEquals("only the eight new titles", 8, writes(second, p2))
    }

    /** The planner writes from the end of the list backwards, so a renumber stopped part-way leaves a valid order. */
    @Test fun `a renumber interrupted part-way leaves the order valid and the next sync does not start over`() {
        val n = 20_000
        val dense = LongArray(n) { it.toLong() }.toMutableList().also { it.add(50, NEW) }.toLongArray() // one insertion: dense values cannot take it locally... until renumbered
        val p = ProviderPositions.plan(dense, rewriteLimit = 0)
        assertTrue(p.renumbered)
        // Apply only the last 7,000 rows (end first), as an interrupted pass would.
        val after = LongArray(dense.size) { i -> if (i >= dense.size - 7_000) p.values[i].toLong() else dense[i] }
        for (i in 1 until after.size) if (after[i] != NEW && after[i - 1] != NEW) assertTrue("order still valid at $i", after[i] > after[i - 1])
        val next = ProviderPositions.plan(after)
        assertFalse("no second full renumber", next.renumbered)
        assertTrue("at most the new title and its neighbours: ${writes(after, next)}", writes(after, next) <= 60)
    }

    /**
     * A partly spaced catalogue whose start was reordered needs the spacing pass; rows that already have room keep
     * their values even when they sit off the renumber grid, so the pass rewrites only the reordered start.
     */
    @Test fun `the spacing pass keeps rows that already have room and rewrites only the rest`() {
        val n = 12_000
        val head = 3_000
        val stored = LongArray(n) { i -> if (i < head) (head - 1 - i).toLong() else i * gap + 7 }
        val p = ProviderPositions.plan(stored)
        assertTrue("2,999 reordered rows exceed the rewrite limit, so the spacing pass runs", p.renumbered)
        assertStrictlyIncreasing(p.values)
        for (i in head until n) assertEquals("spaced row $i kept", stored[i], p.values[i].toLong())
        assertTrue("only the reordered start is written: ${writes(stored, p)}", writes(stored, p) <= head)
        assertTrue(p.kept >= n - head)
    }

    // ---- The planner's collection and writing ----

    private fun collect(planner: PositionPlanner, ids: List<Long>, stored: List<Int>) {
        ids.forEachIndexed { i, id -> planner.existing(i, id, stored[i]) }
    }

    @Test fun `a remote id listed twice counts once`() = runBlocking {
        val planner = PositionPlanner("TEST")
        collect(planner, listOf(1, 2, 3), listOf(0, 1024, 2048))
        planner.existing(3, 2, 1024) // the provider repeated row 2
        planner.added(4, "x"); planner.added(5, "x")
        val written = mutableListOf<SortOrderMove>()
        val r = planner.apply(idsFor = { mapOf("x" to 9L) }, write = { written += it }, guard = null)
        assertEquals(4, r.rows)
        assertEquals(listOf(9L), written.map { it.id })
    }

    @Test fun `positions are written end first, in transactions of 5,000`() = runBlocking {
        val planner = PositionPlanner("TEST")
        val n = 12_000
        repeat(n) { planner.existing(it, it + 1L, n - it) } // reversed: everything moves
        val chunks = mutableListOf<List<SortOrderMove>>()
        planner.apply(idsFor = { emptyMap() }, write = { chunks += it }, guard = null)
        assertEquals(listOf(5_000, 5_000, 2_000), chunks.map { it.size })
        assertEquals("the last row of the list is written first", n.toLong(), chunks.first().first().id)
    }

    @Test fun `a storage stop ends the position pass, not the sync`() = runBlocking {
        val planner = PositionPlanner("TEST")
        repeat(12_000) { planner.existing(it, it + 1L, 12_000 - it) }
        var free = Long.MAX_VALUE
        val guard = WalGuard(object : WalGuard.Wal {
            override fun checkpointPassive(): WalGuard.Checkpoint? = null
            override fun pageSize(): Long = 4096
            override fun freeBytes(): Long = free
        })
        val r = planner.apply(idsFor = { emptyMap() }, write = { free = 10L * 1024 * 1024 }, guard = guard)
        assertFalse(r.complete)
        assertEquals(5_000, r.written)
    }

    @Test fun `a cancellation between transactions stops before the next one`() = runBlocking {
        val planner = PositionPlanner("TEST")
        repeat(12_000) { planner.existing(it, it + 1L, 12_000 - it) }
        var chunks = 0
        val job = launch(kotlinx.coroutines.Dispatchers.Default) {
            planner.apply(idsFor = { emptyMap() }, write = { chunks++; kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.cancel() }, guard = null)
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("the first transaction only", 1, chunks)
    }

    @Test fun `cancellation stops the position pass`() {
        val planner = PositionPlanner("TEST")
        repeat(12_000) { planner.existing(it, it + 1L, 12_000 - it) }
        assertThrows(CancellationException::class.java) {
            runBlocking { planner.apply(idsFor = { emptyMap() }, write = { throw CancellationException("stopped by Android") }, guard = null) }
        }
    }
}
