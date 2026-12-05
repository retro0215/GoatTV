package tv.own.owntv.core.database

import androidx.paging.PagingSource
import androidx.paging.PagingState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

/**
 * PERF-012: Room's LimitOffsetPagingSource with one difference, the count.
 *
 * Room counts with `SELECT COUNT(*) FROM ( <sorted query> )`, which for a substring search over a 170k-title table
 * builds every matching row in sort order first. Here the count is the caller's own direct query ([Reads.count], same
 * WHERE, no ORDER BY). Everything else follows Room 2.8's implementation line for line, so the grid behaves exactly as
 * before:
 *  - the first load runs the count and the first page in ONE read transaction (one snapshot);
 *  - the keys are row offsets, and limit/offset/prevKey/nextKey/itemsBefore/itemsAfter are computed the same way
 *    (placeholders, jumping and the refresh key included);
 *  - a later page is checked against pending table changes afterwards ([Reads.changedSincePageRead]); if the tables
 *    changed, the source is invalidated and the page is not used, so two snapshots are never mixed (the grids key items
 *    by id);
 *  - any committed change to the tables after the first load invalidates the source ([Reads.watch]).
 * Cancellation is passed on, never turned into an error page.
 */
class DirectCountPagingSource<V : Any>(private val reads: Reads<V>) : PagingSource<Int, V>() {

    /** The database side, kept apart so the paging logic is tested on its own and the SQL against SQLite. */
    interface Reads<V : Any> {
        /** Runs [block] inside one read transaction. */
        suspend fun <R> readTransaction(block: suspend () -> R): R

        /** How many rows the search matches (the same WHERE as [page]). */
        suspend fun count(): Int

        /** [limit] rows of the sorted search starting at [offset]. */
        suspend fun page(limit: Int, offset: Int): List<V>

        /** Calls [onChange] on every committed change of the searched tables until the returned stop is called. */
        fun watch(onChange: () -> Unit): () -> Unit

        /** Whether the searched tables changed and the change has not been reported yet (Room's tracker refresh). */
        suspend fun changedSincePageRead(): Boolean
    }

    private val itemCount = AtomicInteger(INITIAL_ITEM_COUNT)
    private val refreshComplete = AtomicBoolean(false)

    init {
        val stop = reads.watch { if (refreshComplete.get()) invalidate() }
        registerInvalidatedCallback(stop)
    }

    /** The count of the first load (for tests and diagnostics); -1 before it. */
    val loadedItemCount: Int get() = itemCount.get()

    override val jumpingSupported: Boolean get() = true

    override fun getRefreshKey(state: PagingState<Int, V>): Int? =
        state.anchorPosition?.let { maxOf(0, it - state.config.initialLoadSize / 2) }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, V> {
        val tempCount = itemCount.get()
        return try {
            if (tempCount == INITIAL_ITEM_COUNT) {
                reads.readTransaction {
                    val count = reads.count()
                    itemCount.set(count)
                    pageAt(params, count)
                }.also { refreshComplete.compareAndSet(false, true) }
            } else {
                val page = pageAt(params, tempCount)
                if (reads.changedSincePageRead()) invalidate()
                if (invalid) LoadResult.Invalid() else page
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadResult.Error(e)
        }
    }

    private suspend fun pageAt(params: LoadParams<Int>, count: Int): LoadResult<Int, V> {
        val key = params.key ?: 0
        val limit = limitFor(params, key)
        val offset = offsetFor(params, key, count)
        val data = reads.page(limit, offset)
        val nextPosToLoad = offset + data.size
        val nextKey = if (data.isEmpty() || data.size < limit || nextPosToLoad >= count) null else nextPosToLoad
        val prevKey = if (offset <= 0 || data.isEmpty()) null else offset
        return LoadResult.Page(
            data = data,
            prevKey = prevKey,
            nextKey = nextKey,
            itemsBefore = offset,
            itemsAfter = maxOf(0, count - nextPosToLoad),
        )
    }

    internal companion object {
        const val INITIAL_ITEM_COUNT = -1

        fun limitFor(params: LoadParams<Int>, key: Int): Int = when (params) {
            is LoadParams.Prepend -> if (key < params.loadSize) key else params.loadSize
            else -> params.loadSize
        }

        fun offsetFor(params: LoadParams<Int>, key: Int, count: Int): Int = when (params) {
            is LoadParams.Prepend -> if (key < params.loadSize) 0 else key - params.loadSize
            is LoadParams.Append -> key
            is LoadParams.Refresh -> if (key >= count - params.loadSize) maxOf(0, count - params.loadSize) else key
        }
    }
}
