package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.model.MediaType

/** Resume positions for VOD and episodes (per profile). */
@Dao
interface ProgressDao : KeyedRows {
    /**
     * One row per (profile, type, item): updates the position on the existing row, or adds the row. Phase 10O: it used
     * to be `INSERT OR REPLACE`, a delete plus an insert that gave the row a new id on every save.
     */
    @Transaction
    suspend fun save(progress: PlaybackProgressEntity) {
        if (updateByKey(progress.profileId, progress.mediaType, progress.itemId, progress.positionMs, progress.durationMs, progress.updatedAt) == 0) {
            insertIgnore(progress.copy(id = 0))
        }
    }

    @Query(UserDataRelinkSql.P_UPDATE_BY_KEY)
    suspend fun updateByKey(profileId: Long, type: MediaType, itemId: Long, positionMs: Long, durationMs: Long, updatedAt: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(progress: PlaybackProgressEntity): Long

    @Query(UserDataRelinkSql.P_FIND)
    override suspend fun findKeyed(profileId: Long, type: MediaType, itemId: Long): KeyedRow?

    @Query(UserDataRelinkSql.P_REPOINT)
    override suspend fun repointRow(rowId: Long, newItemId: Long): Int

    @Query(UserDataRelinkSql.P_DELETE_ROW)
    override suspend fun deleteRow(rowId: Long): Int

    /** Re-sync: moves the row to the item's new id without writing its values (see [relinkByKey]). */
    @Transaction
    suspend fun relinkItem(profileId: Long, type: MediaType, oldItemId: Long, newItemId: Long): RelinkOutcome =
        relinkByKey(profileId, type, oldItemId, newItemId)

    /**
     * A resume point kept aside while its content was missing: added if the item has no row, applied only if it is
     * strictly newer (by `updatedAt`, never by position) than the row there. An equal time keeps the existing row.
     */
    @Transaction
    suspend fun saveIfNewer(progress: PlaybackProgressEntity): Boolean {
        val current = findKeyed(progress.profileId, progress.mediaType, progress.itemId)
        return when {
            current == null -> insertIgnore(progress.copy(id = 0)) != -1L
            progress.updatedAt > current.at ->
                updateByKey(progress.profileId, progress.mediaType, progress.itemId, progress.positionMs, progress.durationMs, progress.updatedAt) > 0
            else -> false
        }
    }

    @Query("SELECT * FROM playback_progress WHERE profileId = :profileId AND mediaType = :type AND itemId = :itemId")
    fun observe(profileId: Long, type: MediaType, itemId: Long): Flow<PlaybackProgressEntity?>

    @Query("SELECT * FROM playback_progress WHERE profileId = :profileId AND mediaType = :type AND itemId = :itemId")
    suspend fun get(profileId: Long, type: MediaType, itemId: Long): PlaybackProgressEntity?

    @Query("DELETE FROM playback_progress WHERE profileId = :profileId AND mediaType = :type AND itemId = :itemId")
    suspend fun clear(profileId: Long, type: MediaType, itemId: Long)

    /** Wipe all resume positions for a profile — drives "Clear watch history" (so Home's continue-watching empties). */
    @Query("DELETE FROM playback_progress WHERE profileId = :profileId")
    suspend fun clearProfile(profileId: Long)

    /** Wipe resume positions for one media type (MOVIE / EPISODE) for a profile. */
    @Query("DELETE FROM playback_progress WHERE profileId = :profileId AND mediaType = :type")
    suspend fun clearProfileType(profileId: Long, type: MediaType)

    /** Everything, for Backup & Restore. */
    @Query("SELECT * FROM playback_progress")
    suspend fun getAllOnce(): List<PlaybackProgressEntity>

    /** User-data rows tied to one source, already joined to stable content keys for fast re-sync snapshots. */
    @Query(
        "SELECT p.profileId AS profileId, p.mediaType AS mediaType, p.itemId AS itemId, " +
            "COALESCE(c.sourceId, m.sourceId, s.sourceId, episodeSeries.sourceId) AS sourceId, " +
            "COALESCE(c.remoteId, m.remoteId, s.remoteId, e.remoteId) AS remoteId, " +
            "COALESCE(c.name, m.name, s.name) AS name, " +
            "episodeSeries.remoteId AS seriesRemoteId, episodeSeries.name AS seriesName, " +
            "e.seasonNumber AS seasonNumber, e.episodeNumber AS episodeNumber, " +
            "p.updatedAt AS at, p.positionMs AS positionMs, p.durationMs AS durationMs " +
            "FROM playback_progress p " +
            "LEFT JOIN channels c ON p.mediaType = 'LIVE' AND p.itemId = c.id " +
            "LEFT JOIN movies m ON p.mediaType = 'MOVIE' AND p.itemId = m.id " +
            "LEFT JOIN series s ON p.mediaType = 'SERIES' AND p.itemId = s.id " +
            "LEFT JOIN episodes e ON p.mediaType = 'EPISODE' AND p.itemId = e.id " +
            "LEFT JOIN series episodeSeries ON e.seriesId = episodeSeries.id " +
            "WHERE c.sourceId = :sourceId OR m.sourceId = :sourceId OR s.sourceId = :sourceId OR episodeSeries.sourceId = :sourceId",
    )
    suspend fun exportRowsForSource(sourceId: Long): List<UserDataExportRow>

    @Query(
        "DELETE FROM playback_progress WHERE profileId = :profileId AND mediaType = :type AND itemId = :itemId AND (" +
            "(:type = 'LIVE'   AND itemId NOT IN (SELECT id FROM channels)) OR " +
            "(:type = 'MOVIE'  AND itemId NOT IN (SELECT id FROM movies))   OR " +
            "(:type = 'SERIES' AND itemId NOT IN (SELECT id FROM series))" +
            ")",
    )
    suspend fun purgeSnapshotOrphan(profileId: Long, type: MediaType, itemId: Long)

    /** The episode most recently watched in [seriesId] (by this profile), or null — so opening a show can
     *  jump straight to where you left off instead of episode 1. */
    @Query(
        "SELECT itemId FROM playback_progress " +
            "WHERE profileId = :profileId AND mediaType = 'EPISODE' " +
            "AND itemId IN (SELECT id FROM episodes WHERE seriesId = :seriesId) " +
            "ORDER BY updatedAt DESC LIMIT 1",
    )
    suspend fun lastWatchedEpisodeId(profileId: Long, seriesId: Long): Long?

    /** All episode resume positions for one series (this profile), reactively — drives the Series screen's
     *  per-episode watched/progress indicators, season "watched/total" counts, the "Hide watched" filter,
     *  and the "Next up" card. */
    @Query(
        "SELECT * FROM playback_progress WHERE profileId = :profileId AND mediaType = 'EPISODE' " +
            "AND itemId IN (SELECT id FROM episodes WHERE seriesId = :seriesId)",
    )
    fun observeSeriesEpisodeProgress(profileId: Long, seriesId: Long): Flow<List<PlaybackProgressEntity>>

    /** All movie resume positions for this profile, reactively — drives the Movies grid/list
     *  per-item watched (✓) and in-progress bar indicators. Progress rows exist only for movies the
     *  user has actually started/finished, so this set is small (not the full catalogue). */
    @Query("SELECT * FROM playback_progress WHERE profileId = :profileId AND mediaType = 'MOVIE'")
    fun observeMovieProgress(profileId: Long): Flow<List<PlaybackProgressEntity>>

    /**
     * Drops resume positions orphaned by a re-sync (see FavoriteDao.purgeOrphans). Episodes are
     * excluded — they load lazily, so episode progress is kept and re-attached when the show opens.
     */
    @Query(
        "DELETE FROM playback_progress WHERE " +
            "(mediaType = 'LIVE'   AND itemId NOT IN (SELECT id FROM channels)) OR " +
            "(mediaType = 'MOVIE'  AND itemId NOT IN (SELECT id FROM movies))   OR " +
            "(mediaType = 'SERIES' AND itemId NOT IN (SELECT id FROM series))",
    )
    suspend fun purgeOrphans()
}
