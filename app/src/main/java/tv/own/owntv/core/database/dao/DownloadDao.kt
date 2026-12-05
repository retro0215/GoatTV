package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.model.DownloadStatus

/** Downloads (movies & series episodes only), per profile. */
@Dao
interface DownloadDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(download: DownloadEntity): Long

    @Delete
    suspend fun delete(download: DownloadEntity)

    @Query("SELECT * FROM downloads WHERE id = :id")
    suspend fun getById(id: Long): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE profileId = :profileId ORDER BY createdAt DESC")
    fun observeForProfile(profileId: Long): Flow<List<DownloadEntity>>

    /** Episode downloads belonging to one series (for the series poster-panel aggregate status strip). */
    @Query(
        "SELECT d.* FROM downloads d INNER JOIN episodes e ON e.id = d.itemId " +
            "WHERE d.mediaType = 'EPISODE' AND e.seriesId = :seriesId",
    )
    fun observeForSeries(seriesId: Long): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE status = :status ORDER BY createdAt ASC")
    suspend fun byStatus(status: DownloadStatus): List<DownloadEntity>

    /**
     * The download queue, oldest first. RUNNING counts as pending: a row is only left in that state
     * when the process died mid-transfer, and it resumes from the partial file.
     */
    @Query("SELECT * FROM downloads WHERE status IN ('QUEUED', 'RUNNING') ORDER BY createdAt ASC")
    suspend fun pending(): List<DownloadEntity>

    /** STORAGE-004: every download row of one profile (its files are cleaned up when the profile is deleted). */
    @Query("SELECT * FROM downloads WHERE profileId = :profileId")
    suspend fun forProfile(profileId: Long): List<DownloadEntity>

    /** STORAGE-004: every file path any download row still owns (any profile, any status). */
    @Query("SELECT filePath FROM downloads WHERE filePath IS NOT NULL")
    suspend fun ownedFilePaths(): List<String>

    /** Other rows (other profiles) whose download is the same file — the same title saves to the same path. */
    @Query("SELECT * FROM downloads WHERE filePath = :path AND id != :exceptId")
    suspend fun othersAtPath(path: String, exceptId: Long): List<DownloadEntity>

    @Query("SELECT COUNT(*) FROM downloads WHERE profileId = :profileId")
    fun count(profileId: Long): Flow<Int>

    @Query("UPDATE downloads SET status = :status, downloadedBytes = :downloaded, totalBytes = :total, updatedAt = :timestamp WHERE id = :id")
    suspend fun updateProgress(id: Long, status: DownloadStatus, downloaded: Long, total: Long, timestamp: Long)
}
