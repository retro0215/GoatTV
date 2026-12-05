package tv.own.owntv.core.database.dao

import tv.own.owntv.core.model.MediaType

/**
 * Phase 10O: watch history and resume positions keep their row (and id) for good, and a re-sync moves a row to its
 * item's current id instead of writing the values it had before the sync.
 *
 * Before, both tables were written with `INSERT OR REPLACE` on the unique (profile, type, item) index, which is a
 * delete plus an insert: every save and every re-sync relink gave the row a new id. Worse, the relink wrote the values
 * captured BEFORE the sync, so a position saved, a rewind, a restart, "mark watched", a removal or "clear history" done
 * while the sync ran was overwritten or brought back when it ended.
 *
 * The statements are shared by the DAOs and the JVM tests, which run them on a real SQLite.
 */
object UserDataRelinkSql {
    private const val H_KEY = "profileId = :profileId AND mediaType = :type AND itemId = :itemId"

    const val H_FIND = "SELECT id, watchedAt AS at FROM watch_history WHERE $H_KEY"
    const val H_TOUCH = "UPDATE watch_history SET watchedAt = :watchedAt WHERE $H_KEY"
    const val H_REPOINT = "UPDATE watch_history SET itemId = :newItemId WHERE id = :rowId"
    const val H_DELETE_ROW = "DELETE FROM watch_history WHERE id = :rowId"

    const val P_FIND = "SELECT id, updatedAt AS at FROM playback_progress WHERE $H_KEY"
    const val P_UPDATE_BY_KEY = "UPDATE playback_progress SET positionMs = :positionMs, durationMs = :durationMs, updatedAt = :updatedAt WHERE $H_KEY"
    const val P_REPOINT = "UPDATE playback_progress SET itemId = :newItemId WHERE id = :rowId"
    const val P_DELETE_ROW = "DELETE FROM playback_progress WHERE id = :rowId"

    // C2 (confirmed defects): favourites, custom ordering, custom-category members and series sort.
    const val F_FIND = "SELECT id, addedAt AS at FROM favorites WHERE $H_KEY"
    const val F_REPOINT = "UPDATE favorites SET itemId = :newItemId WHERE id = :rowId"
    const val F_DELETE_ROW = "DELETE FROM favorites WHERE id = :rowId"

    private const val C_KEY = "profileId = :profileId AND mediaType = :type AND contextKey = :contextKey AND itemId = :itemId"
    const val O_FIND = "SELECT id, position FROM content_order WHERE $C_KEY"
    const val O_REPOINT = "UPDATE content_order SET itemId = :newItemId WHERE id = :rowId"
    const val O_DELETE_ROW = "DELETE FROM content_order WHERE id = :rowId"
    const val M_FIND = "SELECT id, position FROM custom_category_members WHERE $C_KEY"
    const val M_REPOINT = "UPDATE custom_category_members SET itemId = :newItemId WHERE id = :rowId"
    const val M_DELETE_ROW = "DELETE FROM custom_category_members WHERE id = :rowId"

    const val S_GET = "SELECT * FROM series_sort_order WHERE profileId = :profileId AND seriesId = :seriesId"
    const val S_REPOINT = "UPDATE series_sort_order SET seriesId = :newSeriesId WHERE id = :rowId"
    const val S_DELETE_ROW = "DELETE FROM series_sort_order WHERE id = :rowId"
}

/** A custom-order or custom-category row found by its (profile, type, context, item) key. */
data class PositionedRow(val id: Long, val position: Int)

/** Row operations for the per-context tables; implemented by [ContentOrderDao] and [CustomCategoryDao]. */
interface ContextRows {
    suspend fun findInContext(profileId: Long, type: MediaType, contextKey: String, itemId: Long): PositionedRow?
    suspend fun repointRow(rowId: Long, newItemId: Long): Int
    suspend fun deleteRow(rowId: Long): Int
}

/**
 * Moves an item's row in one ordering context to the item's new id, keeping its position. Never writes a position:
 * a Move, a reset or a removal made during the sync is what stays. If the new id already has a row in that context
 * (the customer placed it there meanwhile), that row is kept and the old one removed.
 */
suspend fun ContextRows.relinkInContext(profileId: Long, type: MediaType, contextKey: String, oldItemId: Long, newItemId: Long): RelinkOutcome {
    val old = findInContext(profileId, type, contextKey, oldItemId) ?: return RelinkOutcome.GONE
    if (oldItemId == newItemId) return RelinkOutcome.UNCHANGED
    if (findInContext(profileId, type, contextKey, newItemId) == null) {
        repointRow(old.id, newItemId)
        return RelinkOutcome.REPOINTED
    }
    deleteRow(old.id)
    return RelinkOutcome.KEPT_TARGET
}

/** A user-data row found by its (profile, type, item) key: its row id and the time of the customer's last action. */
data class KeyedRow(val id: Long, val at: Long)

/** The three row operations a relink needs; implemented by [HistoryDao] and [ProgressDao] with [UserDataRelinkSql]. */
interface KeyedRows {
    suspend fun findKeyed(profileId: Long, type: MediaType, itemId: Long): KeyedRow?
    suspend fun repointRow(rowId: Long, newItemId: Long): Int
    suspend fun deleteRow(rowId: Long): Int
}

enum class RelinkOutcome {
    /** No row at the old id any more: the customer removed or cleared it during the sync. Nothing is written. */
    GONE,
    /** The item kept its id. Nothing is written. */
    UNCHANGED,
    /** The row now points at the item's new id, with its id and values unchanged. */
    REPOINTED,
    /** Both ids had a row; the old one was newer, so it was moved and the other removed. */
    KEPT_OLD,
    /** Both ids had a row; the one at the new id was newer or equally new, so the old one was removed. */
    KEPT_TARGET,
}

/**
 * Moves the row for [oldItemId] to [newItemId]. Never writes a value: whatever the customer last did to the row,
 * before or during the sync, is what it keeps. When both ids already have a row, the more recent customer action wins
 * (by its time, never by playback position); equal times keep the row at the new id, so the result does not depend on
 * which write came first. Callers run it inside one write transaction.
 */
suspend fun KeyedRows.relinkByKey(profileId: Long, type: MediaType, oldItemId: Long, newItemId: Long): RelinkOutcome {
    val old = findKeyed(profileId, type, oldItemId) ?: return RelinkOutcome.GONE
    if (oldItemId == newItemId) return RelinkOutcome.UNCHANGED
    val target = findKeyed(profileId, type, newItemId)
    return when {
        target == null -> { repointRow(old.id, newItemId); RelinkOutcome.REPOINTED }
        old.at > target.at -> { deleteRow(target.id); repointRow(old.id, newItemId); RelinkOutcome.KEPT_OLD }
        else -> { deleteRow(old.id); RelinkOutcome.KEPT_TARGET }
    }
}
