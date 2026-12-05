package tv.own.owntv.core.database

import android.annotation.SuppressLint
import androidx.paging.PagingSource
import androidx.room.RoomDatabase
import androidx.room.Transactor
import androidx.room.useReaderConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity

/**
 * PERF-012: the Movies and Series "All" folder searches, paged with [DirectCountPagingSource] (the same rows, order and
 * paging as Room's generated source; only the count query is the cheap direct one).
 *
 * The view models fall back to the DAO's Room source when this is absent (unit tests that build them by hand).
 */
class CatalogSearchPaging(private val db: OwnTVDatabase) {

    fun movies(query: String, sourceIds: List<Long>, dateAdded: Boolean): PagingSource<Int, MovieEntity> {
        val dao = db.movieDao()
        return DirectCountPagingSource(
            RoomReads(db, "movies", count = { dao.searchAllCount(query, sourceIds) }) { limit, offset ->
                if (dateAdded) dao.searchAllDateAddedPage(query, sourceIds, limit, offset)
                else dao.searchAllPage(query, sourceIds, limit, offset)
            },
        )
    }

    fun series(query: String, sourceIds: List<Long>, dateAdded: Boolean): PagingSource<Int, SeriesEntity> {
        val dao = db.seriesDao()
        return DirectCountPagingSource(
            RoomReads(db, "series", count = { dao.searchAllCount(query, sourceIds) }) { limit, offset ->
                if (dateAdded) dao.searchAllDateAddedPage(query, sourceIds, limit, offset)
                else dao.searchAllPage(query, sourceIds, limit, offset)
            },
        )
    }

    /**
     * Room's mechanisms, as its LimitOffsetPagingSource uses them: a reader connection in a DEFERRED transaction for
     * the first load (the DAO calls inside reuse that connection), the tracker's flow for later changes, and the
     * tracker's refresh after a later page.
     */
    private class RoomReads<V : Any>(
        private val db: RoomDatabase,
        private val table: String,
        private val count: suspend () -> Int,
        private val page: suspend (Int, Int) -> List<V>,
    ) : DirectCountPagingSource.Reads<V> {

        override suspend fun <R> readTransaction(block: suspend () -> R): R =
            db.useReaderConnection { connection ->
                connection.withTransaction(Transactor.SQLiteTransactionType.DEFERRED) { block() }
            }

        override suspend fun count(): Int = count.invoke()

        override suspend fun page(limit: Int, offset: Int): List<V> = page.invoke(limit, offset)

        override fun watch(onChange: () -> Unit): () -> Unit {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope.launch {
                db.invalidationTracker.createFlow(table, emitInitialState = false).collect { onChange() }
            }
            return { scope.cancel() }
        }

        // The same check Room's own paging source runs after every later page (room-paging 2.8.4,
        // CommonLimitOffsetImpl.nonInitialLoad). Room marks it for its own library group, and no public call reports
        // a committed change synchronously; without it a page read just after a sync commit could mix two snapshots.
        @SuppressLint("RestrictedApi")
        override suspend fun changedSincePageRead(): Boolean = db.invalidationTracker.refresh(table)
    }
}
