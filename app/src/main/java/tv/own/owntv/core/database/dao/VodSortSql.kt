package tv.own.owntv.core.database.dao

/**
 * Default sort (Movies & Series): the dated-title existence reads, as constants so the SQLite tests run exactly what
 * the DAOs run. Served by the (sourceId, addedAt, sortOrder) index; LIMIT keeps it an existence check, never a count.
 */
object VodSortSql {
    private const val COLUMNS = "SELECT sourceId, remoteId, name, categoryId FROM "
    private const val WHERE = " WHERE sourceId IN (:sourceIds) AND addedAt IS NOT NULL " +
        "AND (categoryId IS NULL OR categoryId NOT IN (:hiddenCategoryIds)) LIMIT :limit"

    const val MOVIES_DATED = COLUMNS + "movies" + WHERE
    const val SERIES_DATED = COLUMNS + "series" + WHERE
}
