package tv.own.owntv.core.database.dao

/** Bounded provider row returned by indexed exact or FTS Trending lookups. */
data class TrendingCatalogRow(
    val id: Long,
    val sourceId: Long,
    val categoryId: Long?,
    val name: String,
    val year: Int?,
    val remoteId: String?,
    val sortOrder: Int,
    val canonicalTitle: String,
    val titleSignature: String,
    val parsedYear: Int?,
    val providerLanguage: String?,
    val qualityRank: Int,
    val advertisedCapabilities: String?,
)

/**
 * Default sort (Movies & Series): one dated title of a playlist, with exactly what a profile's hide rules need
 * ([tv.own.owntv.core.customize.CustomizeKeys.item] and the category). See [tv.own.owntv.core.catalog.VodSortDefaults].
 */
data class DatedTitleRow(
    val sourceId: Long,
    val remoteId: String?,
    val name: String,
    val categoryId: Long?,
)

data class SeriesSeasonCountRow(
    val seriesId: Long,
    val seasonCount: Int,
)
