package tv.own.owntv.core.database

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.database.JdbcSupportDatabase.checksums
import tv.own.owntv.core.database.JdbcSupportDatabase.indexes
import tv.own.owntv.core.database.JdbcSupportDatabase.long
import tv.own.owntv.core.database.JdbcSupportDatabase.structure
import tv.own.owntv.core.database.recovery.DatabaseContents
import tv.own.owntv.core.database.recovery.RecoveryFixture
import java.io.File
import java.sql.Connection

/**
 * WP-D (OwnTV 5.2.3 audit): schema 40 -> 41 drops four redundant single-column catalogue indexes. Runs the app's real
 * migration over Room's exported schemas on desktop SQLite with synthetic rows in every table. DROP INDEX is a SQLite
 * 3.0 feature (Android 7 ships 3.9); Room's own validation on the platform SQLite is the instrumented
 * OwnTVDatabaseMigrationTest (needs a device). Query plans were compared separately (EXPLAIN QUERY PLAN, 214 queries).
 */
class CatalogueIndexMigrationTest {

    @get:Rule val tmp = TemporaryFolder()

    private val dropped = OwnTVDatabase.REDUNDANT_CATALOGUE_INDEXES_V41

    private fun entities(version: Int): Map<String, JSONObject> {
        val arr = RecoveryFixture.schema(version).getJSONArray("entities")
        return (0 until arr.length()).map { arr.getJSONObject(it) }.associateBy { it.getString("tableName") }
    }

    private fun indexNames(version: Int, table: String): Set<String> {
        val ix = entities(version).getValue(table).optJSONArray("indices") ?: return emptySet()
        return (0 until ix.length()).map { ix.getJSONObject(it).getString("name") }.toSet()
    }

    private fun populated(version: Int): File {
        val f = File(tmp.root, "v$version-${System.nanoTime()}.db")
        RecoveryFixture.build(f, favorites = 300, programmes = 2_000, version = version)
        RecoveryFixture.connect(f).use { c ->
            var seq = 1_000_000L
            for ((t, e) in entities(version)) {
                if (e.has("ftsVersion")) continue
                if (long(c, "SELECT count(*) FROM `$t`") > 0) continue
                repeat(3) { runCatching { RecoveryFixture.insert(c, t, seq = ++seq) } }
            }
        }
        return f
    }

    private fun fresh(version: Int): Map<String, String> {
        val f = File(tmp.root, "fresh-${System.nanoTime()}.db")
        return RecoveryFixture.connect(f).use { c -> RecoveryFixture.createSchema(c, version); structure(c) }
    }

    private fun migrate(c: Connection, vararg steps: androidx.room.migration.Migration) {
        for (m in steps) {
            c.autoCommit = false
            try {
                m.migrate(JdbcSupportDatabase.wrap(c))
                c.createStatement().use { it.execute("PRAGMA user_version = ${m.endVersion}") }
                c.commit()
            } catch (e: Throwable) {
                c.rollback()
                throw e
            } finally {
                c.autoCommit = true
            }
        }
    }

    @Test fun `exported v41 differs from v40 only by the four dropped indexes`() {
        val v40 = entities(40)
        val v41 = entities(41)
        assertEquals(v40.keys, v41.keys)
        for (t in v40.keys) {
            for (k in listOf("createSql", "fields", "primaryKey", "foreignKeys")) {
                assertEquals("$t.$k", v40.getValue(t).opt(k)?.toString(), v41.getValue(t).opt(k)?.toString())
            }
            assertEquals(t, indexNames(40, t) - dropped.toSet(), indexNames(41, t))
        }
        assertEquals(dropped.toSet(), listOf("channels", "movies", "series").flatMap { indexNames(40, it) - indexNames(41, it) }.toSet())
        // The (categoryId) indexes stay (the per-category sync prune needs them), and so does (name) on movies/series.
        for (t in listOf("channels", "movies", "series")) assertTrue(t, "index_${t}_categoryId" in indexNames(41, t))
        assertTrue("index_movies_name" in indexNames(41, "movies"))
        assertTrue("index_series_name" in indexNames(41, "series"))
    }

    @Test fun `every foreign key column keeps an index that starts with it`() {
        for ((t, e) in entities(41)) {
            val fks = e.optJSONArray("foreignKeys") ?: continue
            val leading = (0 until (e.optJSONArray("indices")?.length() ?: 0))
                .map { e.getJSONArray("indices").getJSONObject(it).getJSONArray("columnNames").getString(0) }.toSet()
            // A composite primary key is an index too.
            val pk = e.getJSONObject("primaryKey").getJSONArray("columnNames").optString(0)
            for (i in 0 until fks.length()) {
                val col = fks.getJSONObject(i).getJSONArray("columns").getString(0)
                assertTrue("$t.$col", col in leading || col == pk)
            }
        }
    }

    @Test fun `40 to 41 keeps every row of every table and matches a fresh v41 install`() {
        val f = populated(40)
        RecoveryFixture.connect(f).use { c ->
            val before = checksums(c)
            assertTrue("customer tables have rows", DatabaseContents.PERMANENT.all { before.getValue(it).first > 0 })
            assertTrue(dropped.all { it in indexes(c) })

            migrate(c, OwnTVDatabase.MIGRATION_40_41)

            assertEquals("same rows, ids and values (playlists, profiles, history, favorites, reminders)", before, checksums(c))
            assertEquals(41L, long(c, "PRAGMA user_version"))
            assertTrue(dropped.none { it in indexes(c) })
            assertEquals("upgraded == fresh install", fresh(41), structure(c))
            assertEquals("ok", JdbcSupportDatabase.strings(c, "PRAGMA integrity_check").single())
            assertFalse("a healthy v41 needs no heal", OwnTVDatabase.healSchemaIfDrifted(JdbcSupportDatabase.wrap(c)))
        }
    }

    @Test fun `the chain from v38 lands on v41 with customer data intact`() {
        val f = populated(38)
        RecoveryFixture.connect(f).use { c ->
            val customer = checksums(c).filterKeys { it in DatabaseContents.PERMANENT || it == "reminders" }
            migrate(c, OwnTVDatabase.MIGRATION_38_39, OwnTVDatabase.MIGRATION_39_40, OwnTVDatabase.MIGRATION_40_41)
            assertEquals(41L, long(c, "PRAGMA user_version"))
            assertEquals(fresh(41), structure(c))
            assertEquals(customer, checksums(c).filterKeys { it in customer.keys })
        }
    }

    @Test fun `the step is idempotent and heal never puts a dropped index back`() {
        val f = populated(40)
        RecoveryFixture.connect(f).use { c ->
            val db = JdbcSupportDatabase.wrap(c)
            OwnTVDatabase.MIGRATION_40_41.migrate(db)
            OwnTVDatabase.MIGRATION_40_41.migrate(db)
            OwnTVDatabase.healSchema(db)
            assertEquals(fresh(41), structure(c))
            assertTrue(dropped.none { name -> OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES.values.flatten().any { "`$name`" in it } })
        }
    }

    @Test fun `the upgrade frees space - smaller file after VACUUM, WAL checkpoint clean`() {
        val f = populated(40)
        RecoveryFixture.connect(f).use { c ->
            // Enough catalogue rows that the index pages are measurable.
            val start = long(c, "SELECT count(*) FROM channels")
            c.autoCommit = false
            for (i in 0 until 5_000) RecoveryFixture.insert(c, "channels", seq = 5_000_000L + i)
            c.commit(); c.autoCommit = true
            assertTrue(long(c, "SELECT count(*) FROM channels") >= start + 5_000)
            c.createStatement().use { it.execute("VACUUM") }
        }
        val before = f.length()
        RecoveryFixture.connect(f).use { c ->
            migrate(c, OwnTVDatabase.MIGRATION_40_41)
            c.createStatement().use { it.execute("VACUUM") }
            assertEquals("ok", JdbcSupportDatabase.strings(c, "PRAGMA integrity_check").single())
        }
        assertTrue("v41 file (${f.length()}) is smaller than v40 ($before)", f.length() < before)
    }

    @Test fun `version and wiring - never a destructive fallback`() {
        val src = { p: String -> (File("src/main/java/tv/own/owntv/$p").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$p")).readText() }
        assertTrue(src("core/database/OwnTVDatabase.kt").contains("    version = 41, //"))
        assertTrue(src("di/DatabaseModule.kt").contains("OwnTVDatabase.MIGRATION_40_41,"))
        assertFalse(src("di/DatabaseModule.kt").contains("fallbackToDestructiveMigration"))
        assertTrue(DatabaseContents.copyCompatible(40L, 41L))
    }
}
