package tv.own.owntv.core.database

import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import tv.own.owntv.core.database.dao.CatalogSearchSql
import tv.own.owntv.core.database.recovery.RecoveryFixture
import java.sql.Connection
import java.sql.DriverManager

/**
 * PERF-012: the "All" folder searches with a direct count return exactly what Room's paging returned. BEHAVIOURAL, on
 * SQLite with the real schema 39 (every index and FTS table) and a synthetic library of 170,000 movies and 40,000
 * series in five languages, three playlists with interleaved ids, and repeated titles.
 *
 * Both sides run through the same paging logic ([DirectCountPagingSource], which follows Room's LimitOffsetPagingSource):
 * the ORIGINAL side counts with Room's wrapper `SELECT COUNT(*) FROM ( <query> )` and pages with Room's literal
 * `SELECT * FROM ( <query> ) LIMIT n OFFSET m`; the NEW side uses the DAO's direct count and bound page query, from the
 * very same SQL constants the DAO annotations use. Counts, rows, order (ties included), page boundaries and the
 * placeholders' itemsBefore/itemsAfter must match. One test prints timings and query plans (desktop SQLite; not a TV).
 */
class CatalogSearchEquivalenceTest {

    data class Row(val id: Long, val categoryId: Long?, val name: String)

    private enum class Kind(val table: String, val all: String, val allDateAdded: String, val count: String) {
        MOVIES("movies", CatalogSearchSql.MOVIES_ALL, CatalogSearchSql.MOVIES_ALL_DATE_ADDED, CatalogSearchSql.MOVIES_ALL_COUNT),
        SERIES("series", CatalogSearchSql.SERIES_ALL, CatalogSearchSql.SERIES_ALL_DATE_ADDED, CatalogSearchSql.SERIES_ALL_COUNT),
    }

    /** Executes the DAO's named-parameter SQL as Room binds it (`:sourceIds` expanded, then `:query`, `:limit`, `:offset`). */
    private class Jdbc(private val c: Connection) {
        var queries = 0

        fun rows(sql: String, query: String, ids: List<Long>, limit: Int? = null, offset: Int? = null): List<Row> =
            run(sql, query, ids, limit, offset) { rs -> buildList { while (rs.next()) add(Row(rs.getLong("id"), rs.getLong("categoryId").takeIf { !rs.wasNull() }, rs.getString("name"))) } }

        fun int(sql: String, query: String, ids: List<Long>): Int = run(sql, query, ids, null, null) { rs -> rs.next(); rs.getInt(1) }

        private fun <T> run(sql: String, query: String, ids: List<Long>, limit: Int?, offset: Int?, read: (java.sql.ResultSet) -> T): T {
            queries++
            val expanded = sql.replace("(:sourceIds)", ids.joinToString(",", "(", ")") { "?" })
                .replace(":query", "?").replace(":limit", "?").replace(":offset", "?")
            return c.prepareStatement(expanded).use { st ->
                var i = 1
                ids.forEach { st.setLong(i++, it) }
                st.setString(i++, query)
                if (limit != null) st.setInt(i++, limit)
                if (offset != null) st.setInt(i, offset)
                st.executeQuery().use(read)
            }
        }
    }

    private class Reads(
        val count: () -> Int,
        val page: (Int, Int) -> List<Row>,
    ) : DirectCountPagingSource.Reads<Row> {
        override suspend fun <R> readTransaction(block: suspend () -> R): R = block()
        override suspend fun count(): Int = count.invoke()
        override suspend fun page(limit: Int, offset: Int): List<Row> = page.invoke(limit, offset)
        override fun watch(onChange: () -> Unit): () -> Unit = {}
        override suspend fun changedSincePageRead(): Boolean = false
    }

    private fun original(kind: Kind, dateAdded: Boolean, q: String, ids: List<Long>): DirectCountPagingSource<Row> {
        val sql = if (dateAdded) kind.allDateAdded else kind.all
        return DirectCountPagingSource(Reads(
            count = { db.int("SELECT COUNT(*) FROM ( $sql )", q, ids) }, // androidx.room.paging.util.queryItemCount
            page = { limit, offset -> db.rows("SELECT * FROM ( $sql ) LIMIT $limit OFFSET $offset", q, ids) }, // queryDatabase
        ))
    }

    private fun direct(kind: Kind, dateAdded: Boolean, q: String, ids: List<Long>): DirectCountPagingSource<Row> {
        val sql = if (dateAdded) kind.allDateAdded else kind.all
        return DirectCountPagingSource(Reads(
            count = { db.int(kind.count, q, ids) },
            page = { limit, offset -> db.rows(CatalogSearchSql.PAGE_PREFIX + sql + CatalogSearchSql.PAGE_SUFFIX, q, ids, limit, offset) },
        ))
    }

    private data class Walk(val pages: List<LoadResult.Page<Int, Row>>) {
        val ids get() = pages.flatMap { p -> p.data.map { it.id } }
    }

    /** What a grid does: the first load (90), then appends of 60 while scrolling, up to [maxRows]. */
    private fun walk(src: DirectCountPagingSource<Row>, maxRows: Int, refreshKey: Int? = null): Walk = runBlocking {
        val pages = ArrayList<LoadResult.Page<Int, Row>>()
        var r = src.load(LoadParams.Refresh(refreshKey, 90, true)) as LoadResult.Page
        pages += r
        var rows = r.data.size
        while (r.nextKey != null && rows < maxRows) {
            r = src.load(LoadParams.Append(r.nextKey!!, 60, true)) as LoadResult.Page
            pages += r
            rows += r.data.size
        }
        if (refreshKey != null && pages.first().prevKey != null) {
            pages.add(0, src.load(LoadParams.Prepend(pages.first().prevKey!!, 60, true)) as LoadResult.Page)
        }
        Walk(pages)
    }

    private fun assertSame(label: String, kind: Kind, dateAdded: Boolean, q: String, ids: List<Long>, maxRows: Int = 6_000, refreshKey: Int? = null) {
        val a = walk(original(kind, dateAdded, q, ids), maxRows, refreshKey)
        val b = walk(direct(kind, dateAdded, q, ids), maxRows, refreshKey)
        assertEquals("$label rows and order", a.ids, b.ids)
        assertEquals("$label page boundaries", a.pages.map { Triple(it.prevKey, it.nextKey, it.data.size) }, b.pages.map { Triple(it.prevKey, it.nextKey, it.data.size) })
        assertEquals("$label placeholders", a.pages.map { it.itemsBefore to it.itemsAfter }, b.pages.map { it.itemsBefore to it.itemsAfter })
    }

    private val terms = listOf(
        "a", "x", "ma", "man", "the", "love", "ring", "Batman", "Begins", "BEGINS", "lord of the", "The Lord of the Rings",
        "zqx", "ringsx", "é", "café", "CAFÉ", "Брат", "брат", "رجل", "%", "_", "4K", "2019",
    )

    @Test fun `counts are identical for every term, both sort orders, every playlist combination`() {
        for (kind in Kind.values()) for (ids in listOf(listOf(1L), listOf(2L, 3L), listOf(1L, 2L, 3L), listOf(-1L))) for (q in terms) {
            val roomCount = db.int("SELECT COUNT(*) FROM ( ${kind.all} )", q, ids)
            assertEquals("$kind $ids '$q'", roomCount, db.int(kind.count, q, ids))
            assertEquals(roomCount, db.int("SELECT COUNT(*) FROM ( ${kind.allDateAdded} )", q, ids))
        }
    }

    @Test fun `substring matching is kept - man finds Batman and Woman, ring finds The Lord of the Rings`() {
        val man = walk(direct(Kind.MOVIES, false, "man", ALL), 100_000).pages.flatMap { it.data }.map { it.name }
        assertTrue(man.any { it.contains("Batman") })
        assertTrue(man.any { it.contains("Woman") })
        val ring = walk(direct(Kind.MOVIES, false, "ring", ALL), 100_000).pages.flatMap { it.data }.map { it.name }
        assertTrue(ring.any { it.contains("The Lord of the Rings") })
        assertTrue("ASCII case folding as before", walk(direct(Kind.MOVIES, false, "BATMAN", ALL), 100).ids.isNotEmpty())
        assertTrue(db.int(Kind.MOVIES.count, "Брат", ALL) > 0)
        assertEquals("non-ASCII case is not folded (as before, SQLite's ASCII LIKE)", 0, db.int(Kind.MOVIES.count, "брат", ALL))
    }

    @Test fun `rows, order, ties and page boundaries are identical - movies by name`() {
        for (q in terms) assertSame("movies/name '$q'", Kind.MOVIES, false, q, ALL)
    }

    @Test fun `rows, order and boundaries are identical - movies by date added, one playlist, series both orders`() {
        for (q in terms) {
            assertSame("movies/date '$q'", Kind.MOVIES, true, q, ALL, maxRows = 2_000)
            assertSame("movies/name p1 '$q'", Kind.MOVIES, false, q, listOf(1L), maxRows = 2_000)
            assertSame("series/name '$q'", Kind.SERIES, false, q, ALL)
            assertSame("series/date '$q'", Kind.SERIES, true, q, ALL, maxRows = 2_000)
        }
    }

    @Test fun `a refresh in the middle and near the end (scroll position restore) lands on the same rows`() {
        for (q in listOf("a", "the", "man", "é")) {
            val n = db.int(Kind.MOVIES.count, q, ALL)
            for (key in listOf(n / 2, n - 30, n + 500)) assertSame("movies refresh@$key '$q'", Kind.MOVIES, false, q, ALL, maxRows = 300, refreshKey = key)
        }
    }

    @Test fun `hidden categories and Kids rules (applied after the source) keep exactly the same titles`() {
        // The grids filter the PagingData by the profile's hidden / adult categories; identical source rows give
        // identical filtered rows.
        for (q in listOf("a", "man", "love")) {
            val a = walk(original(Kind.MOVIES, false, q, ALL), 6_000).pages.flatMap { it.data }.filter { it.categoryId !in HIDDEN }
            val b = walk(direct(Kind.MOVIES, false, q, ALL), 6_000).pages.flatMap { it.data }.filter { it.categoryId !in HIDDEN }
            assertEquals(a, b)
            assertTrue(a.none { it.categoryId in HIDDEN })
        }
    }

    @Test fun `deleted, renamed and added titles - still identical afterwards`() {
        db.queries = 0
        conn.createStatement().use { st ->
            st.executeUpdate("DELETE FROM movies WHERE id % 97 = 0")
            st.executeUpdate("UPDATE movies SET name = 'Batman ' || name WHERE id % 89 = 0")
            st.executeUpdate("INSERT INTO movies (sourceId, categoryId, name, streamUrl, addedAt, sortOrder) SELECT 2, categoryId, name || ' Ring', 'http://s.example.invalid/n', addedAt + 1, sortOrder FROM movies WHERE id % 83 = 0")
        }
        try {
            for (q in listOf("man", "Batman", "ring", "a", "zqx")) {
                assertEquals(db.int("SELECT COUNT(*) FROM ( ${Kind.MOVIES.all} )", q, ALL), db.int(Kind.MOVIES.count, q, ALL))
                assertSame("after changes '$q'", Kind.MOVIES, false, q, ALL, maxRows = 2_000)
            }
        } finally {
            rebuild()
        }
    }

    @Test fun `measurement - count and first page, before and after, with query plans`() {
        fun median(block: () -> Unit): Double {
            val ms = (1..5).map { val t = System.nanoTime(); block(); (System.nanoTime() - t) / 1e6 }.sorted()
            return ms[2]
        }
        fun plan(sql: String, q: String, limit: Int? = null): String = conn.prepareStatement(
            "EXPLAIN QUERY PLAN " + sql.replace("(:sourceIds)", "(?,?,?)").replace(":query", "?").replace(":limit", "?").replace(":offset", "?"),
        ).use { st ->
            listOf(1L, 2L, 3L).forEachIndexed { i, v -> st.setLong(i + 1, v) }
            st.setString(4, q)
            if (limit != null) { st.setInt(5, limit); st.setInt(6, 0) }
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString("detail")) }.joinToString(" | ") }
        }
        val out = StringBuilder("PERF-012 MEASURE movies=$MOVIES series=$SERIES (median of 5, ms, desktop SQLite ${conn.metaData.databaseProductVersion})\n")
        for (q in listOf("a", "ma", "man", "the", "love", "zqx", "Begins", "é", "café", "Брат")) {
            val matches = db.int(Kind.MOVIES.count, q, ALL)
            val countBefore = median { db.int("SELECT COUNT(*) FROM ( ${Kind.MOVIES.all} )", q, ALL) }
            val countAfter = median { db.int(Kind.MOVIES.count, q, ALL) }
            val pageBefore = median { db.rows("SELECT * FROM ( ${Kind.MOVIES.all} ) LIMIT 90 OFFSET 0", q, ALL) }
            val pageAfter = median { db.rows(CatalogSearchSql.PAGE_PREFIX + Kind.MOVIES.all + CatalogSearchSql.PAGE_SUFFIX, q, ALL, 90, 0) }
            val dateBefore = median { db.int("SELECT COUNT(*) FROM ( ${Kind.MOVIES.allDateAdded} )", q, ALL) }
            out.append("  '$q' matches=$matches count ${"%.1f".format(countBefore)} -> ${"%.1f".format(countAfter)} | " +
                "dateAdded count ${"%.1f".format(dateBefore)} -> ${"%.1f".format(countAfter)} | first page ${"%.1f".format(pageBefore)} -> ${"%.1f".format(pageAfter)}\n")
        }
        val s1 = db.int("SELECT COUNT(*) FROM ( ${Kind.SERIES.all} )", "the", ALL)
        out.append("  series 'the' matches=$s1 count ${"%.1f".format(median { db.int("SELECT COUNT(*) FROM ( ${Kind.SERIES.all} )", "the", ALL) })} -> ${"%.1f".format(median { db.int(Kind.SERIES.count, "the", ALL) })}\n")
        out.append("  plan count before: ${plan("SELECT COUNT(*) FROM ( ${Kind.MOVIES.all} )", "man")}\n")
        out.append("  plan count after:  ${plan(Kind.MOVIES.count, "man")}\n")
        out.append("  plan page before:  ${plan("SELECT * FROM ( ${Kind.MOVIES.all} ) LIMIT 90 OFFSET 0", "man")}\n")
        out.append("  plan page after:   ${plan(CatalogSearchSql.PAGE_PREFIX + Kind.MOVIES.all + CatalogSearchSql.PAGE_SUFFIX, "man", 90)}\n")
        db.queries = 0
        walk(direct(Kind.MOVIES, false, "man", ALL), 90)
        val perKeystroke = db.queries
        db.queries = 0
        walk(original(Kind.MOVIES, false, "man", ALL), 90)
        out.append("  queries per settled keystroke: before ${db.queries}, after $perKeystroke (count + first page)\n")
        println(out)
        assertEquals(2, perKeystroke)
        assertTrue(plan(Kind.MOVIES.count, "man").contains("COVERING INDEX"))
    }

    companion object {
        const val MOVIES = 170_000
        const val SERIES = 40_000
        val ALL = listOf(1L, 2L, 3L)
        val HIDDEN = setOf(7L, 13L, 42L, 101L) // e.g. a Kids profile's adult categories plus the user's hidden ones

        private lateinit var conn: Connection
        private lateinit var db: Jdbc

        private val words = listOf(
            "Batman", "Begins", "The", "Lord", "of", "the", "Rings", "Woman", "Man", "Spider-Man", "Love", "Story", "Night",
            "City", "Dark", "Return", "Ring", "Mission", "Journey", "Ocean", "Fire", "Ice", "King", "Queen", "Last", "First",
            "café", "Café", "noche", "amor", "été", "Été", "Élan", "garçon", "Брат", "Война", "мир", "رجل", "حب", "مدينة",
            "Zone", "Alpha", "Beta", "Gamma", "Echo", "Delta",
        )
        private val prefixes = listOf("", "", "", "EN | ", "AR | ", "FR | ", "ES | ", "RU | ")
        private val suffixes = listOf("", "", " 4K", " (2019)", " (2021)", " HD", " [Multi]")

        @JvmStatic @BeforeClass fun build() {
            conn = DriverManager.getConnection("jdbc:sqlite::memory:")
            RecoveryFixture.createSchema(conn)
            db = Jdbc(conn)
            rebuild()
        }

        /** Deterministic library: interleaved ids across three playlists, about 15% repeated titles. */
        fun rebuild() {
            val rnd = java.util.Random(1234)
            conn.autoCommit = false
            conn.createStatement().use { st ->
                st.executeUpdate("DELETE FROM movies"); st.executeUpdate("DELETE FROM series")
                st.executeUpdate("DELETE FROM categories"); st.executeUpdate("DELETE FROM sources")
                for (s in 1..3) st.executeUpdate("INSERT INTO sources (id, name, type, url, syncLive, syncMovies, syncSeries, hlsSupported, preferHls, livePrerollSecs, maxConnections, createdAt) VALUES ($s, 'P$s', 'XTREAM', 'http://p$s.example.invalid', 1, 1, 1, 0, 0, 0, 1, 0)")
                for (c in 1..300) st.executeUpdate("INSERT INTO categories (id, sourceId, mediaType, name, sortOrder) VALUES ($c, ${1 + c % 3}, 'MOVIE', 'Cat $c', $c)")
            }
            fun title(): String = buildString {
                append(prefixes[rnd.nextInt(prefixes.size)])
                repeat(1 + rnd.nextInt(3)) { if (it > 0) append(' '); append(words[rnd.nextInt(words.size)]) }
                if (rnd.nextInt(40) == 0) append(" The Lord of the Rings")
                append(suffixes[rnd.nextInt(suffixes.size)])
            }
            val names = ArrayList<String>()
            conn.prepareStatement("INSERT INTO movies (id, sourceId, categoryId, name, streamUrl, addedAt, sortOrder) VALUES (?, ?, ?, ?, 'http://s.example.invalid/m', ?, ?)").use { st ->
                for (i in 1..MOVIES) {
                    val name = if (names.isNotEmpty() && rnd.nextInt(100) < 15) names[rnd.nextInt(names.size)] else title().also { if (names.size < 5_000) names += it }
                    st.setLong(1, i.toLong()); st.setLong(2, 1L + rnd.nextInt(3)); st.setLong(3, 1L + rnd.nextInt(300)); st.setString(4, name)
                    st.setLong(5, 1_700_000_000_000L + rnd.nextInt(5_000) * 60_000L); st.setInt(6, rnd.nextInt(1_000))
                    st.addBatch()
                    if (i % 10_000 == 0) st.executeBatch()
                }
                st.executeBatch()
            }
            conn.prepareStatement("INSERT INTO series (id, sourceId, categoryId, name, addedAt, sortOrder) VALUES (?, ?, NULL, ?, ?, ?)").use { st ->
                for (i in 1..SERIES) {
                    st.setLong(1, i.toLong()); st.setLong(2, 1L + rnd.nextInt(3)); st.setString(3, title())
                    st.setLong(4, 1_700_000_000_000L + rnd.nextInt(5_000) * 60_000L); st.setInt(5, rnd.nextInt(1_000))
                    st.addBatch()
                }
                st.executeBatch()
            }
            conn.commit()
            conn.autoCommit = true
            conn.createStatement().use { it.executeUpdate("ANALYZE") } // as BulkInsertHelper does after a sync
        }

        @JvmStatic @AfterClass fun close() = conn.close()
    }
}
