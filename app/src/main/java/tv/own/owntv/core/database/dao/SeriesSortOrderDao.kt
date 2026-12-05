package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.entity.SeriesSortOrderEntity

/**
 * Per-profile, per-series season/episode presentation order. See [SeriesSortOrderEntity] — a series
 * with no row simply uses the defaults, so this table stays tiny.
 */
@Dao
interface SeriesSortOrderDao {
    @Query(UserDataRelinkSql.S_GET)
    suspend fun get(profileId: Long, seriesId: Long): SeriesSortOrderEntity?

    @Query(UserDataRelinkSql.S_REPOINT)
    suspend fun repointRow(rowId: Long, newSeriesId: Long): Int

    @Query(UserDataRelinkSql.S_DELETE_ROW)
    suspend fun deleteRow(rowId: Long): Int

    /**
     * Phase 10O re-sync: moves the series' sort row to its new id, never writing the values from before the sync. If
     * the new id already has a row (chosen meanwhile), it is kept and the old one removed.
     */
    @Transaction
    suspend fun relinkSeries(profileId: Long, oldSeriesId: Long, newSeriesId: Long): RelinkOutcome {
        val old = findRowId(profileId, oldSeriesId) ?: return RelinkOutcome.GONE
        if (oldSeriesId == newSeriesId) return RelinkOutcome.UNCHANGED
        if (findRowId(profileId, newSeriesId) == null) {
            repointRow(old, newSeriesId)
            return RelinkOutcome.REPOINTED
        }
        deleteRow(old)
        return RelinkOutcome.KEPT_TARGET
    }

    /** A sort kept while its series was missing: written only if the series has no row now. */
    @Transaction
    suspend fun setOrderIfAbsent(profileId: Long, seriesId: Long, seasonsDescending: Boolean, episodesDescending: Boolean): Boolean {
        if (findRowId(profileId, seriesId) != null) return false
        setOrder(profileId, seriesId, seasonsDescending, episodesDescending)
        return true
    }

    /** The one row for a series, or null when the user has never changed it. */
    @Query("SELECT * FROM series_sort_order WHERE profileId = :profileId AND seriesId = :seriesId")
    fun observe(profileId: Long, seriesId: Long): Flow<SeriesSortOrderEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: SeriesSortOrderEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<SeriesSortOrderEntity>)

    /** The row id for a series, or null when the user has never changed it. */
    @Query("SELECT id FROM series_sort_order WHERE profileId = :profileId AND seriesId = :seriesId LIMIT 1")
    suspend fun findRowId(profileId: Long, seriesId: Long): Long?

    /**
     * Sets both orders in one write. REPLACE on the unique (profileId, seriesId) index would mint a
     * new autoGenerate id each time, so the existing row's id is carried over when there is one.
     *
     * Done as a lookup + REPLACE rather than an `ON CONFLICT … DO UPDATE` upsert on purpose: SQLite
     * only learned that syntax in 3.24 (API 30), and minSdk here is 26 — the statement failed to
     * compile with `near "ON": syntax error` on every older device.
     */
    @Transaction
    suspend fun setOrder(profileId: Long, seriesId: Long, seasonsDescending: Boolean, episodesDescending: Boolean) {
        upsert(
            SeriesSortOrderEntity(
                id = findRowId(profileId, seriesId) ?: 0L,
                profileId = profileId,
                seriesId = seriesId,
                seasonsDescending = seasonsDescending,
                episodesDescending = episodesDescending,
            ),
        )
    }

    /** Everything, for Backup & Restore / re-sync snapshotting. */
    @Query("SELECT * FROM series_sort_order")
    suspend fun getAllOnce(): List<SeriesSortOrderEntity>

    /**
     * Sort rows for one source joined to their series' stable identity — the per-source re-sync
     * snapshot, mirroring [ContentOrderDao.exportRowsForSource].
     */
    @Query(
        "SELECT o.profileId AS profileId, o.seriesId AS seriesId, " +
            "o.seasonsDescending AS seasonsDescending, o.episodesDescending AS episodesDescending, " +
            "s.sourceId AS sourceId, s.remoteId AS remoteId, s.name AS name " +
            "FROM series_sort_order o JOIN series s ON o.seriesId = s.id WHERE s.sourceId = :sourceId",
    )
    suspend fun exportRowsForSource(sourceId: Long): List<SeriesSortOrderExportRow>

    /** Snapshot-scoped orphan drop, mirroring FavoriteDao.purgeSnapshotOrphan. */
    @Query(
        "DELETE FROM series_sort_order WHERE profileId = :profileId AND seriesId = :seriesId " +
            "AND seriesId NOT IN (SELECT id FROM series)",
    )
    suspend fun purgeSnapshotOrphan(profileId: Long, seriesId: Long)

    /** Drops rows whose series no longer exists, after a re-sync relink. Mirrors FavoriteDao.purgeOrphans. */
    @Query("DELETE FROM series_sort_order WHERE seriesId NOT IN (SELECT id FROM series)")
    suspend fun purgeOrphans()
}

/**
 * One sort row joined to its series' stable identity, for the per-source re-sync snapshot
 * ([SeriesSortOrderDao.exportRowsForSource]). Mirrors [ContentOrderExportRow]; there is no
 * mediaType because these rows only ever cover series.
 */
data class SeriesSortOrderExportRow(
    val profileId: Long,
    val seriesId: Long,
    val seasonsDescending: Boolean,
    val episodesDescending: Boolean,
    val sourceId: Long,
    val remoteId: String?,
    val name: String?,
)
