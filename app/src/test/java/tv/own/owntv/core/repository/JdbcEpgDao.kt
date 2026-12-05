package tv.own.owntv.core.repository

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.dao.EpgMaintenanceSql
import tv.own.owntv.core.database.entity.EpgChannelEntity
import tv.own.owntv.core.database.entity.EpgChannelIcon
import tv.own.owntv.core.database.entity.EpgHashProjection
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Phase 4 test harness: the [EpgDao] methods the guide import and storage maintenance use, run on a REAL SQLite
 * file (xerial) with the app's epg schema — same columns, the same indexes including the natural-key unique
 * index, WAL mode. Each statement is the one the Room DAO declares (or [EpgMaintenanceSql]). Methods the import
 * never calls are not implemented.
 */
class JdbcEpgDao(val file: File) : EpgDao {
    val conn: Connection = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")

    /** Statements run by the maintenance SQL (for "bounded batches" checks). */
    var pruneBatchCalls = 0
        private set

    init {
        conn.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS epg_programmes (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, sourceId INTEGER NOT NULL, " +
                    "epgChannelId TEXT NOT NULL, startMs INTEGER NOT NULL, stopMs INTEGER NOT NULL, title TEXT NOT NULL, " +
                    "description TEXT, contentHash INTEGER NOT NULL DEFAULT 0)",
            )
            st.executeUpdate("CREATE INDEX IF NOT EXISTS index_epg_programmes_epgChannelId_startMs ON epg_programmes (epgChannelId, startMs)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS index_epg_programmes_stopMs ON epg_programmes (stopMs)")
            // v39 (PERF-005): the sourceId and (sourceId, epgChannelId) indexes are gone; the natural key serves them.
            st.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS index_epg_programmes_natural_key ON epg_programmes (sourceId, epgChannelId, startMs)")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS epg_channels (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, sourceId INTEGER NOT NULL, " +
                    "epgChannelId TEXT NOT NULL, displayName TEXT, iconUrl TEXT)",
            )
            st.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS index_epg_channels_sourceId_epgChannelId ON epg_channels (sourceId, epgChannelId)")
        }
    }

    fun close() = conn.close()

    // ---- helpers for tests ----

    fun insert(source: Long, key: String, start: Long, stop: Long, title: String = "t") {
        conn.prepareStatement("INSERT INTO epg_programmes (sourceId, epgChannelId, startMs, stopMs, title, contentHash) VALUES (?, ?, ?, ?, ?, 0)").use { st ->
            st.setLong(1, source); st.setString(2, key); st.setLong(3, start); st.setLong(4, stop); st.setString(5, title); st.executeUpdate()
        }
    }

    fun long(sql: String): Long = conn.createStatement().use { st -> st.executeQuery(sql).use { if (it.next()) it.getLong(1) else 0L } }

    fun count(where: String = "1"): Long = long("SELECT COUNT(*) FROM epg_programmes WHERE $where")

    /** Programmes on the same channel whose times overlap another row's (moved programmes left behind). */
    fun overlaps(source: Long): Long = long(
        "SELECT COUNT(*) FROM epg_programmes a JOIN epg_programmes b ON a.sourceId = b.sourceId AND a.epgChannelId = b.epgChannelId " +
            "AND a.id < b.id AND a.startMs < b.stopMs AND b.startMs < a.stopMs WHERE a.sourceId = $source",
    )

    private inline fun <T> tx(block: () -> T): T {
        conn.autoCommit = false
        try {
            return block().also { conn.commit() }
        } catch (e: Throwable) {
            conn.rollback(); throw e
        } finally {
            conn.autoCommit = true
        }
    }

    // ---- EpgDao, as declared ----

    override suspend fun upsertChannels(channels: List<EpgChannelEntity>) = tx {
        conn.prepareStatement("INSERT OR REPLACE INTO epg_channels (id, sourceId, epgChannelId, displayName, iconUrl) VALUES (?, ?, ?, ?, ?)").use { st ->
            for (c in channels) {
                if (c.id == 0L) st.setNull(1, java.sql.Types.INTEGER) else st.setLong(1, c.id)
                st.setLong(2, c.sourceId); st.setString(3, c.epgChannelId); st.setString(4, c.displayName); st.setString(5, c.iconUrl)
                st.addBatch()
            }
            st.executeBatch()
        }
        Unit
    }

    /** Programme rows written (inserted or replaced) and deleted by id, and per-channel hash reads: what a run cost. */
    var programmesWritten = 0L
    var programmesDeletedById = 0L
    var deleteByIdsCalls = 0
    var deleteForChannelsCalls = 0
    var hashQueries = 0

    /** Runs after each delete-by-ids statement (a test hook, e.g. to cancel or to lower free space mid-sweep). */
    var afterDeleteByIds: () -> Unit = {}

    override suspend fun upsertProgrammes(programmes: List<EpgProgrammeEntity>) {
        // Room's suspend DAO methods throw once the calling coroutine is cancelled; so does this one.
        kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.ensureActive()
        upsertProgrammesNow(programmes)
        programmesWritten += programmes.size
    }

    private fun upsertProgrammesNow(programmes: List<EpgProgrammeEntity>) = tx {
        conn.prepareStatement(
            "INSERT OR REPLACE INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description, contentHash) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        ).use { st ->
            for (p in programmes) {
                if (p.id == 0L) st.setNull(1, java.sql.Types.INTEGER) else st.setLong(1, p.id)
                st.setLong(2, p.sourceId); st.setString(3, p.epgChannelId); st.setLong(4, p.startMs); st.setLong(5, p.stopMs)
                st.setString(6, p.title); st.setString(7, p.description); st.setInt(8, p.contentHash)
                st.addBatch()
            }
            st.executeBatch()
        }
        Unit
    }

    override suspend fun clearSource(sourceId: Long) {
        conn.prepareStatement("DELETE FROM epg_programmes WHERE sourceId = ?").use { it.setLong(1, sourceId); it.executeUpdate() }
    }

    override suspend fun epgHashesForChannel(sourceId: Long, epgChannelId: String): List<EpgHashProjection> =
        also { hashQueries++ }.conn.prepareStatement("SELECT id, epgChannelId, startMs, contentHash FROM epg_programmes WHERE sourceId = ? AND epgChannelId = ?").use { st ->
            st.setLong(1, sourceId); st.setString(2, epgChannelId)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(EpgHashProjection(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4))) } }
        }

    override suspend fun deleteProgrammesByIds(ids: List<Long>) {
        if (ids.isEmpty()) return
        kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.ensureActive()
        deleteByIdsCalls++
        programmesDeletedById += conn.createStatement().use { it.executeUpdate("DELETE FROM epg_programmes WHERE id IN (${ids.joinToString(",")})") }
        afterDeleteByIds()
    }

    override suspend fun deleteProgrammesForChannels(sourceId: Long, epgChannelIds: List<String>) {
        deleteForChannelsCalls++
        conn.prepareStatement("DELETE FROM epg_programmes WHERE sourceId = ? AND epgChannelId = ?").use { st ->
            for (k in epgChannelIds) { st.setLong(1, sourceId); st.setString(2, k); st.addBatch() }
            st.executeBatch()
        }
    }

    override suspend fun prune(before: Long) {
        conn.prepareStatement("DELETE FROM epg_programmes WHERE stopMs < ?").use { it.setLong(1, before); it.executeUpdate() }
    }

    /** Runs after each prune batch (a test hook, e.g. to cancel between batches). */
    var afterPruneBatch: () -> Unit = {}

    override suspend fun pruneBatch(before: Long, limit: Int): Int {
        pruneBatchCalls++
        return conn.prepareStatement(EpgMaintenanceSql.PRUNE_BATCH.replace(":before", "?").replace(":limit", "?")).use { st ->
            st.setLong(1, before); st.setInt(2, limit); st.executeUpdate()
        }.also { afterPruneBatch() }
    }

    var clearSourceBatchCalls = 0
        private set

    override suspend fun clearSourceBatch(sourceId: Long, limit: Int): Int {
        clearSourceBatchCalls++
        return conn.prepareStatement(EpgMaintenanceSql.CLEAR_SOURCE_BATCH.replace(":sourceId", "?").replace(":limit", "?")).use { st ->
            st.setLong(1, sourceId); st.setInt(2, limit); st.executeUpdate()
        }
    }

    override suspend fun storedGuideSourceIds(): List<Long> =
        conn.createStatement().use { st -> st.executeQuery(EpgMaintenanceSql.STORED_SOURCE_IDS).use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } } }

    fun insertChannel(source: Long, key: String) {
        conn.prepareStatement("INSERT INTO epg_channels (sourceId, epgChannelId) VALUES (?, ?)").use { st -> st.setLong(1, source); st.setString(2, key); st.executeUpdate() }
    }

    fun channels(source: Long): Long = long("SELECT COUNT(*) FROM epg_channels WHERE sourceId = $source")

    override suspend fun channelsInWindow(sourceId: Long, from: Long, to: Long): Int =
        conn.prepareStatement(EpgMaintenanceSql.CHANNELS_IN_WINDOW.replace(":sourceId", "?").replace(":from", "?").replace(":to", "?")).use { st ->
            st.setLong(1, sourceId); st.setLong(2, from); st.setLong(3, to)
            st.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
        }

    override suspend fun countForSources(sourceIds: List<Long>): Int =
        long("SELECT COUNT(*) FROM epg_programmes WHERE sourceId IN (${sourceIds.joinToString(",")})").toInt()

    override suspend fun epgChannelIdsForSource(sourceId: Long): List<String> =
        conn.prepareStatement("SELECT epgChannelId FROM epg_channels WHERE sourceId = ?").use { st ->
            st.setLong(1, sourceId); st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    override suspend fun deleteChannelsByEpgIds(sourceId: Long, epgChannelIds: List<String>) {
        conn.prepareStatement("DELETE FROM epg_channels WHERE sourceId = ? AND epgChannelId = ?").use { st ->
            for (k in epgChannelIds) { st.setLong(1, sourceId); st.setString(2, k); st.addBatch() }
            st.executeBatch()
        }
    }

    override suspend fun clearChannelsForSource(sourceId: Long) {
        conn.prepareStatement("DELETE FROM epg_channels WHERE sourceId = ?").use { it.setLong(1, sourceId); it.executeUpdate() }
    }

    // ---- not used by the import ----
    override suspend fun clearChannel(epgChannelId: String) = TODO()
    override suspend fun clearChannelForSources(epgChannelId: String, sourceIds: List<Long>) {
        conn.prepareStatement("DELETE FROM epg_programmes WHERE epgChannelId = ? AND sourceId IN (${sourceIds.joinToString(",")})").use {
            it.setString(1, epgChannelId); it.executeUpdate()
        }
    }
    override suspend fun nowPlaying(epgChannelId: String, now: Long): EpgProgrammeEntity? = TODO()
    override suspend fun previousProgramme(epgChannelId: String, now: Long): EpgProgrammeEntity? = TODO()
    override fun upcoming(epgChannelId: String, now: Long, limit: Int): Flow<List<EpgProgrammeEntity>> = TODO()
    override suspend fun coverageDays(epgChannelId: String): Int? = TODO()
    override suspend fun programmeSummariesInWindow(sourceIds: List<Long>, from: Long, to: Long): List<EpgProgrammeEntity> = TODO()
    override suspend fun programmesInWindowPage(sourceIds: List<Long>, from: Long, to: Long, afterId: Long, limit: Int): List<EpgProgrammeEntity> = TODO()
    override suspend fun programmesStartingIn(sourceIds: List<Long>, epgKeys: List<String>, from: Long, to: Long): List<EpgProgrammeEntity> = TODO()
    override suspend fun programmeDescription(programmeId: Long): String? = TODO()
    override suspend fun programmesForChannel(sourceIds: List<Long>, epgKey: String, from: Long, to: Long): List<EpgProgrammeEntity> = TODO()
    override suspend fun programmeSummariesForChannel(sourceIds: List<Long>, epgKey: String, from: Long, to: Long): List<EpgProgrammeEntity> = TODO()
    override suspend fun programmeSummariesForChannels(sourceIds: List<Long>, epgKeys: List<String>, from: Long, to: Long): List<EpgProgrammeEntity> = TODO()
    override suspend fun guideKeys(sourceIds: List<Long>): List<String> = TODO()
    override suspend fun maxProgrammeId(): Long = TODO()
    override suspend fun countUpcomingForChannel(epgChannelId: String, now: Long): Int = TODO()
    override fun countForSource(sourceId: Long): Flow<Int> = TODO()
    override suspend fun countGuideChannels(sourceIds: List<Long>): Int = TODO()
    override suspend fun listEpgChannels(sourceIds: List<Long>, query: String, limit: Int): List<EpgChannelEntity> = TODO()
    override fun observeChannelIcons(sourceIds: List<Long>): Flow<List<EpgChannelIcon>> = TODO()
}
