package tv.own.owntv.core.database

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.database.JdbcSupportDatabase.checksums
import tv.own.owntv.core.database.JdbcSupportDatabase.indexes
import tv.own.owntv.core.database.JdbcSupportDatabase.long
import tv.own.owntv.core.database.JdbcSupportDatabase.structure
import tv.own.owntv.core.database.recovery.DatabaseContents
import tv.own.owntv.core.database.recovery.DatabaseRecovery
import tv.own.owntv.core.database.recovery.DatabaseRecoveryState
import tv.own.owntv.core.database.recovery.JdbcRecoveryEngine
import tv.own.owntv.core.database.recovery.RecoveryFixture
import tv.own.owntv.core.storage.CompactionPolicy
import tv.own.owntv.core.storage.DatabaseMaintenance
import java.io.File
import java.sql.Connection
import java.sql.SQLException

/**
 * PERF-005: schema 38 -> 39 drops `index_epg_programmes_sourceId` and `index_epg_programmes_sourceId_epgChannelId`,
 * both leading prefixes of the unique natural key. The app's real migration and heal code runs over Room's exported
 * schemas (38.json, 39.json, and 36.json for an older chain) on desktop SQLite with synthetic rows. Room's own
 * validation on the Android platform SQLite is the instrumented OwnTVDatabaseMigrationTest (needs a device).
 */
class EpgIndexMigrationTest {

    @get:Rule val tmp = TemporaryFolder()

    private val removed = OwnTVDatabase.REDUNDANT_EPG_INDEXES_V39

    private fun entities(version: Int): Map<String, JSONObject> {
        val arr = RecoveryFixture.schema(version).getJSONArray("entities")
        return (0 until arr.length()).map { arr.getJSONObject(it) }.associateBy { it.getString("tableName") }
    }

    private fun indexDefs(version: Int, table: String): Map<String, Pair<Boolean, List<String>>> {
        val ix = entities(version).getValue(table).optJSONArray("indices") ?: return emptyMap()
        return (0 until ix.length()).map { ix.getJSONObject(it) }.associate { i ->
            val cols = i.getJSONArray("columnNames")
            i.getString("name") to (i.getBoolean("unique") to (0 until cols.length()).map(cols::getString))
        }
    }

    /** A v[version] database with synthetic rows in EVERY table (customer data, catalog, guide, caches). */
    private fun populated(version: Int, name: String = "owntv.db"): File {
        val f = File(tmp.root, name)
        RecoveryFixture.build(f, favorites = 300, programmes = 5_000, version = version)
        RecoveryFixture.connect(f).use { c ->
            var seq = 1_000_000L
            for ((t, e) in entities(version)) {
                if (e.has("ftsVersion")) continue // FTS is rebuilt from its content table, never written directly
                if (long(c, "SELECT count(*) FROM `$t`") > 0) continue
                repeat(3) { runCatching { RecoveryFixture.insert(c, t, seq = ++seq) } }
            }
        }
        return f
    }

    /** What Room does: the migration and the new user_version in ONE transaction (all or nothing). */
    private fun migrate(c: Connection, vararg steps: androidx.room.migration.Migration, beforeExec: (String) -> Unit = {}) {
        for (m in steps) {
            c.autoCommit = false
            try {
                m.migrate(JdbcSupportDatabase.wrap(c, beforeExec))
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

    private fun fresh39(): Map<String, String> {
        val f = File(tmp.root, "fresh-${System.nanoTime()}.db")
        return RecoveryFixture.connect(f).use { c -> RecoveryFixture.createSchema(c, 39); structure(c) }
    }

    // ---- the schema ----------------------------------------------------------------------------------------

    @Test fun `exported v39 differs from v38 only by the two redundant epg indexes`() {
        val v38 = entities(38)
        val v39 = entities(39)
        assertEquals(v38.keys, v39.keys)
        for (t in v38.keys) {
            for (k in listOf("createSql", "fields", "primaryKey", "foreignKeys")) {
                assertEquals("$t.$k", v38.getValue(t).opt(k)?.toString(), v39.getValue(t).opt(k)?.toString())
            }
            val before = indexDefs(38, t)
            val after = indexDefs(39, t)
            val gone = before.keys - after.keys
            assertEquals(t, if (t == "epg_programmes") removed.toSet() else emptySet<String>(), gone)
            assertEquals("$t: no index added or changed", before - gone, after)
        }
        assertTrue("v39 or later is the newest exported schema", RecoveryFixture.LATEST >= 39)
    }

    @Test fun `the kept unique natural key covers both removed indexes, which enforced nothing`() {
        val v38 = indexDefs(38, "epg_programmes")
        val (unique, natural) = indexDefs(39, "epg_programmes").getValue("index_epg_programmes_natural_key")
        assertTrue(unique)
        assertEquals(listOf("sourceId", "epgChannelId", "startMs"), natural)
        for (name in removed) {
            val (wasUnique, cols) = v38.getValue(name)
            assertFalse("$name enforced no constraint", wasUnique)
            assertEquals("$name is a leading prefix of the natural key", natural.take(cols.size), cols)
        }
    }

    @Test fun `nothing can recreate them - canonical list, heal, entity and version wiring`() {
        val canonical = OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES.values.flatten()
        for (name in removed) assertTrue(canonical.none { it.contains("`$name`") })
        val src = { p: String -> (File("src/main/java/tv/own/owntv/$p").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$p")).readText() }
        val db = src("core/database/OwnTVDatabase.kt")
        assertTrue(db.contains("    version = ${RecoveryFixture.LATEST}, //"))
        assertTrue(src("di/DatabaseModule.kt").contains("OwnTVDatabase.MIGRATION_38_39,"))
        val entity = src("core/database/entity/EpgEntities.kt").substringAfter("tableName = \"epg_programmes\"").substringBefore("data class")
        assertFalse(entity.contains("Index(\"sourceId\")"))
        assertFalse(entity.contains("Index(value = [\"sourceId\", \"epgChannelId\"])"))
        // Never a destructive fallback: a failed or missing migration must not silently wipe customer data.
        val main = File(File("src/main/java").takeIf(File::isDirectory) ?: File("app/src/main/java"), "tv/own/owntv")
        main.walkTopDown().filter { it.extension == "kt" }.forEach { assertFalse(it.name, Regex("""\.fallbackToDestructiveMigration\w*\(""").containsMatchIn(it.readText())) }
    }

    // ---- the upgrade ---------------------------------------------------------------------------------------

    @Test fun `38 to 39 keeps every row, id and relationship, and matches a fresh v39 install`() {
        val f = populated(38)
        RecoveryFixture.connect(f).use { c ->
            val before = checksums(c)
            assertTrue(removed.all { it in indexes(c) })
            assertTrue("customer + catalog tables have rows", (DatabaseContents.PERMANENT + DatabaseContents.ANCHOR).all { before.getValue(it).first > 0 })

            migrate(c, OwnTVDatabase.MIGRATION_38_39)

            assertEquals("every table: same rows, same ids, same values", before, checksums(c))
            assertEquals(39L, long(c, "PRAGMA user_version"))
            assertTrue(removed.none { it in indexes(c) })
            assertEquals("upgraded == fresh install", fresh39(), structure(c))
            assertEquals("ok", JdbcSupportDatabase.strings(c, "PRAGMA integrity_check").single())
            assertEquals("no broken reference", 0, JdbcSupportDatabase.strings(c, "PRAGMA foreign_key_check").size)
            assertFalse("a healthy v39 needs no heal", OwnTVDatabase.healSchemaIfDrifted(JdbcSupportDatabase.wrap(c)))
            // The natural key still refuses a duplicate programme.
            val dup = "INSERT INTO epg_programmes (sourceId, epgChannelId, startMs, stopMs, title, contentHash) " +
                "SELECT sourceId, epgChannelId, startMs, stopMs, title, contentHash FROM epg_programmes LIMIT 1"
            assertThrows(SQLException::class.java) { c.createStatement().use { it.execute(dup) } }
        }
    }

    @Test fun `either or both indexes already missing - the upgrade still succeeds and lands on the same schema`() {
        val expected = fresh39()
        for ((i, missing) in listOf(listOf(removed[0]), listOf(removed[1]), removed).withIndex()) {
            val f = populated(38, "missing-$i.db")
            RecoveryFixture.connect(f).use { c ->
                missing.forEach { n -> c.createStatement().use { it.execute("DROP INDEX `$n`") } }
                val before = checksums(c)
                migrate(c, OwnTVDatabase.MIGRATION_38_39)
                assertEquals(missing.toString(), before, checksums(c))
                assertEquals(missing.toString(), expected, structure(c))
            }
        }
    }

    @Test fun `an interrupted upgrade rolls back completely - still a valid v38, then the retry succeeds`() {
        val f = populated(38)
        RecoveryFixture.connect(f).use { c ->
            val before = checksums(c)
            val structure38 = structure(c)
            var drops = 0
            val failure = runCatching {
                migrate(c, OwnTVDatabase.MIGRATION_38_39) { sql ->
                    if (sql.startsWith("DROP INDEX") && ++drops == 2) throw SQLException("synthetic: database or disk is full")
                }
            }
            assertTrue(failure.isFailure)
            assertEquals("not marked upgraded", 38L, long(c, "PRAGMA user_version"))
            assertEquals("first drop undone too", structure38, structure(c))
            assertEquals(before, checksums(c))
            migrate(c, OwnTVDatabase.MIGRATION_38_39)
            assertEquals(fresh39(), structure(c))
            assertEquals(before, checksums(c))
        }
    }

    @Test fun `older path 36 to 39 runs every hop and lands on the fresh v39 schema with customer data kept`() {
        val f = File(tmp.root, "v36.db")
        RecoveryFixture.connect(f).use { c ->
            RecoveryFixture.createSchema(c, 36)
            val v36 = entities(36)
            var seq = 0L
            for (t in listOf("profiles", "sources", "profile_source", "favorites", "watch_history", "playback_progress", "downloads")) {
                assertTrue(t in v36)
                repeat(4) { RecoveryFixture.insert(c, t, mapOf("profileId" to 1L, "sourceId" to seq + 1), ++seq) }
            }
            val customer = checksums(c).filterKeys { it in setOf("profiles", "sources", "profile_source", "favorites", "watch_history", "playback_progress", "downloads") }
            migrate(c, OwnTVDatabase.MIGRATION_36_37, OwnTVDatabase.MIGRATION_37_38, OwnTVDatabase.MIGRATION_38_39)
            assertEquals(39L, long(c, "PRAGMA user_version"))
            assertEquals(fresh39(), structure(c))
            assertEquals(customer, checksums(c).filterKeys { it in customer.keys })
        }
    }

    // ---- heal, recovery, maintenance -----------------------------------------------------------------------

    @Test fun `heal on v39 restores a genuinely missing index but never the removed ones`() {
        val f = File(tmp.root, "heal.db")
        RecoveryFixture.connect(f).use { c ->
            RecoveryFixture.createSchema(c, 39)
            c.createStatement().use { it.execute("DROP INDEX `index_epg_programmes_stopMs`") }
            assertTrue(OwnTVDatabase.healSchemaIfDrifted(JdbcSupportDatabase.wrap(c)))
            assertTrue("index_epg_programmes_stopMs" in indexes(c))
            assertTrue(removed.none { it in indexes(c) })
            assertEquals(fresh39(), structure(c))
        }
    }

    @Test fun `DATA-001 - a damaged v38 database waiting for repair is recovered into a fresh current schema`() {
        val dir = tmp.newFolder("databases")
        val db = File(dir, "owntv.db")
        RecoveryFixture.build(db, version = 38)
        val customer = (DatabaseContents.PERMANENT + DatabaseContents.ANCHOR).associateWith { RecoveryFixture.dump(db, it) }
        val state = DatabaseRecoveryState.forDatabase(db).also { it.markCorruption("sqlite") }
        RecoveryFixture.destroyPage(db, RecoveryFixture.rootPage(db, "epg_programmes"))
        val damagedSha = RecoveryFixture.sha(db)

        val outcome = DatabaseRecovery(db, state, JdbcRecoveryEngine(), { 10L shl 30 }, { 1_000L }).repair()

        assertEquals(DatabaseRecovery.Outcome.Kind.RECOVERED_CUSTOMER_DATA, outcome.kind)
        for ((t, rows) in customer) assertEquals(t, rows, RecoveryFixture.dump(db, t))
        RecoveryFixture.connect(db).use { c ->
            // Recovery rebuilds at the app's current schema (v39 when this was written; v40 since F3, tables identical).
            assertEquals(RecoveryFixture.LATEST.toLong(), long(c, "PRAGMA user_version"))
            val fresh = File(tmp.root, "fresh-latest.db")
            assertEquals(RecoveryFixture.connect(fresh).use { f -> RecoveryFixture.createSchema(f); structure(f) }, structure(c))
        }
        assertEquals("the damaged copy is kept byte for byte", damagedSha, RecoveryFixture.sha(File(dir, state.read().quarantine!!)))
    }

    @Test fun `salvage accepts only versions whose tables and columns are identical - checked against the exported schemas`() {
        for ((newer, olders) in DatabaseContents.TABLE_IDENTICAL_PREVIOUS) for (older in olders) {
            val a = entities(older.toInt())
            val b = entities(newer.toInt())
            assertEquals(a.keys, b.keys)
            for (t in a.keys) for (k in listOf("createSql", "fields", "primaryKey", "foreignKeys")) {
                assertEquals("$older->$newer $t.$k", a.getValue(t).opt(k)?.toString(), b.getValue(t).opt(k)?.toString())
            }
        }
        assertTrue(DatabaseContents.copyCompatible(39, 39))
        assertTrue(DatabaseContents.copyCompatible(38, 39))
        assertFalse("v37 had different columns", DatabaseContents.copyCompatible(37, 39))
        assertFalse("never a newer file into an older schema", DatabaseContents.copyCompatible(39, 38))
    }

    @Test fun `the freed pages are left to the existing storage maintenance, which does not force a compaction`() {
        val f = populated(38)
        RecoveryFixture.connect(f).use { c ->
            val pagesBefore = long(c, "PRAGMA page_count")
            migrate(c, OwnTVDatabase.MIGRATION_38_39)
            val stats = DatabaseMaintenance.Stats(long(c, "PRAGMA page_size"), long(c, "PRAGMA page_count"), long(c, "PRAGMA freelist_count"), 0)
            assertEquals("no VACUUM inside the migration: the file does not shrink", pagesBefore, stats.pageCount)
            assertTrue("the dropped indexes' pages are free for the next guide write", stats.freePages > 0)
            assertEquals(CompactionPolicy.Decision.TOO_LITTLE_FREE, CompactionPolicy.decide(stats, usableBytes = 10L shl 30, lastAttemptAt = 0, now = 1))
        }
    }
}
