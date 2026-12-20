package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Query
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity

/** A watched item of one profile: what Ask AI's on-device personalization reads (never leaves the device). */
data class AskAiWatchedRow(
    val mediaType: String,
    val itemId: Long,
    val watchedAt: Long,
    val positionMs: Long?,
    val durationMs: Long?,
)

/**
 * Read-only queries for Ask AI picks: candidates from a few categories (newest additions and a seeded sample, so the
 * same question does not always read the same rows) and one profile's own viewing. Every query is bounded by LIMIT
 * and uses the category and profile indexes.
 */
@Dao
interface AskAiRecommendDao {
    @Query(
        "SELECT * FROM movies WHERE categoryId IN (:categoryIds) AND COALESCE(parsedYear, year, 0) BETWEEN :fromYear AND :toYear " +
            "ORDER BY addedAt DESC LIMIT :limit",
    )
    suspend fun newestMovies(categoryIds: List<Long>, fromYear: Int, toYear: Int, limit: Int): List<MovieEntity>

    @Query(
        "SELECT * FROM movies WHERE categoryId IN (:categoryIds) AND COALESCE(parsedYear, year, 0) BETWEEN :fromYear AND :toYear " +
            "AND rating >= :minRating AND rating <= :maxRating ORDER BY (id * :seed) % 100003 LIMIT :limit",
    )
    suspend fun sampleMovies(categoryIds: List<Long>, fromYear: Int, toYear: Int, minRating: Double, maxRating: Double, seed: Long, limit: Int): List<MovieEntity>

    @Query(
        "SELECT * FROM series WHERE categoryId IN (:categoryIds) AND COALESCE(parsedYear, year, 0) BETWEEN :fromYear AND :toYear " +
            "ORDER BY addedAt DESC LIMIT :limit",
    )
    suspend fun newestSeries(categoryIds: List<Long>, fromYear: Int, toYear: Int, limit: Int): List<SeriesEntity>

    @Query(
        "SELECT * FROM series WHERE categoryId IN (:categoryIds) AND COALESCE(parsedYear, year, 0) BETWEEN :fromYear AND :toYear " +
            "AND rating >= :minRating AND rating <= :maxRating ORDER BY (id * :seed) % 100003 LIMIT :limit",
    )
    suspend fun sampleSeries(categoryIds: List<Long>, fromYear: Int, toYear: Int, minRating: Double, maxRating: Double, seed: Long, limit: Int): List<SeriesEntity>

    /** The profile's movies and series, newest first; an episode counts as its series. */
    @Query(
        "SELECT h.mediaType AS mediaType, " +
            "CASE WHEN h.mediaType = 'EPISODE' THEN (SELECT e.seriesId FROM episodes e WHERE e.id = h.itemId) ELSE h.itemId END AS itemId, " +
            "h.watchedAt AS watchedAt, p.positionMs AS positionMs, p.durationMs AS durationMs " +
            "FROM watch_history h LEFT JOIN playback_progress p " +
            "ON p.profileId = h.profileId AND p.mediaType = h.mediaType AND p.itemId = h.itemId " +
            "WHERE h.profileId = :profileId AND h.mediaType IN ('MOVIE', 'SERIES', 'EPISODE') " +
            "ORDER BY h.watchedAt DESC LIMIT :limit",
    )
    suspend fun watched(profileId: Long, limit: Int): List<AskAiWatchedRow>

    @Query("SELECT itemId FROM favorites WHERE profileId = :profileId AND mediaType = :type ORDER BY addedAt DESC LIMIT :limit")
    suspend fun favoriteIds(profileId: Long, type: String, limit: Int): List<Long>

    @Query("SELECT * FROM movies WHERE id IN (:ids)")
    suspend fun movies(ids: List<Long>): List<MovieEntity>

    @Query("SELECT * FROM series WHERE id IN (:ids)")
    suspend fun series(ids: List<Long>): List<SeriesEntity>
}
