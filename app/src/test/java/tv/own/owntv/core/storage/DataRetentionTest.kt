package tv.own.owntv.core.storage

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.database.dao.ReminderDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ReminderEntity
import tv.own.owntv.core.sync.work.ProgramReminders
import tv.own.owntv.core.sync.work.ReminderJobs
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * STORAGE-007: retention of the small disposable stores, with the retention SQL run on a real SQLite file and the
 * customer tables beside it (synthetic rows only), plus temporary subtitle-shift files.
 */
class DataRetentionTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var conn: Connection
    private lateinit var cache: File
    private val day = 24 * 60 * 60 * 1000L
    private val now = 400 * day
    private val cancelledJobs = mutableListOf<Pair<Long, Long>>()

    @Before fun open() {
        conn = DriverManager.getConnection("jdbc:sqlite:${tmp.newFile("owntv-retention.db").absolutePath}")
        exec(
            "CREATE TABLE sources (id INTEGER PRIMARY KEY, name TEXT)",
            "CREATE TABLE profiles (id INTEGER PRIMARY KEY, name TEXT)",
            "CREATE TABLE metadata_cache (key TEXT PRIMARY KEY, updatedAt INTEGER)",
            "CREATE TABLE metadata_match (localKey TEXT PRIMARY KEY, updatedAt INTEGER)",
            "CREATE TABLE provider_metadata_cache (key TEXT PRIMARY KEY, sourceId INTEGER, updatedAt INTEGER)",
            "CREATE TABLE reminders (id INTEGER PRIMARY KEY, profileId INTEGER, sourceId INTEGER, channelId INTEGER, programStartMs INTEGER)",
            // Permanent customer data, never touched.
            "CREATE TABLE favorites (id INTEGER PRIMARY KEY, profileId INTEGER, itemId INTEGER)",
            "CREATE TABLE watch_history (id INTEGER PRIMARY KEY, profileId INTEGER, itemId INTEGER, lastWatchedAt INTEGER)",
            "CREATE TABLE playback_progress (id INTEGER PRIMARY KEY, profileId INTEGER, itemId INTEGER, positionMs INTEGER, updatedAt INTEGER)",
            "CREATE TABLE playback_prefs (profileId INTEGER, contentKey TEXT, zoom TEXT, updatedAt INTEGER)",
            "CREATE TABLE subtitle_timing (profileId INTEGER, contentKey TEXT, offsetMs INTEGER, updatedAt INTEGER)",
            "INSERT INTO sources VALUES (1, 'kept'), (2, 'kept too')",
            "INSERT INTO profiles VALUES (1, 'Adult'), (2, 'Kids')",
            // Ancient customer rows: retention must ignore their age.
            "INSERT INTO favorites VALUES (1, 1, 10), (2, 2, 20)",
            "INSERT INTO watch_history VALUES (1, 1, 10, 1), (2, 2, 20, 1)",
            "INSERT INTO playback_progress VALUES (1, 1, 10, 5000, 1)",
            "INSERT INTO playback_prefs VALUES (1, 'movie:1:10', 'fill', 1)",
            "INSERT INTO subtitle_timing VALUES (1, 'movie:1:10', 250, 1)",
        )
        cache = tmp.newFolder("cache")
    }

    @After fun close() = conn.close()

    private fun exec(vararg sql: String) = conn.createStatement().use { st -> sql.forEach { st.executeUpdate(it) } }
    private fun update(sql: String, vararg args: Long): Int = conn.prepareStatement(sql).use { st -> args.forEachIndexed { i, a -> st.setLong(i + 1, a) }; st.executeUpdate() }
    private fun count(table: String): Long = conn.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { it.next(); it.getLong(1) } }
    private fun keys(table: String, col: String = "key"): Set<String> =
        conn.createStatement().use { st -> st.executeQuery("SELECT $col FROM $table").use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } } }

    private val reminderDao = mockk<ReminderDao>(relaxed = true).also { dao ->
        coEvery { dao.ofDeletedProfiles() } answers {
            conn.createStatement().use { st ->
                st.executeQuery(RetentionSql.REMINDERS_OF_DELETED_PROFILES).use { rs ->
                    buildList {
                        while (rs.next()) add(ReminderEntity(id = rs.getLong("id"), profileId = rs.getLong("profileId"), sourceId = rs.getLong("sourceId"),
                            channelId = rs.getLong("channelId"), channelName = "c", channelNumber = null, programId = null, programTitle = "t",
                            programStartMs = rs.getLong("programStartMs"), programEndMs = 0, triggerAtMs = 0, createdAtMs = 0))
                    }
                }
            }
        }
        coEvery { dao.deleteById(any()) } answers { update("DELETE FROM reminders WHERE id = ?", firstArg()) }
        coEvery { dao.getAll() } returns emptyList()
    }
    private val sourceDao = mockk<SourceDao>(relaxed = true)
    private val jobs = object : ReminderJobs {
        override fun schedule(reminder: ReminderEntity) = Unit
        override fun cancel(channelId: Long, programStartMs: Long) { cancelledJobs += channelId to programStartMs }
    }
    private val reminders = ProgramReminders(reminderDao, mockk(relaxed = true), sourceDao, mockk(relaxed = true), jobs, flowOf(1L), { null })

    private val retention = DataRetention(
        stores = object : DataRetention.Stores {
            override suspend fun evictMetadataOlderThan(cutoff: Long): Int =
                update("DELETE FROM metadata_cache WHERE updatedAt < ?", cutoff) + update("DELETE FROM metadata_match WHERE updatedAt < ?", cutoff)
            override suspend fun evictProviderMetadataOlderThan(cutoff: Long): Int =
                update(RetentionSql.PROVIDER_METADATA_OLDER_THAN.replace(":cutoff", "?"), cutoff)
            override suspend fun deleteProviderMetadataOfDeletedPlaylists(): Int = update(RetentionSql.PROVIDER_METADATA_OF_DELETED_PLAYLISTS)
            override suspend fun removeRemindersOfDeletedProfiles(): Int = reminders.removeOfDeletedProfiles()
        },
        cacheDir = { cache },
        clock = { now },
    )

    @Test fun `expired caches go, recent ones and every customer table stay`() = runBlocking {
        exec(
            "INSERT INTO metadata_cache VALUES ('old', ${now - 91 * day}), ('recent', ${now - 89 * day})",
            "INSERT INTO metadata_match VALUES ('movie:1:old', ${now - 120 * day}), ('movie:1:new', ${now - day})",
            "INSERT INTO provider_metadata_cache VALUES ('movie:1:old', 1, ${now - 91 * day}), ('movie:1:new', 1, ${now - 8 * day})",
        )
        val r = retention.run(playerOpen = false)
        assertEquals(2, r.metadata)
        assertEquals(setOf("recent"), keys("metadata_cache"))
        assertEquals(setOf("movie:1:new"), keys("metadata_match", "localKey"))
        assertEquals("stale after 7 days is re-fetched, not deleted", setOf("movie:1:new"), keys("provider_metadata_cache"))
        for (t in listOf("favorites" to 2L, "watch_history" to 2L, "playback_progress" to 1L, "playback_prefs" to 1L, "subtitle_timing" to 1L, "profiles" to 2L, "sources" to 2L)) {
            assertEquals(t.first, t.second, count(t.first))
        }
    }

    @Test fun `provider metadata of a deleted playlist goes, other playlists' stays`() = runBlocking {
        exec("INSERT INTO provider_metadata_cache VALUES ('movie:1:a', 1, $now), ('movie:2:b', 2, $now), ('movie:9:c', 9, $now)")
        assertEquals(1, retention.run(false).providerMetadata)
        assertEquals(setOf("movie:1:a", "movie:2:b"), keys("provider_metadata_cache"))
    }

    @Test fun `reminders of a deleted profile go with their jobs - valid ones stay, legacy owners are repaired first`() = runBlocking {
        exec("INSERT INTO reminders VALUES (1, 1, 1, 100, ${now + day}), (2, 2, 1, 101, ${now + day}), (3, 7, 1, 102, ${now + day})")
        assertEquals(1, retention.run(false).orphanReminders)
        assertEquals(2, count("reminders"))
        assertEquals(listOf(102L to now + day), cancelledJobs)
        io.mockk.coVerifyOrder { reminderDao.getAll(); reminderDao.ofDeletedProfiles() }
        assertEquals("idempotent", 0, retention.run(false).orphanReminders)
    }

    @Test fun `old subtitle-shift copies are removed, never while a player is open, and nothing else in the cache`() = runBlocking {
        val old = File(cache, "subshift_123_500_movie.srt").apply { writeText("1"); setLastModified(now - 8 * day) }
        val recent = File(cache, "subshift_123_250_movie.srt").apply { writeText("1"); setLastModified(now - day) }
        val guide = File(cache, "epg_-1.xmltv").apply { writeText("<tv/>"); setLastModified(now - 30 * day) }
        val dir = File(cache, "subshift_dir").apply { mkdirs(); setLastModified(now - 30 * day) }
        assertEquals(0, retention.run(playerOpen = true).subtitleShiftFiles)
        assertTrue(old.exists())
        assertEquals(1, retention.run(playerOpen = false).subtitleShiftFiles)
        assertFalse(old.exists()); assertTrue(recent.exists()); assertTrue(guide.exists()); assertTrue(dir.exists())
    }

    @Test fun `a missing cache folder is harmless`() = runBlocking {
        val r = DataRetention(mockk(relaxed = true), { null }, { now }).run(false)
        assertEquals(0, r.subtitleShiftFiles)
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `the retention SQL deletes only from the disposable tables and runs daily`() {
        listOf(RetentionSql.PROVIDER_METADATA_OLDER_THAN, RetentionSql.PROVIDER_METADATA_OF_DELETED_PLAYLISTS).forEach {
            assertTrue(it, it.startsWith("DELETE FROM provider_metadata_cache "))
        }
        assertTrue(RetentionSql.REMINDERS_OF_DELETED_PROFILES.startsWith("SELECT"))
        assertTrue(source("di/DataModule.kt").contains("retention = { playerOpen -> get<tv.own.owntv.core.storage.DataRetention>().run(playerOpen) }"))
    }
}
