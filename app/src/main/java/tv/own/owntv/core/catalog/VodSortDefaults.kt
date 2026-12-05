package tv.own.owntv.core.catalog

import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.database.dao.DatedTitleRow
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.features.settings.data.SettingsRepository.SortMode

/**
 * The Movies and Series default sort (approved with Option 3).
 *
 * A customer who chose a sort keeps it: it is stored, and nothing here runs. One who never chose gets Date added
 * (newest first) when the profile's playlists have at least one dated title it may see, and the playlist's own order
 * otherwise — an M3U playlist carries no dates, and "Date added" on it is just its order reversed. Movies and Series
 * are decided separately. Date added itself is unchanged: Movies by the provider's `added`, Series by
 * `last_modified ?: added`.
 */
object VodSortDefaults {
    val WHEN_DATED: SortMode = SortMode.DATE_ADDED
    val WHEN_UNDATED: SortMode = SortMode.PLAYLIST

    fun automatic(hasVisibleDatedTitle: Boolean): SortMode = if (hasVisibleDatedTitle) WHEN_DATED else WHEN_UNDATED

    /** A stored sort value: the mode it names, or null (nothing stored, or an unknown value) = not chosen. */
    fun parseSaved(raw: String?): SortMode? = raw?.let { runCatching { SortMode.valueOf(it) }.getOrNull() }

    /** What a section shows: the customer's choice, else the automatic default; null while that is still unknown. */
    fun effective(saved: SortMode?, automatic: SortMode?): SortMode? = saved ?: automatic

    /**
     * Whether the profile can see any dated title. [rows] (limit) reads up to `limit` dated titles outside the
     * hidden categories; at most [hiddenItemCount] of them can be hidden one by one, so `hiddenItemCount + 1` rows
     * always include a visible one when any exists. [visible] is the profile's own rule
     * ([tv.own.owntv.core.profiles.SectionRules.shows]).
     */
    suspend fun hasVisibleDatedTitle(
        hiddenItemCount: Int,
        rows: suspend (limit: Int) -> List<DatedTitleRow>,
        visible: (itemKey: String, categoryId: Long?) -> Boolean,
    ): Boolean = rows(hiddenItemCount.coerceAtLeast(0) + 1).any { row ->
        visible(CustomizeKeys.item(row.sourceId, row.remoteId, row.name), row.categoryId)
    }

    /** SQL needs a non-empty IN list: no hidden category is expressed as one id no category has. */
    fun hiddenCategoryArg(hidden: Collection<Long>): List<Long> = hidden.toList().ifEmpty { listOf(-1L) }

    /**
     * The order a section lists in, as the Movies and Series screens collect it (while shown):
     *  - a saved choice is used as is, and [automatic] never runs;
     *  - otherwise [automatic] runs for the first rules of each scope ([scopeOf]: profile and playlists). Later rules
     *    of the same scope — categories a sync added, a hidden title — do not run it again, so the order never changes
     *    under a customer who is browsing; the next screen visit (a fresh collection) or a profile/playlist change does;
     *  - null while the rules or the automatic answer are not known yet (the list waits).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun <R : Any> effectiveSort(
        saved: kotlinx.coroutines.flow.Flow<SortMode?>,
        rules: kotlinx.coroutines.flow.Flow<R?>,
        scopeOf: (R) -> Any,
        automatic: suspend (R) -> SortMode,
    ): kotlinx.coroutines.flow.Flow<SortMode?> = saved.flatMapLatest { choice ->
        if (choice != null) {
            flowOf(choice)
        } else {
            rules.distinctUntilChangedBy { r -> r?.let(scopeOf) }
                .mapLatest { r -> r?.let { automatic(it) } }
        }
    }
}

/**
 * Move mode switches the list to playlist order (manual order shows only there) by saving PLAYLIST. That is a means,
 * not the customer's choice, so Cancel puts back what was there: their own choice, or — when they never chose — no
 * choice at all, so the automatic default applies again rather than being frozen as if picked. Confirming a move keeps
 * playlist order on purpose (the new order IS playlist order).
 */
data class VodSortBeforeMove(val mode: SortMode, val saved: Boolean) {
    enum class Restore { CHOICE, AUTOMATIC, NOTHING }

    companion object {
        fun onCancel(previous: VodSortBeforeMove): Restore = when {
            !previous.saved -> Restore.AUTOMATIC
            previous.mode != SortMode.PLAYLIST -> Restore.CHOICE
            else -> Restore.NOTHING
        }
    }
}

/** The dated-title reads for [VodSortDefaults], for screens that do not hold the catalogue DAOs themselves. */
class VodDatedContent(private val movieDao: MovieDao, private val seriesDao: SeriesDao) {
    suspend fun datedTitles(type: MediaType, sourceIds: List<Long>, hiddenCategoryIds: Collection<Long>, limit: Int): List<DatedTitleRow> {
        if (sourceIds.isEmpty()) return emptyList()
        val hidden = VodSortDefaults.hiddenCategoryArg(hiddenCategoryIds)
        return when (type) {
            MediaType.MOVIE -> movieDao.datedTitles(sourceIds, hidden, limit)
            MediaType.SERIES -> seriesDao.datedTitles(sourceIds, hidden, limit)
            else -> emptyList()
        }
    }
}
