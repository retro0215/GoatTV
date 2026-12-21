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
import tv.own.owntv.core.database.recovery.RecoveryFixture
import java.io.File
import java.sql.Connection
import java.sql.SQLException

/**
 * F3 (OwnTV 5.2.3 audit): schema 39 -> 40 makes a programme reminder unique per profile instead of per TV. The app's
 * real migration runs over Room's exported schemas on desktop SQLite with synthetic rows in every table. It only
 * drops and creates an index (both SQLite 3.0 features, so Android 7's SQLite 3.9 runs it); Room's own validation on
 * the Android platform SQLite is the instrumented OwnTVDatabaseMigrationTest (needs a device).
 */
class ReminderProfileMigrationTest {

    @get:Rule val tmp = TemporaryFolder()

    private val oldIndex = "index_reminders_channelId_programStartMs"
    private val newIndex = "index_reminders_profileId_channelId_programStartMs"

    private fun entities(version: Int): Map<String, JSONObject> {
        val arr = RecoveryFixture.schema(version).getJSONArray("entities")
        return (0 until arr.length()).map { arr.getJSONObject(it) }.associateBy { it.getString("tableName") }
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

    private fun fresh40(): Map<String, String> {
        val f = File(tmp.root, "fresh-${System.nanoTime()}.db")
        return RecoveryFixture.connect(f).use { c -> RecoveryFixture.createSchema(c, 40); structure(c) }
    }

    /** What Room does: the migration and the new user_version in ONE transaction. */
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

    private fun insertReminder(c: Connection, profileId: Long, channelId: Long, startMs: Long) =
        c.createStatement().use {
            it.execute(
                "INSERT INTO reminders (profileId, sourceId, channelId, channelName, channelNumber, programId, programTitle, " +
                    "programStartMs, programEndMs, triggerAtMs, createdAtMs) VALUES " +
                    "($profileId, 1, $channelId, 'c', NULL, NULL, 't', $startMs, ${startMs + 1}, ${startMs - 60_000}, 0)",
            )
        }

    @Test fun `exported v40 differs from v39 only by the reminders unique index`() {
        val v39 = entities(39)
        val v40 = entities(40)
        assertEquals(v39.keys, v40.keys)
        for (t in v39.keys) {
            for (k in listOf("createSql", "fields", "primaryKey", "foreignKeys")) {
                assertEquals("$t.$k", v39.getValue(t).opt(k)?.toString(), v40.getValue(t).opt(k)?.toString())
            }
            if (t != "reminders") assertEquals(t, v39.getValue(t).opt("indices")?.toString(), v40.getValue(t).opt("indices")?.toString())
        }
        val ix = v40.getValue("reminders").getJSONArray("indices")
        val byName = (0 until ix.length()).map { ix.getJSONObject(it) }.associateBy { it.getString("name") }
        assertFalse(oldIndex in byName)
        assertTrue(byName.getValue(newIndex).getBoolean("unique"))
        assertEquals("""["profileId","channelId","programStartMs"]""", byName.getValue(newIndex).getJSONArray("columnNames").toString())
    }

    @Test fun `39 to 40 keeps every row of every table and matches a fresh v40 install`() {
        val f = populated(39)
        RecoveryFixture.connect(f).use { c ->
            val before = checksums(c)
            assertTrue("customer tables have rows", DatabaseContents.PERMANENT.all { before.getValue(it).first > 0 })
            assertTrue("reminders have rows", before.getValue("reminders").first > 0)
            assertTrue(oldIndex in indexes(c))

            migrate(c, OwnTVDatabase.MIGRATION_39_40)

            assertEquals("every table: same rows, ids and values (playlists, profiles, history, favorites, reminders)", before, checksums(c))
            assertEquals(40L, long(c, "PRAGMA user_version"))
            assertFalse(oldIndex in indexes(c))
            assertTrue(newIndex in indexes(c))
            assertEquals("upgraded == fresh install", fresh40(), structure(c))
            assertEquals("ok", JdbcSupportDatabase.strings(c, "PRAGMA integrity_check").single())
            assertFalse("a healthy v40 needs no heal", OwnTVDatabase.healSchemaIfDrifted(JdbcSupportDatabase.wrap(c)))
        }
    }

    @Test fun `after the upgrade two profiles can each remind the same programme, but one profile only once`() {
        val f = populated(39)
        RecoveryFixture.connect(f).use { c ->
            insertReminder(c, profileId = 1, channelId = 9_001, startMs = 5_000_000)
            // v39: the whole TV could hold only one reminder for the programme.
            assertThrows(SQLException::class.java) { insertReminder(c, profileId = 2, channelId = 9_001, startMs = 5_000_000) }

            migrate(c, OwnTVDatabase.MIGRATION_39_40)

            insertReminder(c, profileId = 2, channelId = 9_001, startMs = 5_000_000)
            assertEquals(2L, long(c, "SELECT count(*) FROM reminders WHERE channelId = 9001 AND programStartMs = 5000000"))
            assertThrows(SQLException::class.java) { insertReminder(c, profileId = 2, channelId = 9_001, startMs = 5_000_000) }
        }
    }

    @Test fun `the chain from v38 (reminders table added) lands on v40 with customer data intact`() {
        val f = populated(38)
        RecoveryFixture.connect(f).use { c ->
            val customer = checksums(c).filterKeys { it in DatabaseContents.PERMANENT }
            migrate(
                c, OwnTVDatabase.MIGRATION_38_39, OwnTVDatabase.MIGRATION_39_40,
            )
            assertEquals(40L, long(c, "PRAGMA user_version"))
            assertEquals(fresh40(), structure(c))
            assertEquals(customer, checksums(c).filterKeys { it in customer.keys })
        }
    }

    @Test fun `the step is idempotent - an interrupted then repeated upgrade still succeeds`() {
        val f = populated(39)
        RecoveryFixture.connect(f).use { c ->
            val db = JdbcSupportDatabase.wrap(c)
            OwnTVDatabase.MIGRATION_39_40.migrate(db)
            OwnTVDatabase.MIGRATION_39_40.migrate(db)
            assertEquals(fresh40(), structure(c))
        }
    }

    @Test fun `version and wiring - never a destructive fallback`() {
        val src = { p: String -> (File("src/main/java/tv/own/owntv/$p").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$p")).readText() }
        assertTrue(src("core/database/OwnTVDatabase.kt").contains("    version = ${RecoveryFixture.LATEST}, //"))
        assertTrue(RecoveryFixture.LATEST >= 40)
        assertTrue(src("di/DatabaseModule.kt").contains("OwnTVDatabase.MIGRATION_39_40,"))
        assertFalse(src("di/DatabaseModule.kt").contains("fallbackToDestructiveMigration"))
    }
}
