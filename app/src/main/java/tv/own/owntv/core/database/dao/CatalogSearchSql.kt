package tv.own.owntv.core.database.dao

/**
 * PERF-012: the SQL of the Movies and Series "All" folder searches, shared by the DAO annotations and the equivalence
 * tests so both run the very same text.
 *
 * Room's paging source counts a search as `SELECT COUNT(*) FROM ( <the whole sorted query> )`. SQLite cannot flatten a
 * subquery with ORDER BY under an aggregate, so it built every `SELECT *` row in name order just to count them (about
 * 30 to 650 ms on a 170k-title synthetic library). The direct count below has the identical WHERE, so the identical
 * number, and is answered from index_movies_sourceId_name / index_series_sourceId_name alone.
 *
 * The page query is, character for character, the one Room runs (`SELECT * FROM ( <sql> ) LIMIT n OFFSET m`), so the
 * planner sees the same query and the rows, their order (ties included) and the paging boundaries cannot change. The
 * match is still the substring `LIKE '%q%'` (ASCII case-insensitive, `%` and `_` as typed): never a prefix/FTS match.
 */
object CatalogSearchSql {
    const val MOVIES_ALL_WHERE = "sourceId IN (:sourceIds) AND name LIKE '%' || :query || '%'"
    const val MOVIES_ALL = "SELECT * FROM movies WHERE " + MOVIES_ALL_WHERE + " ORDER BY name ASC"
    const val MOVIES_ALL_DATE_ADDED = "SELECT * FROM movies WHERE " + MOVIES_ALL_WHERE + " ORDER BY addedAt DESC, sortOrder DESC, id DESC"
    const val MOVIES_ALL_COUNT = "SELECT COUNT(*) FROM movies WHERE " + MOVIES_ALL_WHERE

    const val SERIES_ALL_WHERE = "sourceId IN (:sourceIds) AND name LIKE '%' || :query || '%'"
    const val SERIES_ALL = "SELECT * FROM series WHERE " + SERIES_ALL_WHERE + " ORDER BY name ASC"
    const val SERIES_ALL_DATE_ADDED = "SELECT * FROM series WHERE " + SERIES_ALL_WHERE + " ORDER BY addedAt DESC, sortOrder DESC, id DESC"
    const val SERIES_ALL_COUNT = "SELECT COUNT(*) FROM series WHERE " + SERIES_ALL_WHERE

    /** Room's own page wrapper (androidx.room.paging.util.queryDatabase), with the limit and offset bound. */
    const val PAGE_PREFIX = "SELECT * FROM ( "
    const val PAGE_SUFFIX = " ) LIMIT :limit OFFSET :offset"
}
