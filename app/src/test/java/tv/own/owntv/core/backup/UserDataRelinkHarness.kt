package tv.own.owntv.core.backup

import android.content.Context
import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ContentOrderDao
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.dao.FavoriteDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.KeyedRow
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SeriesSortOrderDao
import tv.own.owntv.core.database.dao.UserDataExportRow
import tv.own.owntv.core.database.dao.UserDataRelinkSql
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.model.MediaType
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * Shared by the Phase 10O re-sync relink tests: history and resume points ([WatchStateRelinkTest]) and the other
 * preferences ([PreferenceRelinkTest]). The newest legitimate customer action wins; nothing captured
 * before the sync is written back over what the customer did during it.
 *
 * Runs the real [UserDataResolver] and the real DAO logic (record/save/relink are interface methods) on a real SQLite:
 * the user tables are created from the schema-39 export, the DAO statements are the shared [UserDataRelinkSql]
 * constants plus the DAOs' own @Query text read from their sources, and triggers count every write. Synthetic data.
 */
abstract class UserDataRelinkHarness {

    @get:Rule val tmp = TemporaryFolder()

    protected lateinit var c: Connection
    protected lateinit var resolver: UserDataResolver
    protected lateinit var store: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>
    /** Runs once, in the middle of the next movie lookup by provider id (a concurrent writer). */
    protected var duringLookup: (suspend () -> Unit)? = null
    protected val history = History()
    protected val progress = Progress()
    protected val favorites = Favorites()
    protected val order = Order()
    protected val members = Members()
    protected val sort = Sort()

    /** The user-data tables, created from the schema-39 export, with every write counted. */
    private val userTables = listOf("watch_history", "playback_progress", "favorites", "content_order", "custom_category_members", "series_sort_order")

    protected val src = 7L
    protected val parent = 1L
    protected val other = 2L

    // ---------------------------------------------------------------- set-up

    @Before fun setUp() {
        c = DriverManager.getConnection("jdbc:sqlite::memory:")
        exec("PRAGMA foreign_keys = ON")
        exec("CREATE TABLE profiles (id INTEGER PRIMARY KEY)")
        for (t in listOf("channels", "movies", "series")) exec("CREATE TABLE $t (id INTEGER PRIMARY KEY AUTOINCREMENT, sourceId INTEGER NOT NULL, remoteId TEXT, name TEXT NOT NULL)")
        exec("CREATE TABLE episodes (id INTEGER PRIMARY KEY AUTOINCREMENT, seriesId INTEGER NOT NULL, remoteId TEXT, seasonNumber INTEGER NOT NULL, episodeNumber INTEGER NOT NULL)")
        val schema = JSONObject(File(schemaDir(), "39.json").readText()).getJSONObject("database").getJSONArray("entities")
        for (i in 0 until schema.length()) {
            val e = schema.getJSONObject(i)
            val table = e.getString("tableName")
            if (table !in userTables) continue
            exec(e.getString("createSql").replace("\${TABLE_NAME}", table))
            val idx = e.optJSONArray("indices") ?: JSONArray()
            for (j in 0 until idx.length()) exec(idx.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
        }
        exec("CREATE TABLE writes (tbl TEXT, op TEXT)")
        for (t in userTables) for (op in listOf("INSERT", "UPDATE", "DELETE")) {
            exec("CREATE TRIGGER ${t}_$op AFTER $op ON $t BEGIN INSERT INTO writes VALUES ('$t', '$op'); END")
        }
        exec("INSERT INTO profiles VALUES ($parent), ($other)")

        val context = mockk<Context>(relaxed = true)
        val db = mockk<OwnTVDatabase>()
        mockkStatic("androidx.room.RoomDatabaseKt")
        coEvery { db.withTransaction(any<suspend () -> Any?>()) } coAnswers { arg<suspend () -> Any?>(1).invoke() }
        store = MemoryStore()
        resolver = UserDataResolver(
            context, channels(), movies(), seriesDao(), profiles(),
            favorites, history, progress, order, members, sort,
            db, pendingStoreOverride = store,
        )
    }

    @After fun tearDown() {
        unmockkStatic("androidx.room.RoomDatabaseKt")
        c.close()
    }

    // ---------------------------------------------------------------- helpers

    protected fun schemaDir() = File("schemas/tv.own.owntv.core.database.OwnTVDatabase").takeIf(File::exists)
        ?: File("app/schemas/tv.own.owntv.core.database.OwnTVDatabase")

    protected fun daoSource(name: String) = (File("src/main/java/tv/own/owntv/core/database/dao/$name").takeIf(File::exists)
        ?: File("app/src/main/java/tv/own/owntv/core/database/dao/$name")).readText()

    /** The @Query text of [fn] in a DAO source, string literals joined, exactly as Room compiles it. */
    protected fun daoSql(file: String, fn: String): String {
        val text = daoSource(file)
        val at = text.indexOf("suspend fun $fn(")
        require(at > 0) { "$fn not in $file" }
        val block = text.substring(text.lastIndexOf("@Query(", at), at)
        return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(block).joinToString("") { it.groupValues[1] }
    }

    protected fun exec(sql: String) { c.createStatement().use { it.execute(sql) } }

    private val param = Regex(":(\\w+)")

    /** Room-style binding: a list parameter expands to one placeholder per element. */
    protected fun bind(sql: String, args: Map<String, Any?>): java.sql.PreparedStatement {
        val flat = ArrayList<Any?>()
        val text = param.replace(sql) { m ->
            when (val v = args.getValue(m.groupValues[1])) {
                is List<*> -> { flat.addAll(v); v.joinToString(",") { "?" } }
                else -> { flat.add(v); "?" }
            }
        }
        return c.prepareStatement(text).apply { flat.forEachIndexed { i, v -> setArg(i, v) } }
    }

    private fun java.sql.PreparedStatement.setArg(i: Int, v: Any?) {
        run {
            when (v) {
                is MediaType -> setString(i + 1, v.name)
                is Long -> setLong(i + 1, v)
                is Int -> setInt(i + 1, v)
                is String -> setString(i + 1, v)
                is Boolean -> setInt(i + 1, if (v) 1 else 0)
                null -> setObject(i + 1, null)
                else -> error("unsupported $v")
            }
        }
    }

    protected fun update(sql: String, args: Map<String, Any?>): Int = bind(sql, args).use { it.executeUpdate() }

    protected fun <T> query(sql: String, args: Map<String, Any?>, map: (ResultSet) -> T): List<T> =
        bind(sql, args).use { ps -> ps.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } } }

    protected fun lastId(): Long = c.createStatement().use { st -> st.executeQuery("SELECT last_insert_rowid()").use { it.next(); it.getLong(1) } }

    protected fun scalar(sql: String): Long = c.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getLong(1) } }

    protected fun writes(): Long = scalar("SELECT COUNT(*) FROM writes")
    protected fun resetWrites() = exec("DELETE FROM writes")

    protected fun content(table: String, rid: String?, name: String, id: Long? = null): Long {
        update("INSERT INTO $table (id, sourceId, remoteId, name) VALUES (:id, :s, :r, :n)", mapOf("id" to id, "s" to src, "r" to rid, "n" to name))
        return lastId()
    }

    protected fun episode(seriesId: Long, rid: String?, season: Int, ep: Int): Long {
        update("INSERT INTO episodes (seriesId, remoteId, seasonNumber, episodeNumber) VALUES (:s, :r, :a, :b)", mapOf("s" to seriesId, "r" to rid, "a" to season, "b" to ep))
        return lastId()
    }

    /** The provider re-lists a title under a new local id (the old row goes, a new one comes). */
    protected fun reissue(table: String, id: Long): Long {
        val (rid, name) = query("SELECT remoteId, name FROM $table WHERE id = :id", mapOf("id" to id)) { it.getString(1) to it.getString(2) }.single()
        exec("DELETE FROM $table WHERE id = $id")
        return content(table, rid, name)
    }

    protected data class P(val id: Long, val itemId: Long, val pos: Long, val dur: Long, val at: Long)
    protected data class H(val id: Long, val itemId: Long, val at: Long)

    protected fun progressRows(profile: Long = parent) = query("SELECT id, itemId, positionMs, durationMs, updatedAt FROM playback_progress WHERE profileId = :p ORDER BY itemId", mapOf("p" to profile)) {
        P(it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4), it.getLong(5))
    }

    protected fun historyRows(profile: Long = parent) = query("SELECT id, itemId, watchedAt FROM watch_history WHERE profileId = :p ORDER BY itemId", mapOf("p" to profile)) {
        H(it.getLong(1), it.getLong(2), it.getLong(3))
    }

    protected suspend fun save(item: Long, pos: Long, at: Long, dur: Long = 10_000, type: MediaType = MediaType.MOVIE, profile: Long = parent) =
        progress.save(PlaybackProgressEntity(profileId = profile, mediaType = type, itemId = item, positionMs = pos, durationMs = dur, updatedAt = at))

    protected suspend fun watch(item: Long, at: Long, type: MediaType = MediaType.MOVIE, profile: Long = parent) =
        history.record(WatchHistoryEntity(profileId = profile, mediaType = type, itemId = item, watchedAt = at))

    protected val entries = androidx.datastore.preferences.core.stringPreferencesKey("entries")

    /** The records waiting in the resolver's store (the same instance it writes). */
    protected suspend fun pending(): List<JSONObject> {
        val raw = store.data.first()[entries] ?: return emptyList()
        return JSONArray(raw).let { a -> List(a.length()) { a.getJSONObject(it) } }
    }

    /**
     * The resolver's pending store, in memory. DataStore's file store cannot replace its file on Windows (its atomic
     * rename fails once the file exists), so the JVM tests use the same DataStore contract without the file.
     */
    private class MemoryStore : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
        private val state = kotlinx.coroutines.flow.MutableStateFlow(androidx.datastore.preferences.core.emptyPreferences())
        private val lock = kotlinx.coroutines.sync.Mutex()
        override val data: Flow<androidx.datastore.preferences.core.Preferences> = state
        override suspend fun updateData(
            transform: suspend (t: androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
        ): androidx.datastore.preferences.core.Preferences = lock.lock().let {
            try { transform(state.value).also { state.value = it } } finally { lock.unlock() }
        }
    }

    // ---------------------------------------------------------------- the DAOs, on SQLite

    protected inner class History : HistoryDao {
        override suspend fun touch(profileId: Long, type: MediaType, itemId: Long, watchedAt: Long) =
            update(UserDataRelinkSql.H_TOUCH, mapOf("profileId" to profileId, "type" to type, "itemId" to itemId, "watchedAt" to watchedAt))
        override suspend fun insertIgnore(entry: WatchHistoryEntity): Long =
            if (update("INSERT OR IGNORE INTO watch_history (profileId, mediaType, itemId, watchedAt) VALUES (:p, :t, :i, :w)",
                    mapOf("p" to entry.profileId, "t" to entry.mediaType, "i" to entry.itemId, "w" to entry.watchedAt)) == 0) -1L else lastId()
        override suspend fun findKeyed(profileId: Long, type: MediaType, itemId: Long): KeyedRow? =
            query(UserDataRelinkSql.H_FIND, mapOf("profileId" to profileId, "type" to type, "itemId" to itemId)) { KeyedRow(it.getLong("id"), it.getLong("at")) }.firstOrNull()
        override suspend fun repointRow(rowId: Long, newItemId: Long) = update(UserDataRelinkSql.H_REPOINT, mapOf("rowId" to rowId, "newItemId" to newItemId))
        override suspend fun deleteRow(rowId: Long) = update(UserDataRelinkSql.H_DELETE_ROW, mapOf("rowId" to rowId))
        override suspend fun remove(profileId: Long, type: MediaType, itemId: Long) {
            update(daoSql("HistoryDao.kt", "remove"), mapOf("profileId" to profileId, "type" to type, "itemId" to itemId))
        }
        override suspend fun clear(profileId: Long) { update(daoSql("HistoryDao.kt", "clear"), mapOf("profileId" to profileId)) }
        override suspend fun clearType(profileId: Long, type: MediaType) { update(daoSql("HistoryDao.kt", "clearType"), mapOf("profileId" to profileId, "type" to type)) }
        override suspend fun exportRowsForSource(sourceId: Long): List<UserDataExportRow> = exportRows(daoSql("HistoryDao.kt", "exportRowsForSource"), sourceId)
        override suspend fun purgeSnapshotOrphan(profileId: Long, type: MediaType, itemId: Long) {
            update(daoSql("HistoryDao.kt", "purgeSnapshotOrphan"), mapOf("profileId" to profileId, "type" to type, "itemId" to itemId))
        }
        override fun count(profileId: Long, type: MediaType): Flow<Int> = TODO()
        override suspend fun mostRecentItemId(profileId: Long, type: MediaType): Long? = TODO()
        override suspend fun itemIdsOnce(profileId: Long, type: MediaType): List<Long> = TODO()
        override fun observeMostRecent(profileId: Long): Flow<WatchHistoryEntity?> = TODO()
        override suspend fun getAllOnce(): List<WatchHistoryEntity> = TODO()
        override suspend fun purgeOrphans() = TODO()
    }

    protected inner class Progress : ProgressDao {
        override suspend fun updateByKey(profileId: Long, type: MediaType, itemId: Long, positionMs: Long, durationMs: Long, updatedAt: Long) =
            update(UserDataRelinkSql.P_UPDATE_BY_KEY, mapOf("profileId" to profileId, "type" to type, "itemId" to itemId, "positionMs" to positionMs, "durationMs" to durationMs, "updatedAt" to updatedAt))
        override suspend fun insertIgnore(progress: PlaybackProgressEntity): Long =
            if (update("INSERT OR IGNORE INTO playback_progress (profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (:p, :t, :i, :a, :b, :u)",
                    mapOf("p" to progress.profileId, "t" to progress.mediaType, "i" to progress.itemId, "a" to progress.positionMs, "b" to progress.durationMs, "u" to progress.updatedAt)) == 0) -1L else lastId()
        override suspend fun findKeyed(profileId: Long, type: MediaType, itemId: Long): KeyedRow? =
            query(UserDataRelinkSql.P_FIND, mapOf("profileId" to profileId, "type" to type, "itemId" to itemId)) { KeyedRow(it.getLong("id"), it.getLong("at")) }.firstOrNull()
        override suspend fun repointRow(rowId: Long, newItemId: Long) = update(UserDataRelinkSql.P_REPOINT, mapOf("rowId" to rowId, "newItemId" to newItemId))
        override suspend fun deleteRow(rowId: Long) = update(UserDataRelinkSql.P_DELETE_ROW, mapOf("rowId" to rowId))
        override suspend fun get(profileId: Long, type: MediaType, itemId: Long): PlaybackProgressEntity? =
            query(daoSql("ProgressDao.kt", "get"), mapOf("profileId" to profileId, "type" to type, "itemId" to itemId)) {
                PlaybackProgressEntity(it.getLong("id"), it.getLong("profileId"), MediaType.valueOf(it.getString("mediaType")), it.getLong("itemId"), it.getLong("positionMs"), it.getLong("durationMs"), it.getLong("updatedAt"))
            }.firstOrNull()
        override suspend fun clear(profileId: Long, type: MediaType, itemId: Long) {
            update(daoSql("ProgressDao.kt", "clear"), mapOf("profileId" to profileId, "type" to type, "itemId" to itemId))
        }
        override suspend fun clearProfile(profileId: Long) { update(daoSql("ProgressDao.kt", "clearProfile"), mapOf("profileId" to profileId)) }
        override suspend fun clearProfileType(profileId: Long, type: MediaType) { update(daoSql("ProgressDao.kt", "clearProfileType"), mapOf("profileId" to profileId, "type" to type)) }
        override suspend fun exportRowsForSource(sourceId: Long): List<UserDataExportRow> = exportRows(daoSql("ProgressDao.kt", "exportRowsForSource"), sourceId)
        override suspend fun purgeSnapshotOrphan(profileId: Long, type: MediaType, itemId: Long) {
            update(daoSql("ProgressDao.kt", "purgeSnapshotOrphan"), mapOf("profileId" to profileId, "type" to type, "itemId" to itemId))
        }
        override fun observe(profileId: Long, type: MediaType, itemId: Long): Flow<PlaybackProgressEntity?> = TODO()
        override suspend fun getAllOnce(): List<PlaybackProgressEntity> = TODO()
        override suspend fun lastWatchedEpisodeId(profileId: Long, seriesId: Long): Long? = TODO()
        override fun observeSeriesEpisodeProgress(profileId: Long, seriesId: Long): Flow<List<PlaybackProgressEntity>> = TODO()
        override fun observeMovieProgress(profileId: Long): Flow<List<PlaybackProgressEntity>> = TODO()
        override suspend fun purgeOrphans() = TODO()
    }

    protected inner class Favorites : FavoriteDao {
        override suspend fun findKeyed(profileId: Long, type: MediaType, itemId: Long): KeyedRow? =
            query(tv.own.owntv.core.database.dao.UserDataRelinkSql.F_FIND, mapOf("profileId" to profileId, "type" to type, "itemId" to itemId)) { KeyedRow(it.getLong("id"), it.getLong("at")) }.firstOrNull()
        override suspend fun repointRow(rowId: Long, newItemId: Long) = update(tv.own.owntv.core.database.dao.UserDataRelinkSql.F_REPOINT, mapOf("rowId" to rowId, "newItemId" to newItemId))
        override suspend fun deleteRow(rowId: Long) = update(tv.own.owntv.core.database.dao.UserDataRelinkSql.F_DELETE_ROW, mapOf("rowId" to rowId))
        override suspend fun add(favorite: tv.own.owntv.core.database.entity.FavoriteEntity) {
            update("INSERT OR IGNORE INTO favorites (profileId, mediaType, itemId, addedAt) VALUES (:p, :t, :i, :a)",
                mapOf("p" to favorite.profileId, "t" to favorite.mediaType, "i" to favorite.itemId, "a" to favorite.addedAt))
        }
        override suspend fun remove(profileId: Long, type: MediaType, itemId: Long) {
            update(daoSql("FavoriteDao.kt", "remove"), mapOf("profileId" to profileId, "type" to type, "itemId" to itemId))
        }
        override suspend fun exportRowsForSource(sourceId: Long): List<UserDataExportRow> = exportRows(daoSql("FavoriteDao.kt", "exportRowsForSource"), sourceId)
        override suspend fun purgeSnapshotOrphan(profileId: Long, type: MediaType, itemId: Long) {
            update(daoSql("FavoriteDao.kt", "purgeSnapshotOrphan"), mapOf("profileId" to profileId, "type" to type, "itemId" to itemId))
        }
        override fun isFavorite(profileId: Long, type: MediaType, itemId: Long): Flow<Boolean> = TODO()
        override fun count(profileId: Long, type: MediaType): Flow<Int> = TODO()
        override fun observeFavoriteIds(profileId: Long, type: MediaType): Flow<List<Long>> = TODO()
        override suspend fun getAllOnce(): List<tv.own.owntv.core.database.entity.FavoriteEntity> = TODO()
        override suspend fun purgeOrphans() = TODO()
    }

    private fun positioned(table: String, p: Long, t: MediaType, ctx: String, item: Long, pos: Int) =
        update("INSERT OR REPLACE INTO $table (profileId, mediaType, contextKey, itemId, position) VALUES (:p, :t, :c, :i, :o)",
            mapOf("p" to p, "t" to t, "c" to ctx, "i" to item, "o" to pos))

    protected inner class Order : ContentOrderDao {
        override suspend fun findInContext(profileId: Long, type: MediaType, contextKey: String, itemId: Long) =
            query(tv.own.owntv.core.database.dao.UserDataRelinkSql.O_FIND, mapOf("profileId" to profileId, "type" to type, "contextKey" to contextKey, "itemId" to itemId)) {
                tv.own.owntv.core.database.dao.PositionedRow(it.getLong("id"), it.getInt("position"))
            }.firstOrNull()
        override suspend fun repointRow(rowId: Long, newItemId: Long) = update(tv.own.owntv.core.database.dao.UserDataRelinkSql.O_REPOINT, mapOf("rowId" to rowId, "newItemId" to newItemId))
        override suspend fun deleteRow(rowId: Long) = update(tv.own.owntv.core.database.dao.UserDataRelinkSql.O_DELETE_ROW, mapOf("rowId" to rowId))
        override suspend fun insertIgnore(row: tv.own.owntv.core.database.entity.ContentOrderEntity): Long =
            if (update("INSERT OR IGNORE INTO content_order (profileId, mediaType, contextKey, itemId, position) VALUES (:p, :t, :c, :i, :o)",
                    mapOf("p" to row.profileId, "t" to row.mediaType, "c" to row.contextKey, "i" to row.itemId, "o" to row.position)) == 0) -1L else lastId()
        override suspend fun insertAll(rows: List<tv.own.owntv.core.database.entity.ContentOrderEntity>) {
            rows.forEach { positioned("content_order", it.profileId, it.mediaType, it.contextKey, it.itemId, it.position) }
        }
        override suspend fun clearContext(profileId: Long, type: MediaType, contextKey: String) {
            update(daoSql("ContentOrderDao.kt", "clearContext"), mapOf("profileId" to profileId, "type" to type, "contextKey" to contextKey))
        }
        override suspend fun exportRowsForSource(sourceId: Long) = query(daoSql("ContentOrderDao.kt", "exportRowsForSource"), mapOf("sourceId" to sourceId)) { r ->
            tv.own.owntv.core.database.dao.ContentOrderExportRow(r.getLong("profileId"), MediaType.valueOf(r.getString("mediaType")), r.getLong("itemId"),
                r.getString("contextKey"), r.getInt("position"), r.getLong("sourceId"), r.getString("remoteId"), r.getString("name"))
        }
        override suspend fun purgeSnapshotOrphans(profileId: Long, type: MediaType, itemIds: List<Long>) {
            update(tv.own.owntv.core.database.dao.SnapshotPurgeSql.CONTENT_ORDER_ORPHANS, mapOf("profileId" to profileId, "type" to type, "itemIds" to itemIds))
        }
        override fun observeContextKeys(profileId: Long, type: MediaType): Flow<List<String>> = TODO()
        override suspend fun getAllOnce(): List<tv.own.owntv.core.database.entity.ContentOrderEntity> = TODO()
        override suspend fun purgeOrphans() = TODO()
    }

    protected inner class Members : CustomCategoryDao {
        override suspend fun findInContext(profileId: Long, type: MediaType, contextKey: String, itemId: Long) =
            query(tv.own.owntv.core.database.dao.UserDataRelinkSql.M_FIND, mapOf("profileId" to profileId, "type" to type, "contextKey" to contextKey, "itemId" to itemId)) {
                tv.own.owntv.core.database.dao.PositionedRow(it.getLong("id"), it.getInt("position"))
            }.firstOrNull()
        override suspend fun repointRow(rowId: Long, newItemId: Long) = update(tv.own.owntv.core.database.dao.UserDataRelinkSql.M_REPOINT, mapOf("rowId" to rowId, "newItemId" to newItemId))
        override suspend fun deleteRow(rowId: Long) = update(tv.own.owntv.core.database.dao.UserDataRelinkSql.M_DELETE_ROW, mapOf("rowId" to rowId))
        override suspend fun insertIgnore(row: tv.own.owntv.core.database.entity.CustomCategoryMemberEntity): Long =
            if (update("INSERT OR IGNORE INTO custom_category_members (profileId, mediaType, contextKey, itemId, position) VALUES (:p, :t, :c, :i, :o)",
                    mapOf("p" to row.profileId, "t" to row.mediaType, "c" to row.contextKey, "i" to row.itemId, "o" to row.position)) == 0) -1L else lastId()
        override suspend fun insertAll(rows: List<tv.own.owntv.core.database.entity.CustomCategoryMemberEntity>) {
            rows.forEach { positioned("custom_category_members", it.profileId, it.mediaType, it.contextKey, it.itemId, it.position) }
        }
        override suspend fun clearContext(profileId: Long, type: MediaType, contextKey: String) {
            update(daoSql("CustomCategoryDao.kt", "clearContext"), mapOf("profileId" to profileId, "type" to type, "contextKey" to contextKey))
        }
        override suspend fun maxPosition(profileId: Long, type: MediaType, contextKey: String): Int =
            query(daoSql("CustomCategoryDao.kt", "maxPosition"), mapOf("profileId" to profileId, "type" to type, "contextKey" to contextKey)) { it.getInt(1) }.single()
        override suspend fun deleteItem(profileId: Long, type: MediaType, contextKey: String, itemId: Long) {
            update(daoSql("CustomCategoryDao.kt", "deleteItem"), mapOf("profileId" to profileId, "type" to type, "contextKey" to contextKey, "itemId" to itemId))
        }
        override suspend fun exportRowsForSource(sourceId: Long) = query(daoSql("CustomCategoryDao.kt", "exportRowsForSource"), mapOf("sourceId" to sourceId)) { r ->
            tv.own.owntv.core.database.dao.CustomCategoryMemberExportRow(r.getLong("profileId"), MediaType.valueOf(r.getString("mediaType")), r.getLong("itemId"),
                r.getString("contextKey"), r.getInt("position"), r.getLong("sourceId"), r.getString("remoteId"), r.getString("name"))
        }
        override suspend fun purgeSnapshotOrphans(profileId: Long, type: MediaType, itemIds: List<Long>) {
            update(tv.own.owntv.core.database.dao.SnapshotPurgeSql.CUSTOM_CATEGORY_MEMBER_ORPHANS, mapOf("profileId" to profileId, "type" to type, "itemIds" to itemIds))
        }
        override fun observeContextKeys(profileId: Long, type: MediaType): Flow<List<String>> = TODO()
        override fun observeCountsByContexts(profileId: Long, type: MediaType, contextKeys: List<String>, sourceIds: List<Long>) = TODO()
        override suspend fun getAllOnce(): List<tv.own.owntv.core.database.entity.CustomCategoryMemberEntity> = TODO()
        override suspend fun stableItemKeys(profileId: Long, contextKey: String): List<String> = TODO()
        override suspend fun purgeOrphans() = TODO()
        override fun pagingChannels(profileId: Long, contextKey: String, sourceIds: List<Long>) = TODO()
        override fun pagingMovies(profileId: Long, contextKey: String, sourceIds: List<Long>) = TODO()
        override fun pagingSeries(profileId: Long, contextKey: String, sourceIds: List<Long>) = TODO()
        override fun countMembers(profileId: Long, type: MediaType, contextKey: String, sourceIds: List<Long>): Flow<Int> = TODO()
        override fun countMembersExcluding(profileId: Long, type: MediaType, contextKey: String, sourceIds: List<Long>, excludedCategoryIds: List<Long>): Flow<Int> = TODO()
        override suspend fun itemIds(profileId: Long, type: MediaType, contextKey: String): List<Long> = TODO()
        override suspend fun snapshotChannels(profileId: Long, contextKey: String, sourceIds: List<Long>, limit: Int) = TODO()
        override suspend fun snapshotMovies(profileId: Long, contextKey: String, sourceIds: List<Long>, limit: Int) = TODO()
        override suspend fun snapshotSeries(profileId: Long, contextKey: String, sourceIds: List<Long>, limit: Int) = TODO()
        override fun searchChannels(query: String, profileId: Long, contextKey: String, sourceIds: List<Long>) = TODO()
        override fun searchMovies(query: String, profileId: Long, contextKey: String, sourceIds: List<Long>) = TODO()
        override fun searchSeries(query: String, profileId: Long, contextKey: String, sourceIds: List<Long>) = TODO()
    }

    protected inner class Sort : SeriesSortOrderDao {
        override suspend fun get(profileId: Long, seriesId: Long) =
            query(tv.own.owntv.core.database.dao.UserDataRelinkSql.S_GET, mapOf("profileId" to profileId, "seriesId" to seriesId)) {
                tv.own.owntv.core.database.entity.SeriesSortOrderEntity(it.getLong("id"), it.getLong("profileId"), it.getLong("seriesId"), it.getInt("seasonsDescending") != 0, it.getInt("episodesDescending") != 0)
            }.firstOrNull()
        override suspend fun repointRow(rowId: Long, newSeriesId: Long) = update(tv.own.owntv.core.database.dao.UserDataRelinkSql.S_REPOINT, mapOf("rowId" to rowId, "newSeriesId" to newSeriesId))
        override suspend fun deleteRow(rowId: Long) = update(tv.own.owntv.core.database.dao.UserDataRelinkSql.S_DELETE_ROW, mapOf("rowId" to rowId))
        override suspend fun upsert(row: tv.own.owntv.core.database.entity.SeriesSortOrderEntity) {
            update("INSERT OR REPLACE INTO series_sort_order (id, profileId, seriesId, seasonsDescending, episodesDescending) VALUES (nullif(:id, 0), :p, :s, :a, :b)",
                mapOf("id" to row.id, "p" to row.profileId, "s" to row.seriesId, "a" to row.seasonsDescending, "b" to row.episodesDescending))
        }
        override suspend fun insertAll(rows: List<tv.own.owntv.core.database.entity.SeriesSortOrderEntity>) { rows.forEach { upsert(it) } }
        override suspend fun findRowId(profileId: Long, seriesId: Long): Long? =
            query(daoSql("SeriesSortOrderDao.kt", "findRowId"), mapOf("profileId" to profileId, "seriesId" to seriesId)) { it.getLong(1) }.firstOrNull()
        override suspend fun exportRowsForSource(sourceId: Long) = query(daoSql("SeriesSortOrderDao.kt", "exportRowsForSource"), mapOf("sourceId" to sourceId)) { r ->
            tv.own.owntv.core.database.dao.SeriesSortOrderExportRow(r.getLong("profileId"), r.getLong("seriesId"), r.getInt("seasonsDescending") != 0,
                r.getInt("episodesDescending") != 0, r.getLong("sourceId"), r.getString("remoteId"), r.getString("name"))
        }
        override suspend fun purgeSnapshotOrphan(profileId: Long, seriesId: Long) {
            update(daoSql("SeriesSortOrderDao.kt", "purgeSnapshotOrphan"), mapOf("profileId" to profileId, "seriesId" to seriesId))
        }
        override fun observe(profileId: Long, seriesId: Long): Flow<tv.own.owntv.core.database.entity.SeriesSortOrderEntity?> = TODO()
        override suspend fun getAllOnce(): List<tv.own.owntv.core.database.entity.SeriesSortOrderEntity> = TODO()
        override suspend fun purgeOrphans() = TODO()
    }

    protected fun exportRows(sql: String, sourceId: Long) = query(sql, mapOf("sourceId" to sourceId)) { r ->
        UserDataExportRow(
            r.getLong("profileId"), MediaType.valueOf(r.getString("mediaType")), r.getLong("itemId"), r.getLong("sourceId"),
            r.getString("remoteId"), r.getString("name"), r.getString("seriesRemoteId"), r.getString("seriesName"),
            r.getObject("seasonNumber")?.let { (it as Number).toInt() }, r.getObject("episodeNumber")?.let { (it as Number).toInt() },
            r.getLong("at"), r.getLong("positionMs"), r.getLong("durationMs"),
        )
    }

    // ---------------------------------------------------------------- content lookups and profiles (mocks over SQLite)

    protected data class Row(val id: Long, val sourceId: Long, val remoteId: String?, val name: String)

    protected fun rowOf(table: String, where: String, args: Map<String, Any?>) =
        query("SELECT id, sourceId, remoteId, name FROM $table WHERE $where LIMIT 1", args) { Row(it.getLong(1), it.getLong(2), it.getString(3), it.getString(4)) }.firstOrNull()

    protected fun channels(): ChannelDao = mockk<ChannelDao>().also { d ->
        fun e(r: Row?) = r?.let { x -> mockk<ChannelEntity> { every { id } returns x.id; every { sourceId } returns x.sourceId; every { remoteId } returns x.remoteId; every { name } returns x.name } }
        coEvery { d.getById(any()) } answers { e(rowOf("channels", "id = :i", mapOf("i" to firstArg<Long>()))) }
        coEvery { d.findByRemote(any(), any()) } answers { e(rowOf("channels", "sourceId = :s AND remoteId = :r", mapOf("s" to firstArg<Long>(), "r" to secondArg<String>()))) }
        coEvery { d.findByName(any(), any()) } answers { e(rowOf("channels", "sourceId = :s AND name = :n", mapOf("s" to firstArg<Long>(), "n" to secondArg<String>()))) }
    }

    protected fun movies(): MovieDao = mockk<MovieDao>().also { d ->
        fun e(r: Row?) = r?.let { x -> mockk<MovieEntity> { every { id } returns x.id; every { sourceId } returns x.sourceId; every { remoteId } returns x.remoteId; every { name } returns x.name } }
        coEvery { d.getById(any()) } answers { e(rowOf("movies", "id = :i", mapOf("i" to firstArg<Long>()))) }
        coEvery { d.findByRemote(any(), any()) } coAnswers {
            duringLookup?.let { duringLookup = null; it() }
            e(rowOf("movies", "sourceId = :s AND remoteId = :r ORDER BY id DESC", mapOf("s" to firstArg<Long>(), "r" to secondArg<String>())))
        }
        coEvery { d.findByName(any(), any()) } answers { e(rowOf("movies", "sourceId = :s AND name = :n", mapOf("s" to firstArg<Long>(), "n" to secondArg<String>()))) }
    }

    protected fun seriesDao(): SeriesDao = mockk<SeriesDao>().also { d ->
        fun s(r: Row?) = r?.let { x -> mockk<SeriesEntity> { every { id } returns x.id; every { sourceId } returns x.sourceId; every { remoteId } returns x.remoteId; every { name } returns x.name } }
        fun ep(where: String, args: Map<String, Any?>) = query("SELECT id, seriesId, remoteId, seasonNumber, episodeNumber FROM episodes WHERE $where LIMIT 1", args) { r ->
            mockk<EpisodeEntity> { every { id } returns r.getLong(1); every { seriesId } returns r.getLong(2); every { remoteId } returns r.getString(3); every { seasonNumber } returns r.getInt(4); every { episodeNumber } returns r.getInt(5) }
        }.firstOrNull()
        coEvery { d.getSeriesById(any()) } answers { s(rowOf("series", "id = :i", mapOf("i" to firstArg<Long>()))) }
        coEvery { d.findSeriesByRemote(any(), any()) } answers { s(rowOf("series", "sourceId = :s AND remoteId = :r", mapOf("s" to firstArg<Long>(), "r" to secondArg<String>()))) }
        coEvery { d.findSeriesByName(any(), any()) } answers { s(rowOf("series", "sourceId = :s AND name = :n", mapOf("s" to firstArg<Long>(), "n" to secondArg<String>()))) }
        coEvery { d.getEpisodeById(any()) } answers { ep("id = :i", mapOf("i" to firstArg<Long>())) }
        coEvery { d.findEpisodeByRemote(any(), any()) } answers { ep("seriesId = :s AND remoteId = :r", mapOf("s" to firstArg<Long>(), "r" to secondArg<String>())) }
        coEvery { d.findEpisodeByNumber(any(), any(), any()) } answers { ep("seriesId = :s AND seasonNumber = :a AND episodeNumber = :b", mapOf("s" to firstArg<Long>(), "a" to secondArg<Int>(), "b" to thirdArg<Int>())) }
    }

    protected fun profiles(): ProfileDao = mockk<ProfileDao>().also { d ->
        fun p(id: Long) = mockk<ProfileEntity> { every { this@mockk.id } returns id }
        coEvery { d.getById(any()) } answers { query("SELECT id FROM profiles WHERE id = :i", mapOf("i" to firstArg<Long>())) { p(it.getLong(1)) }.firstOrNull() }
        coEvery { d.getAllOnce() } answers { query("SELECT id FROM profiles ORDER BY id", emptyMap()) { p(it.getLong(1)) } }
    }
}
