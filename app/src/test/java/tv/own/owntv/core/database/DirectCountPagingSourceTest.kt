package tv.own.owntv.core.database

import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PERF-012: the paging source's lifecycle with a fake database: one snapshot for the first load, changes invalidate it,
 * a page read after a change is never mixed in, cancellation is not an error, Room's key arithmetic. BEHAVIOURAL,
 * plus a source check of the view-model wiring.
 */
class DirectCountPagingSourceTest {

    private class Fake(var rows: List<Int>) : DirectCountPagingSource.Reads<Int> {
        var inTransaction = false
        var countCalls = 0
        var pageCalls = 0
        var pendingChange = false
        var onChange: (() -> Unit)? = null
        var stopped = false
        var countGate: CompletableDeferred<Unit>? = null
        val transactionSeen = mutableListOf<Boolean>()

        override suspend fun <R> readTransaction(block: suspend () -> R): R {
            inTransaction = true
            try { return block() } finally { inTransaction = false }
        }
        override suspend fun count(): Int { countCalls++; transactionSeen += inTransaction; countGate?.await(); return rows.size }
        override suspend fun page(limit: Int, offset: Int): List<Int> { pageCalls++; transactionSeen += inTransaction; return rows.drop(offset).take(limit) }
        override fun watch(onChange: () -> Unit): () -> Unit { this.onChange = onChange; return { stopped = true } }
        override suspend fun changedSincePageRead(): Boolean = pendingChange.also { pendingChange = false }
    }

    private fun refresh(key: Int? = null, size: Int = 90) = LoadParams.Refresh(key, size, true)
    private fun append(key: Int) = LoadParams.Append(key, 60, true)

    @Test fun `first load - count and page in one transaction, Room's page metadata`() = runBlocking {
        val f = Fake((0 until 200).toList())
        val src = DirectCountPagingSource(f)
        val p = src.load(refresh()) as LoadResult.Page
        assertEquals((0 until 90).toList(), p.data)
        assertEquals(listOf(true, true), f.transactionSeen)
        assertNull(p.prevKey); assertEquals(90, p.nextKey); assertEquals(0, p.itemsBefore); assertEquals(110, p.itemsAfter)
        val a = src.load(append(90)) as LoadResult.Page
        assertEquals((90 until 150).toList(), a.data)
        assertEquals("no recount on scroll", 1, f.countCalls)
        val last = src.load(append(180)) as LoadResult.Page
        assertEquals(20, last.data.size); assertNull(last.nextKey); assertEquals(0, last.itemsAfter)
    }

    @Test fun `Room's key arithmetic - refresh near the end, prepend at the start, refresh key from the anchor`() {
        assertEquals(110, DirectCountPagingSource.offsetFor(refresh(150), 150, 200)) // clamped to count - loadSize
        assertEquals(20, DirectCountPagingSource.offsetFor(refresh(20), 20, 200))
        assertEquals(0, DirectCountPagingSource.offsetFor(LoadParams.Prepend(30, 60, true), 30, 200))
        assertEquals(30, DirectCountPagingSource.limitFor(LoadParams.Prepend(30, 60, true), 30))
        assertEquals(40, DirectCountPagingSource.offsetFor(LoadParams.Prepend(100, 60, true), 100, 200))
        assertEquals(60, DirectCountPagingSource.limitFor(append(10), 10))
    }

    @Test fun `a committed change after the first load invalidates the source, and invalidation stops watching`() = runBlocking {
        val f = Fake((0 until 100).toList())
        val src = DirectCountPagingSource(f)
        f.onChange!!.invoke() // before the first load completes: ignored, like Room
        assertFalse(src.invalid)
        src.load(refresh())
        f.onChange!!.invoke()
        assertTrue(src.invalid)
        assertTrue(f.stopped)
    }

    @Test fun `a page read after a change is not used - Invalid, never a mixed snapshot`() = runBlocking {
        val f = Fake((0 until 300).toList())
        val src = DirectCountPagingSource(f)
        src.load(refresh())
        f.rows = (1000 until 1300).toList()
        f.pendingChange = true
        val r = src.load(append(90))
        assertTrue(r is LoadResult.Invalid)
        assertTrue(src.invalid)
    }

    @Test fun `an obsolete search is cancelled, not reported as an error page`() = runBlocking {
        val f = Fake((0 until 100).toList()).apply { countGate = CompletableDeferred() }
        val src = DirectCountPagingSource(f)
        val load = async { src.load(refresh()) }
        yield()
        load.cancel()
        val outcome = runCatching { load.await() }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
        assertEquals(0, f.pageCalls)
    }

    @Test fun `a cancelled database call is passed on, never turned into an error page`() = runBlocking {
        val src = DirectCountPagingSource(object : DirectCountPagingSource.Reads<Int> {
            override suspend fun <R> readTransaction(block: suspend () -> R): R = block()
            override suspend fun count(): Int = throw CancellationException("search replaced by a newer one")
            override suspend fun page(limit: Int, offset: Int): List<Int> = emptyList()
            override fun watch(onChange: () -> Unit): () -> Unit = {}
            override suspend fun changedSincePageRead(): Boolean = false
        })
        val outcome = runCatching { src.load(refresh()) }
        assertTrue("got ${outcome.getOrNull()}", outcome.exceptionOrNull() is CancellationException)
    }

    @Test fun `a database error is an error page (Retry), as with Room`() = runBlocking {
        val src = DirectCountPagingSource(object : DirectCountPagingSource.Reads<Int> {
            override suspend fun <R> readTransaction(block: suspend () -> R): R = block()
            override suspend fun count(): Int = throw IllegalStateException("disk I/O")
            override suspend fun page(limit: Int, offset: Int): List<Int> = emptyList()
            override fun watch(onChange: () -> Unit): () -> Unit = {}
            override suspend fun changedSincePageRead(): Boolean = false
        })
        assertTrue(src.load(refresh()) is LoadResult.Error)
    }

    @Test fun `no matches - one empty page, no further loads`() = runBlocking {
        val p = DirectCountPagingSource(Fake(emptyList())).load(refresh()) as LoadResult.Page
        assertTrue(p.data.isEmpty()); assertNull(p.nextKey); assertNull(p.prevKey)
    }

    /** Source text with all whitespace removed, so line endings and indentation never matter. */
    private fun src(path: String) = (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path"))
        .readText().filterNot(Char::isWhitespace)

    private fun String.has(code: String) = contains(code.filterNot(Char::isWhitespace))

    @Test fun `wiring - Movies and Series All searches use the direct count, still inside the PERF-014 wrapper (source check)`() {
        val movies = src("features/movies/MovieViewModel.kt")
        assertTrue(movies.has("LiveKey.All, LiveKey.Catchup -> catalogOnly(\n                searchPaging?.movies(query, ids, dateAdded)"))
        val series = src("features/series/SeriesViewModel.kt")
        assertTrue(series.has("LiveKey.All, LiveKey.Catchup -> catalogOnly(\n                searchPaging?.series(query, ids, dateAdded)"))
        assertTrue(src("di/DatabaseModule.kt").has("single { tv.own.owntv.core.database.CatalogSearchPaging(get()) }"))
        val paging = src("core/database/CatalogSearchPaging.kt")
        assertTrue(paging.has("connection.withTransaction(Transactor.SQLiteTransactionType.DEFERRED) { block() }"))
        assertTrue(paging.has("db.invalidationTracker.refresh(table)"))
    }
}
