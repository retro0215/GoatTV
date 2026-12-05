package tv.own.owntv.core.database.dao

/**
 * Phase 10O Stage 6A (FAV-COUNT-HIDDEN-001): a catalog row found by its Customize key (`sourceId:remoteId-or-name`,
 * see CustomizeKeys.item), so a rail count can leave out exactly the hidden or moved-out titles its list leaves out.
 * Room maps the selected columns by name.
 */
data class HiddenKeyRow(
    val id: Long,
    val sourceId: Long,
    val remoteId: String?,
    val name: String,
    val categoryId: Long?,
)

/** Limits for the `rowsByCustomizeKey` queries (their SQL builds CustomizeKeys.item as `sourceId || ':' || COALESCE(remoteId, name)`). */
internal object CustomizeKeySql {
    /** Keys per query: the IN list plus the playlist ids must stay well under SQLite's 999 bound variables. */
    const val CHUNK = 400
}
