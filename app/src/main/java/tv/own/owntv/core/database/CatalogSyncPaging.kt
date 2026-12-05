package tv.own.owntv.core.database

import androidx.paging.PagingSource
import androidx.paging.PagingState

/**
 * PERF-014: whether a catalogue sync is writing the catalogue tables right now.
 *
 * A sync commits its rows in chunks of 5,000 (10,000 on a fresh source), and Room invalidates every open
 * PagingSource over those tables on each commit. A Movies or Series grid therefore reloaded about 34 times
 * during a 170k-title re-sync, and each reload could move the focused poster. [BulkInsertHelper] marks the
 * span of a sync's bulk write here; [SyncCoalescedPagingSource] holds a grid's refresh until it ends.
 *
 * Only the catalogue tables count (an EPG import also uses the bulk helper but never changes a grid).
 */
class CatalogWriteGate {
    private val lock = Any()
    private var writers = 0
    private var completed = 0L
    private val deferred = LinkedHashSet<SyncCoalescedPagingSource<*>>()

    val writing: Boolean get() = synchronized(lock) { writers > 0 }

    /** PERF-008: how many counted bulk writes have ended; it moves as soon as one ends (see [CatalogChangeSignal]). */
    val completedWrites: Long get() = synchronized(lock) { completed }

    /** A bulk write on [table] begins. Returns whether it counts (and so must be paired with [end]). */
    fun begin(table: String): Boolean {
        if (table !in CATALOG_TABLES) return false
        synchronized(lock) { writers++ }
        return true
    }

    /** A bulk write counted by [begin] ended (completed, failed or cancelled): the last one refreshes held grids. */
    fun end() {
        val flush = synchronized(lock) {
            writers = (writers - 1).coerceAtLeast(0)
            completed++
            if (writers == 0) deferred.toList().also { deferred.clear() } else emptyList()
        }
        flush.forEach { it.invalidate() }
    }

    /** Refreshes [source] now, or when the sync's bulk write ends if one is running. */
    internal fun invalidateOrHold(source: SyncCoalescedPagingSource<*>) {
        val now = synchronized(lock) {
            if (writers > 0) { deferred.add(source); false } else true
        }
        if (now) source.invalidate()
    }

    companion object {
        /** The tables a sync bulk-writes. An M3U sync writes movies and series inside its "channels" span. */
        val CATALOG_TABLES = setOf("channels", "movies", "series")

        /** The process-wide gate: [BulkInsertHelper] writes it and the catalogue grids read it. */
        val shared = CatalogWriteGate()
    }
}

/**
 * PERF-014: a catalogue grid's PagingSource that refreshes once per sync instead of once per commit.
 *
 * Used only for grids whose query reads nothing but the catalogue (All, a folder without manual order,
 * and search): no user action writes those tables, so holding the refresh can never hide something the
 * user just did. Favorites, History, custom categories and manually ordered folders keep Room's own
 * PagingSource, so a favourite, a watch or a move still shows at once.
 *
 * - The grid is empty (a first import): every commit still refreshes it, so titles appear as they arrive.
 * - Otherwise a commit marks the loaded pages out of date and the refresh waits for the sync's bulk write
 *   to end ([CatalogWriteGate.end] runs in a finally block, so a failed or cancelled sync releases it too).
 * - Out-of-date pages are never extended: a scroll that needs another page gets [LoadResult.Invalid], so the
 *   grid refreshes from the database exactly as it did before, and two snapshots are never mixed (the grids
 *   key their items by id, and a mixed snapshot could repeat one).
 */
class SyncCoalescedPagingSource<V : Any>(
    private val delegate: PagingSource<Int, V>,
    private val gate: CatalogWriteGate = CatalogWriteGate.shared,
) : PagingSource<Int, V>() {
    @Volatile private var hasItems = false
    @Volatile private var stale = false

    init {
        delegate.registerInvalidatedCallback(::onDelegateInvalidated)
        registerInvalidatedCallback { delegate.invalidate() }
    }

    private fun onDelegateInvalidated() {
        if (invalid) return
        stale = true
        if (hasItems) gate.invalidateOrHold(this) else invalidate()
    }

    override val jumpingSupported: Boolean get() = delegate.jumpingSupported
    override val keyReuseSupported: Boolean get() = delegate.keyReuseSupported

    override fun getRefreshKey(state: PagingState<Int, V>): Int? = delegate.getRefreshKey(state)

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, V> {
        if (stale) return LoadResult.Invalid()
        val result = delegate.load(params)
        if (result is LoadResult.Page && result.data.isNotEmpty()) hasItems = true
        return result
    }
}
