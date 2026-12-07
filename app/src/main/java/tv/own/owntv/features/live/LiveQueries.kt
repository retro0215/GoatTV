package tv.own.owntv.features.live

import androidx.paging.PagingSource
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.profiles.SectionRules
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * Which query backs a Live TV rail selection, and which channels survive the profile's customizations.
 *
 * Split out of [LiveViewModel]: these are pure functions of their arguments — every piece of state they
 * once read off the view model (the profile's folder context keys, the contexts that carry a manual
 * order) is now passed in, so there is nothing here to get out of step with a tune.
 */

/** The paging query for one rail selection. [contextKey] is the folder's stable customization key and
 *  [hasManualOrder] says whether that folder actually carries manual-order rows — see the C3 fast path. */
internal fun livePagingSource(
    key: LiveKey,
    profileId: Long,
    sourceIds: List<Long>,
    query: String,
    sort: SettingsRepository.SortMode,
    channelDao: ChannelDao,
    customCategoryDao: CustomCategoryDao,
    contextKey: (Long) -> String?,
    hasManualOrder: (String) -> Boolean,
): PagingSource<Int, ChannelEntity> {
    val ids = sourceIds.ifEmpty { listOf(-1L) }
    val playlist = sort == SettingsRepository.SortMode.PLAYLIST
    return if (query.isBlank()) {
        when (key) {
            LiveKey.All -> if (playlist) channelDao.pagingAllOriginal(ids) else channelDao.pagingAll(ids)
            LiveKey.Favorites -> channelDao.pagingFavoritesManual(profileId, ContentOrderEntity.FAV_CONTEXT, ids)
            LiveKey.History -> channelDao.pagingHistory(profileId, ids)
            LiveKey.Catchup -> if (playlist) channelDao.pagingCatchupOriginal(ids) else channelDao.pagingCatchup(ids)
            is LiveKey.Custom -> customCategoryDao.pagingChannels(profileId, key.id, ids)
            is LiveKey.Folder -> {
                val ctxKey = contextKey(key.id) ?: ""
                // C3 fast path: no manual order in this folder → the plain indexed query has
                // the identical (sortOrder, name) order without the join-sort.
                // Phase 10O (SERIES-AZ-ORDER-001): a chosen A–Z is A–Z inside a folder too.
                if (sort == SettingsRepository.SortMode.ALPHA) channelDao.pagingByCategoryAlpha(key.id)
                else if (!hasManualOrder(ctxKey)) channelDao.pagingByCategory(key.id)
                else channelDao.pagingByCategoryManual(key.id, profileId, ctxKey)
            }
        }
    } else {
        when (key) {
            LiveKey.All -> channelDao.searchAll(query, ids)
            LiveKey.Favorites -> channelDao.searchFavorites(query, profileId, ids)
            LiveKey.History -> channelDao.searchHistory(query, profileId, ids)
            LiveKey.Catchup -> channelDao.searchCatchup(query, ids)
            is LiveKey.Custom -> customCategoryDao.searchChannels(query, profileId, key.id, ids)
            is LiveKey.Folder -> channelDao.searchInCategory(query, key.id)
        }
    }
}

/** The live row count for one rail selection. */
/**
 * Phase 10O Stage 6A (FAV-COUNT-HIDDEN-001): the Live TV rail count, with the same filters as the list — the profile's
 * playlists, its hidden (and for Kids adult) categories, its hidden channels and, for a folder, channels moved out.
 * [key] must already be the effective key (see [effectiveKey]); [folderContextKey] is the folder's customization key.
 */
internal fun liveCountFlow(
    key: LiveKey,
    rules: SectionRules,
    channelDao: ChannelDao,
    customCategoryDao: CustomCategoryDao,
    favoriteIds: suspend () -> Set<Long>,
    historyIds: suspend () -> Set<Long>,
    folderContextKey: (Long) -> String?,
): Flow<Int> {
    val profileId = rules.profileId
    val ids = rules.sourceIds.ifEmpty { listOf(-1L) }
    val hiddenCats = rules.hiddenCategoryIds.toList()
    val byKey: suspend (List<String>) -> List<tv.own.owntv.core.database.dao.HiddenKeyRow> = { keys -> channelDao.rowsByCustomizeKey(ids, keys) }
    return when (key) {
        LiveKey.All -> visibleCount(if (hiddenCats.isEmpty()) channelDao.countAll(ids) else channelDao.countAllExcluding(ids, hiddenCats)) {
            hiddenRowsInScope(rules, emptyList(), byKey) { { true } }
        }
        LiveKey.Favorites -> visibleCount(channelDao.countFavoritesExcluding(profileId, ids, hiddenCats)) {
            hiddenRowsInScope(rules, emptyList(), byKey) { val favs = favoriteIds(); return@hiddenRowsInScope { row -> row.id in favs } }
        }
        LiveKey.History -> visibleCount(channelDao.countHistoryExcluding(profileId, ids, hiddenCats)) {
            hiddenRowsInScope(rules, emptyList(), byKey) { val seen = historyIds(); return@hiddenRowsInScope { row -> row.id in seen } }
        }
        LiveKey.Catchup -> visibleCount(channelDao.observeCatchupCountExcluding(ids, hiddenCats)) {
            hiddenRowsInScope(rules, emptyList(), byKey) { rows ->
                val archived = channelDao.catchupIdsAmong(rows.map { it.id }).toSet()
                return@hiddenRowsInScope { row -> row.id in archived }
            }
        }
        is LiveKey.Custom -> visibleCount(customCategoryDao.countMembersExcluding(profileId, MediaType.LIVE, key.id, ids, hiddenCats)) {
            hiddenRowsInScope(rules, emptyList(), byKey) {
                val members = customCategoryDao.itemIds(profileId, MediaType.LIVE, key.id).toSet()
                return@hiddenRowsInScope { row -> row.id in members }
            }
        }
        is LiveKey.Folder -> {
            val movedOut = folderContextKey(key.id)?.let { ctxKey -> rules.customizations.movedFromOrigin.filterValues { it == ctxKey }.keys }.orEmpty()
            visibleCount(channelDao.countByCategory(key.id)) {
                hiddenRowsInScope(rules, movedOut, byKey) { { row -> row.categoryId == key.id } }
            }
        }
    }
}

/** A channel the user has not hidden, in a category they have not hidden. */
internal fun isChannelVisible(ch: ChannelEntity, cust: SectionCustomizations, hiddenCats: Set<Long>): Boolean =
    CustomizeKeys.channel(ch) !in cust.hiddenItems &&
        (ch.categoryId == null || ch.categoryId !in hiddenCats)
