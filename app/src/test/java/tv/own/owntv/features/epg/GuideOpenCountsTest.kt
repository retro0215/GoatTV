package tv.own.owntv.features.epg

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.database.dao.GuideSql
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Phase 10O (B2, B3): the Guide's status line no longer counts the guide keys a second time, and the stored programme
 * count starts with the other reads instead of after the first rows. Same results; the SQL runs on a real SQLite with
 * the DAO's own statements. Synthetic data.
 */
class GuideOpenCountsTest {

    private lateinit var db: Connection

    @Before fun open() {
        db = DriverManager.getConnection("jdbc:sqlite::memory:")
        db.createStatement().use { st ->
            // The columns and index the two statements read (schema 39: epgChannelId TEXT NOT NULL, BINARY collation).
            st.executeUpdate("CREATE TABLE epg_programmes (id INTEGER PRIMARY KEY AUTOINCREMENT, sourceId INTEGER NOT NULL, epgChannelId TEXT NOT NULL, startMs INTEGER NOT NULL)")
            st.executeUpdate("CREATE UNIQUE INDEX index_epg_programmes_natural_key ON epg_programmes (sourceId, epgChannelId, startMs)")
        }
    }

    @After fun close() = db.close()

    private fun dao(): String = (File("src/main/java/tv/own/owntv/core/database/dao/EpgDao.kt").takeIf(File::exists)
        ?: File("app/src/main/java/tv/own/owntv/core/database/dao/EpgDao.kt")).readText()

    /** The DAO's COUNT(DISTINCT …) statement for the status line, as Room compiles it. */
    private fun countSql(): String {
        val text = dao()
        val at = text.indexOf("suspend fun countGuideChannels(")
        return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(text.substring(text.lastIndexOf("@Query(", at), at)).joinToString("") { it.groupValues[1] }
    }

    private fun bind(sql: String, ids: List<Long>) = sql.replace(":sourceIds", ids.joinToString(",").ifEmpty { "NULL" })

    private fun keys(ids: List<Long>): Set<String> = db.createStatement().use { st ->
        st.executeQuery(bind(GuideSql.GUIDE_KEYS, ids)).use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
    }

    private fun count(ids: List<Long>): Int = db.createStatement().use { st -> st.executeQuery(bind(countSql(), ids)).use { it.next(); it.getInt(1) } }

    private fun add(source: Long, key: String, start: Long) = db.prepareStatement("INSERT INTO epg_programmes (sourceId, epgChannelId, startMs) VALUES (?, ?, ?)").use {
        it.setLong(1, source); it.setString(2, key); it.setLong(3, start); it.executeUpdate()
    }

    @Test fun `the held key set's size is exactly the COUNT(DISTINCT) the status line used to run`() {
        val awkward = listOf("", " ", "bbc.uk", "BBC.uk", "bbc.uk ", "ß", "ss", "é", "é", "日本", "🎬", "001", "1", "a'b", "x;y")
        var t = 0L
        for ((i, k) in awkward.withIndex()) for (src in listOf(1L, 2L, 3L)) if ((i + src) % 3 != 0L) repeat(3) { add(src, k, t++) }
        repeat(2_000) { n -> add(1L + n % 4, "ch-${n % 700}", t++) } // shared keys across sources, an unrequested source 4
        for (ids in listOf(emptyList(), listOf(1L), listOf(2L), listOf(1L, 2L), listOf(1L, 2L, 3L), listOf(3L, 4L), listOf(9L), listOf(1L, 1L, 2L))) {
            assertEquals("ids=$ids", count(ids), keys(ids).size)
        }
    }

    @Test fun `the status line uses the held set and runs the count only without one`() = runBlocking {
        var queries = 0
        val counted: suspend () -> Int = { queries++; 41 }
        assertEquals(0, GuideStatsCount.guideChannels(stored = 0, heldKeys = 7, count = counted))
        assertEquals(7, GuideStatsCount.guideChannels(stored = 9, heldKeys = 7, count = counted))
        assertEquals(0, GuideStatsCount.guideChannels(stored = 9, heldKeys = 0, count = counted))
        assertEquals("no query while a set is held", 0, queries)
        assertEquals(41, GuideStatsCount.guideChannels(stored = 9, heldKeys = null, count = counted))
        assertEquals(1, queries)
    }

    @Test fun `load wiring - the stored count starts after the reuse check and is awaited where it was read`() {
        val vm = (File("src/main/java/tv/own/owntv/features/epg/EpgViewModel.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/epg/EpgViewModel.kt")).readText()
        val load = vm.substringAfter("    fun load() {").substringBefore("\n    }\n")
        val reuse = load.indexOf("if (GuideLoad.reuse(")
        val start = load.indexOf("val storedAsync = async { epgDao.countForSources(ids) }")
        assertTrue("the reuse path still does no count", reuse in 0 until start)
        assertTrue(start < load.indexOf("val reuseList = GuideLoad.reuseList("))
        assertTrue(load.indexOf("val stored = storedAsync.await()") > load.indexOf("first channel data published"))
        assertEquals("one stored count per load", 1, Regex("""countForSources\(ids\)""").findAll(load).count())
        assertTrue(load.contains("GuideStatsCount.guideChannels(stored, guideKeys?.size) { epgDao.countGuideChannels(ids) }"))
    }
}
