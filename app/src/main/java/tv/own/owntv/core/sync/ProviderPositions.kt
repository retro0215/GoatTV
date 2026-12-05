package tv.own.owntv.core.sync

/**
 * Phase 10O: provider order kept without rewriting every later row.
 *
 * `sortOrder` used to be the row's absolute index in the provider's list, so a provider removing nine titles near
 * the top moved every later title by one to nine places, and a re-sync rewrote 202,650 of 277,650 movies on the onn
 * although only two had changed. Nothing reads the absolute value: every consumer orders by it (provider order,
 * date-added ties, paging, custom categories, Live TV's cursor), so a stored value only has to keep the provider's
 * relative order.
 *
 * [plan] keeps every stored value it can: the longest run of existing rows whose values still fit the new order with
 * room for the rows between them, which is the longest non-decreasing run of (stored value - index). The others,
 * and rows new in this sync, get values spread between their kept neighbours. When that would still rewrite more
 * than [rewriteLimit] rows (a reordered or densely numbered catalogue), a spacing pass gives every row [spacing]
 * of room, keeping rows that already have it, so later removals move nothing and later insertions fit between
 * existing values. The result is deterministic, strictly increasing and always within Int.
 */
internal object ProviderPositions {

    /** A row written for the first time in this sync: it has no stored value to keep. */
    const val NEW = Long.MIN_VALUE

    /** Room between neighbours after a renumber: up to 1,024, less for huge lists so every value fits an Int. */
    fun spacing(n: Int): Long = (Int.MAX_VALUE.toLong() / 2 / maxOf(n, 1)).coerceIn(1L, 1024L)

    /** Rewrites accepted before renumbering is cheaper over the next syncs. */
    fun rewriteLimit(n: Int): Int = maxOf(1_000, n / 100)

    class Plan(val values: IntArray, val kept: Int, val renumbered: Boolean) {
        /** Indices whose value differs from what is stored (always including new rows). */
        fun changed(stored: LongArray): List<Int> = values.indices.filter { stored[it] == NEW || stored[it] != values[it].toLong() }
    }

    /** [stored]: in provider order, each row's stored value, or [NEW]. */
    fun plan(stored: LongArray, rewriteLimit: Int = rewriteLimit(stored.size)): Plan {
        val n = stored.size
        if (n == 0) return Plan(IntArray(0), 0, renumbered = false)
        val gap = spacing(n)
        // 1. Keep every row that still fits, with room for one value per row between kept neighbours.
        val anchors = keepable(stored, 1L)
        val minimal = if (anchors.isEmpty()) null else fill(stored, anchors, gap)
        // New rows are written whatever the plan; the limit is on existing rows that would be rewritten.
        val existing = stored.count { it != NEW }
        if (minimal != null && existing - anchors.size <= rewriteLimit) return Plan(minimal, anchors.size, renumbered = false)
        // 2. Spacing pass: keep only rows that already have [gap] of room per row between them (a dense list keeps at
        // most one), and space everything else. Rows a previous, interrupted spacing pass already wrote are kept,
        // whatever the provider inserted or removed since, so an interrupted pass is finished, never restarted.
        // A dense list keeps at most one row here; it is renumbered upward from the start instead, so that the rows the
        // pass writes first (the end of the list) always hold the largest values and an interrupted pass stays in order.
        val spacedAnchors = keepable(stored, gap)
        val spaced = if (spacedAnchors.size < 2) null else fill(stored, spacedAnchors, gap)
        if (spaced != null) return Plan(spaced, spacedAnchors.size, renumbered = true)
        val renumbered = IntArray(n) { (it * gap).toInt() }
        val kept = (0 until n).count { stored[it] != NEW && stored[it] == renumbered[it].toLong() }
        return Plan(renumbered, kept, renumbered = true)
    }

    /**
     * Indices (increasing) of the most existing rows that can keep their values with [room] per row between them:
     * consecutive kept rows p < q need stored[q] - stored[p] >= room * (q - p), i.e. stored - room * index non-decreasing.
     */
    internal fun keepable(stored: LongArray, room: Long = 1L): IntArray {
        val idx = ArrayList<Int>()
        for (i in stored.indices) if (stored[i] != NEW) idx.add(i)
        if (idx.isEmpty()) return IntArray(0)
        val key = LongArray(idx.size) { stored[idx[it]] - room * idx[it] }
        // Patience method for the longest non-decreasing subsequence, with parents to rebuild it.
        val tails = IntArray(idx.size)
        val parent = IntArray(idx.size) { -1 }
        var len = 0
        for (k in key.indices) {
            var lo = 0
            var hi = len
            while (lo < hi) { // first tail whose key is greater than key[k] (non-decreasing: equal keys extend)
                val mid = (lo + hi) ushr 1
                if (key[tails[mid]] <= key[k]) lo = mid + 1 else hi = mid
            }
            if (lo > 0) parent[k] = tails[lo - 1]
            tails[lo] = k
            if (lo == len) len++
        }
        val out = IntArray(len)
        var k = tails[len - 1]
        for (pos in len - 1 downTo 0) {
            out[pos] = idx[k]
            k = parent[k]
        }
        return out
    }

    /** Values for every row given the kept [anchors]; null when one would not fit in an Int. */
    private fun fill(stored: LongArray, anchors: IntArray, gap: Long): IntArray? {
        val n = stored.size
        val v = LongArray(n)
        val first = anchors.first()
        val last = anchors.last()
        for (i in 0 until first) v[i] = stored[first] - gap * (first - i)
        for (a in 0 until anchors.size - 1) {
            val p = anchors[a]
            val q = anchors[a + 1]
            val sp = stored[p]
            val span = stored[q] - sp
            for (i in p until q) v[i] = sp + span * (i - p) / (q - p)
        }
        for (i in last until n) v[i] = stored[last] + gap * (i - last)
        if (v.any { it < Int.MIN_VALUE || it > Int.MAX_VALUE }) return null
        return IntArray(n) { v[it].toInt() }
    }
}
