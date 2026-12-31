package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.model.MediaType

/** Write side of watch history; the recently-watched content rows live in the content DAOs (joins). */
@Dao
interface HistoryDao : KeyedRows {
    /** Phase 10O Stage 6A: this profile's watched item ids of [type] (for rail counts that leave hidden titles out). */
    @Query("SELECT itemId FROM watch_history WHERE profileId = :profileId AND mediaType = :type")
    suspend fun itemIdsOnce(profileId: Long, type: tv.own.owntv.core.model.MediaType): List<Long>

    /**
     * One row per (profile, type, item): sets `watchedAt` on the existing row, or adds the row. Phase 10O: it used to
     * be `INSERT OR REPLACE`, a delete plus an insert that gave the row a new id on every watch.
     */
    @Transaction
    suspend fun record(entry: WatchHistoryEntity) {
        // WP-D: a profile with "Save watch history" off keeps no new History entry (one check for every writer).
        if (!tv.own.owntv.core.history.WatchHistoryPolicy.records(entry.profileId)) return
        if (touch(entry.profileId, entry.mediaType, entry.itemId, entry.watchedAt) == 0) insertIgnore(entry.copy(id = 0))
    }

    @Query(UserDataRelinkSql.H_TOUCH)
    suspend fun touch(profileId: Long, type: MediaType, itemId: Long, watchedAt: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entry: WatchHistoryEntity): Long

    @Query(UserDataRelinkSql.H_FIND)
    override suspend fun findKeyed(profileId: Long, type: MediaType, itemId: Long): KeyedRow?

    @Query(UserDataRelinkSql.H_REPOINT)
    override suspend fun repointRow(rowId: Long, newItemId: Long): Int

    @Query(UserDataRelinkSql.H_DELETE_ROW)
    override suspend fun deleteRow(rowId: Long): Int

    /** Re-sync: moves the row to the item's new id without writing its values (see [relinkByKey]). */
    @Transaction
    suspend fun relinkItem(profileId: Long, type: MediaType, oldItemId: Long, newItemId: Long): RelinkOutcome =
        relinkByKey(profileId, type, oldItemId, newItemId)

    /**
     * A record kept aside while its content was missing: added if the item has no row, applied only if it is strictly
     * newer than the row there. An equal time keeps the existing row. Returns whether anything was written.
     */
    @Transaction
    suspend fun recordIfNewer(entry: WatchHistoryEntity): Boolean {
        val current = findKeyed(entry.profileId, entry.mediaType, entry.itemId)
        return when {
            current == null -> insertIgnore(entry.copy(id = 0)) != -1L
            entry.watchedAt > current.at -> touch(entry.profileId, entry.mediaType, entry.itemId, entry.watchedAt) > 0
            else -> false
        }
    }

    @Query("DELETE FROM watch_history WHERE profileId = :profileId AND mediaType = :type AND itemId = :itemId")
    suspend fun remove(profileId: Long, type: MediaType, itemId: Long)

    @Query("DELETE FROM watch_history WHERE profileId = :profileId")
    suspend fun clear(profileId: Long)

    /** Clear just one media type (Live / Movie / Series) for a profile. */
    @Query("DELETE FROM watch_history WHERE profileId = :profileId AND mediaType = :type")
    suspend fun clearType(profileId: Long, type: MediaType)

    @Query("SELECT COUNT(*) FROM watch_history WHERE profileId = :profileId AND mediaType = :type")
    fun count(profileId: Long, type: MediaType): Flow<Int>

    /** The single most-recently-watched item (any type) — drives the top-bar Continue chip. */
    /** The most recently watched item of [type] for [profileId] (live: the channel id), or null. */
    @Query("SELECT itemId FROM watch_history WHERE profileId = :profileId AND mediaType = :type ORDER BY watchedAt DESC LIMIT 1")
    suspend fun mostRecentItemId(profileId: Long, type: MediaType): Long?

    @Query("SELECT * FROM watch_history WHERE profileId = :profileId ORDER BY watchedAt DESC LIMIT 1")
    fun observeMostRecent(profileId: Long): Flow<WatchHistoryEntity?>

    /** Everything, for Backup & Restore. */
    @Query("SELECT * FROM watch_history")
    suspend fun getAllOnce(): List<WatchHistoryEntity>

    /** User-data rows tied to one source, already joined to stable content keys for fast re-sync snapshots. */
    @Query(
        "SELECT h.profileId AS profileId, h.mediaType AS mediaType, h.itemId AS itemId, " +
            "COALESCE(c.sourceId, m.sourceId, s.sourceId, episodeSeries.sourceId) AS sourceId, " +
            "COALESCE(c.remoteId, m.remoteId, s.remoteId, e.remoteId) AS remoteId, " +
            "COALESCE(c.name, m.name, s.name) AS name, " +
            "episodeSeries.remoteId AS seriesRemoteId, episodeSeries.name AS seriesName, " +
            "e.seasonNumber AS seasonNumber, e.episodeNumber AS episodeNumber, " +
            "h.watchedAt AS at, 0 AS positionMs, 0 AS durationMs " +
            "FROM watch_history h " +
            "LEFT JOIN channels c ON h.mediaType = 'LIVE' AND h.itemId = c.id " +
            "LEFT JOIN movies m ON h.mediaType = 'MOVIE' AND h.itemId = m.id " +
            "LEFT JOIN series s ON h.mediaType = 'SERIES' AND h.itemId = s.id " +
            "LEFT JOIN episodes e ON h.mediaType = 'EPISODE' AND h.itemId = e.id " +
            "LEFT JOIN series episodeSeries ON e.seriesId = episodeSeries.id " +
            "WHERE c.sourceId = :sourceId OR m.sourceId = :sourceId OR s.sourceId = :sourceId OR episodeSeries.sourceId = :sourceId",
    )
    suspend fun exportRowsForSource(sourceId: Long): List<UserDataExportRow>

    @Query(
        "DELETE FROM watch_history WHERE profileId = :profileId AND mediaType = :type AND itemId = :itemId AND (" +
            "(:type = 'LIVE'   AND itemId NOT IN (SELECT id FROM channels)) OR " +
            "(:type = 'MOVIE'  AND itemId NOT IN (SELECT id FROM movies))   OR " +
            "(:type = 'SERIES' AND itemId NOT IN (SELECT id FROM series))" +
            ")",
    )
    suspend fun purgeSnapshotOrphan(profileId: Long, type: MediaType, itemId: Long)

    /** Drops history rows orphaned by a re-sync (see FavoriteDao.purgeOrphans); episodes excluded. */
    @Query(
        "DELETE FROM watch_history WHERE " +
            "(mediaType = 'LIVE'   AND itemId NOT IN (SELECT id FROM channels)) OR " +
            "(mediaType = 'MOVIE'  AND itemId NOT IN (SELECT id FROM movies))   OR " +
            "(mediaType = 'SERIES' AND itemId NOT IN (SELECT id FROM series))",
    )
    suspend fun purgeOrphans()
}
