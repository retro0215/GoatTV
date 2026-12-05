package tv.own.owntv.core.sync

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.database.WalGuard
import tv.own.owntv.core.database.dao.SortOrderMove
import tv.own.owntv.core.database.entity.ContentHashProjection
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.computeContentHash
import tv.own.owntv.core.database.recovery.RecoveryFixture
import java.sql.Connection

/**
 * Phase 10O: the REAL [SyncSupport.upsertStable] and [PositionPlanner] against the real schema-39 `movies` table on
 * SQLite (13 indexes, the FTS4 table and Room's content-sync triggers, which re-index a title on every UPDATE of its
 * row). Synthetic catalogues only. A JDBC adapter stands in for Room's DAO and counts what it writes.
 */
class CatalogPositionsSqliteTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var c: Connection

    private var contentWrites = 0
    private var positionWrites = 0
    private var inserts = 0

    @Before fun setUp() {
        c = RecoveryFixture.connect(tmp.newFile("owntv.db"))
        c.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
        RecoveryFixture.createSchema(c)
    }

    @After fun tearDown() = c.close()

    private inline fun <T> tx(block: () -> T): T {
        c.autoCommit = false
        try { return block().also { c.commit() } } catch (e: Throwable) { c.rollback(); throw e } finally { c.autoCommit = true }
    }

    private val adapter = ContentAdapter<MovieEntity>(
        remoteIdOf = { it.remoteId },
        hashOf = { it.computeContentHash() },
        sortOrderOf = { it.sortOrder },
        copyWith = { row, id, hash -> if (id != null) row.copy(id = id, contentHash = hash) else row.copy(contentHash = hash) },
        updateAll = { rows ->
            tx {
                c.prepareStatement("UPDATE movies SET name = ?, plot = ?, categoryId = ?, sortOrder = ?, contentHash = ? WHERE id = ?").use { st ->
                    rows.forEach { r -> st.setString(1, r.name); st.setString(2, r.plot); st.setLong(3, r.categoryId!!); st.setInt(4, r.sortOrder); st.setInt(5, r.contentHash); st.setLong(6, r.id); st.addBatch() }
                    st.executeBatch()
                }
            }
            contentWrites += rows.size
        },
        insertAll = { rows ->
            tx {
                c.prepareStatement("INSERT INTO movies (sourceId, categoryId, name, plot, streamUrl, remoteId, sortOrder, contentHash) VALUES (?, ?, ?, ?, ?, ?, ?, ?)").use { st ->
                    rows.forEach { r -> st.setLong(1, r.sourceId); st.setLong(2, r.categoryId!!); st.setString(3, r.name); st.setString(4, r.plot); st.setString(5, r.streamUrl); st.setString(6, r.remoteId); st.setInt(7, r.sortOrder); st.setInt(8, r.contentHash); st.addBatch() }
                    st.executeBatch()
                }
            }
            inserts += rows.size
        },
        updateSortOrders = { moves ->
            tx {
                c.prepareStatement("UPDATE movies SET sortOrder = ? WHERE id = ?").use { st ->
                    moves.forEach { m -> st.setInt(1, m.sortOrder); st.setLong(2, m.id); st.addBatch() }
                    st.executeBatch()
                }
            }
            positionWrites += moves.size
        },
        remoteIdsForSource = { error("not used") },
        deleteByRemoteIds = { src, ids ->
            c.prepareStatement("DELETE FROM movies WHERE sourceId = ? AND remoteId IN (${ids.joinToString(",") { "?" }})").use { st ->
                st.setLong(1, src); ids.forEachIndexed { i, id -> st.setString(i + 2, id) }; st.executeUpdate()
            }
        },
        loadHashes = { src -> projections("SELECT remoteId, id, contentHash, sortOrder FROM movies WHERE sourceId = $src AND remoteId IS NOT NULL") },
        withSortOrder = { row, order -> row.copy(sortOrder = order) },
        storedForRemoteIds = { src, ids -> projections("SELECT remoteId, id, contentHash, sortOrder FROM movies WHERE sourceId = $src AND remoteId IN (${ids.joinToString(",") { "'$it'" }})") },
    )

    private fun projections(sql: String) = c.createStatement().use { st ->
        st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(ContentHashProjection(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getInt(4))) } }
    }

    private fun movie(source: Long, key: String, index: Int, plot: String = "p") =
        MovieEntity(sourceId = source, categoryId = 1L + (key.hashCode() and 3), name = "Title $key", plot = plot, streamUrl = "http://vod.invalid/$key", remoteId = key, sortOrder = index)

    /** One re-sync of [keys] (provider order) for [source], the way an Xtream phase runs it; [guard] protects the position pass. */
    private fun sync(source: Long, keys: List<String>, plots: Map<String, String> = emptyMap(), planned: Boolean = true, guard: WalGuard? = null): PositionPlanner.Result? = runBlocking {
        val rows = keys.mapIndexed { i, k -> movie(source, k, i, plots[k] ?: "p") }
        val stored = adapter.loadHashes(source).associateBy({ it.remoteId }, { StoredRow(it.id, it.contentHash, it.sortOrder) })
        if (stored.isEmpty()) { // first import: written as the insertFresh path does
            rows.chunked(5_000).forEach { adapter.insertAll(it.map { r -> r.copy(contentHash = r.computeContentHash()) }) }
            return@runBlocking null
        }
        val planner = if (planned) PositionPlanner("MOVIES") else null
        rows.chunked(5_000).forEach { SyncSupport.upsertStable(it, stored, adapter, planner) }
        val gone = stored.keys - keys.toSet()
        gone.chunked(500).forEach { adapter.deleteByRemoteIds(source, it) }
        planner?.apply(
            idsFor = { ids -> adapter.storedForRemoteIds!!(source, ids).associate { it.remoteId to it.id } },
            write = { adapter.updateSortOrders!!(it) },
            guard = guard,
        )
    }

    private fun order(source: Long, where: String = "1", limit: String = "") =
        c.createStatement().use { st -> st.executeQuery("SELECT remoteId FROM movies WHERE sourceId = $source AND $where ORDER BY sortOrder ASC, name ASC $limit").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }

    private fun ids(source: Long) = c.createStatement().use { st -> st.executeQuery("SELECT remoteId, id FROM movies WHERE sourceId = $source").use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) } } }

    private fun reset() { contentWrites = 0; positionWrites = 0; inserts = 0 }

    private val catalogue = (0 until 12_000).map { "m$it" }

    /** A catalogue whose positions a completed spacing pass already wrote (1,024 apart). */
    private fun establishSpaced() {
        sync(1, catalogue)
        c.createStatement().use { it.executeUpdate("UPDATE movies SET sortOrder = sortOrder * 1024 WHERE sourceId = 1") }
        reset()
    }

    @Test fun `repeated identical syncs write nothing`() {
        sync(1, catalogue)
        reset()
        sync(1, catalogue)
        assertEquals(0, contentWrites + positionWrites + inserts)
        assertEquals(catalogue, order(1))
    }

    @Test fun `removals near the start move no other title`() {
        establishSpaced()
        val list = order(1).toMutableList().also { l -> listOf(5, 40, 41, 900).sortedDescending().forEach { l.removeAt(it) } }
        sync(1, list)
        assertEquals(0, positionWrites)
        assertEquals(list, order(1))
    }

    @Test fun `insertions near the start write only the new titles`() {
        establishSpaced()
        val list = order(1).toMutableList().also { l -> repeat(8) { l.add(20 + it, "new$it") } }
        sync(1, list)
        assertEquals(8, inserts)
        assertEquals("only the new rows get their final position", 8, positionWrites)
        assertEquals(list, order(1))
    }

    @Test fun `provider reordering follows the provider with few writes and the same ids`() {
        establishSpaced()
        val before = ids(1)
        val rnd = java.util.Random(4)
        val list = order(1).toMutableList().also { l -> repeat(25) { val x = l.removeAt(rnd.nextInt(l.size)); l.add(rnd.nextInt(l.size), x) } }
        sync(1, list)
        assertEquals(list, order(1))
        assertTrue("about the moved titles: $positionWrites", positionWrites in 1..25)
        assertEquals("favorites, progress and history keep pointing at the same rows", before, ids(1))
    }

    @Test fun `a genuine metadata change is written and keeps its position`() {
        establishSpaced()
        val list = order(1)
        sync(1, list, plots = mapOf(list[100] to "new plot", list[7_000] to "new plot"))
        assertEquals(2, contentWrites)
        assertEquals(0, positionWrites)
        assertEquals(list, order(1))
        assertEquals(2L, c.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM movies WHERE plot = 'new plot'").use { rs -> rs.next(); rs.getLong(1) } })
    }

    @Test fun `pages and category folders keep the provider order`() {
        establishSpaced()
        val list = order(1).toMutableList().also { l -> l.removeAt(3); repeat(5) { l.add(600, "p$it") }; l.add(0, l.removeAt(9_000)) }
        sync(1, list)
        assertEquals(list.subList(500, 550), order(1, limit = "LIMIT 50 OFFSET 500"))
        val cat = c.createStatement().use { st -> st.executeQuery("SELECT remoteId, categoryId FROM movies WHERE sourceId = 1").use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) } } }
        assertEquals(list.filter { cat[it] == 2L }, order(1, "categoryId = 2"))
    }

    @Test fun `another playlist is never touched`() {
        sync(2, (0 until 500).map { "other$it" })
        val other = ids(2) to order(2)
        establishSpaced()
        sync(1, order(1).toMutableList().also { it.removeAt(0); it.add(50, "n") })
        assertEquals(other, ids(2) to order(2))
    }

    @Test fun `the search index still finds every title after position passes`() {
        establishSpaced()
        sync(1, order(1).toMutableList().also { it.add(0, it.removeAt(5_000)) })
        val hits = c.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM movies_fts WHERE movies_fts MATCH 'Title'").use { rs -> rs.next(); rs.getLong(1) } }
        assertEquals(order(1).size.toLong(), hits)
    }

    @Test fun `the first re-sync renumbers once, and the next one writes only what changed`() {
        sync(1, catalogue)
        reset()
        val first = catalogue.toMutableList().also { l -> listOf(5, 6, 700).sortedDescending().forEach { l.removeAt(it) }; repeat(4) { l.add(3_000, "a$it") } }
        val r1 = sync(1, first)!!
        assertTrue(r1.renumbered)
        assertEquals(first, order(1))
        reset()
        val second = first.toMutableList().also { l -> listOf(5, 6, 700).sortedDescending().forEach { l.removeAt(it) }; repeat(4) { l.add(3_000, "b$it") } }
        val r2 = sync(1, second)!!
        assertFalse(r2.renumbered)
        assertEquals(4, positionWrites)
        assertEquals(second, order(1))
    }

    @Test fun `a first renumber stopped by storage leaves a valid order, and the next sync finishes it without starting over`() {
        sync(1, catalogue)
        // The onn's shape on dense values: needs the spacing pass (12,004 rows, three transactions).
        val first = catalogue.toMutableList().also { l -> listOf(5, 6, 700).sortedDescending().forEach { l.removeAt(it) }; repeat(4) { l.add(3_000, "a$it") } }
        var free = Long.MAX_VALUE
        val guard = WalGuard(object : WalGuard.Wal {
            override fun checkpointPassive(): WalGuard.Checkpoint? = null
            override fun pageSize(): Long = 4096
            override fun freeBytes(): Long = free
        })
        val before = positionWrites
        val wrote = { free = 10L * 1024 * 1024 } // the volume fills during the first position transaction
        val r1 = runBlocking {
            val stored = adapter.loadHashes(1).associateBy({ it.remoteId }, { StoredRow(it.id, it.contentHash, it.sortOrder) })
            val planner = PositionPlanner("MOVIES")
            first.mapIndexed { i, k -> movie(1, k, i) }.chunked(5_000).forEach { SyncSupport.upsertStable(it, stored, adapter, planner) }
            adapter.deleteByRemoteIds(1, (stored.keys - first.toSet()).toList())
            planner.apply(idsFor = { ids -> adapter.storedForRemoteIds!!(1, ids).associate { it.remoteId to it.id } }, write = { adapter.updateSortOrders!!(it); wrote() }, guard = guard)
        }
        assertFalse(r1.complete)
        assertTrue(r1.renumbered)
        assertEquals(5_000, positionWrites - before)
        // The stored order is still the provider's, except the new titles, which wait next to their predecessor.
        val isNew = { k: String -> k.startsWith("a") }
        assertEquals(first.filterNot(isNew), order(1).filterNot(isNew))
        free = Long.MAX_VALUE
        reset()
        // Meanwhile the provider changed again near the top: the spaced tail must still be kept.
        val second = first.toMutableList().also { it.removeAt(1); it.add(2, "b") }
        val r2 = sync(1, second)!!
        assertTrue("the 5,000 rows already spaced are kept: ${r2.kept}", r2.kept >= 5_000)
        assertTrue("only the unfinished part, not all 12,002: $positionWrites", positionWrites in 1..7_010)
        assertEquals(second, order(1))
        reset()
        assertEquals("and then it is stable", 0, sync(1, second)!!.written)
    }

    @Test fun `before the position pass a new title waits next to its predecessor`() = runBlocking {
        establishSpaced()
        val list = order(1).toMutableList().also { it.add(300, "fresh") }
        val stored = adapter.loadHashes(1).associateBy({ it.remoteId }, { StoredRow(it.id, it.contentHash, it.sortOrder) })
        val planner = PositionPlanner("MOVIES")
        list.mapIndexed { i, k -> movie(1, k, i) }.chunked(5_000).forEach { SyncSupport.upsertStable(it, stored, adapter, planner) }
        val pos = { k: String -> c.createStatement().use { st -> st.executeQuery("SELECT sortOrder FROM movies WHERE remoteId = '$k'").use { rs -> rs.next(); rs.getInt(1) } } }
        assertEquals("not at its raw provider index (300), which would sort it near the top", pos(list[299]), pos("fresh"))
    }

    @Test fun `the per-chunk path is still available when no planner is given`() {
        sync(1, catalogue)
        reset()
        sync(1, catalogue.drop(1), planned = false)
        assertEquals("the old behaviour: every later title moves", 11_999, positionWrites)
    }
}
