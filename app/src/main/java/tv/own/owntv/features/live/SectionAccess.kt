package tv.own.owntv.features.live

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapLatest
import tv.own.owntv.core.content.AdultCategoryClassifier
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.database.dao.CustomizeKeySql
import tv.own.owntv.core.database.dao.HiddenKeyRow
import tv.own.owntv.core.profiles.SectionRules

/*
 * Phase 10O Stage 6A — CHILD-FOLDER-COUNT-001 / FAV-COUNT-HIDDEN-001.
 *
 * Live TV, Movies and Series keep the selected rail key in a view model that outlives a profile switch, and a folder
 * key is just a database id. Before this, a key chosen by one profile kept working for the next: its count was the
 * raw folder size and, for a playlist the next profile does not have, its list was not filtered at all. These helpers
 * are the one rule all three sections apply before they list, count or label anything:
 *  - a provider folder may be used only when it belongs to one of the active profile's playlists and is not hidden
 *    for it (for Kids, adult folders are hidden);
 *  - a custom category only when it is the active profile's own, not hidden, and for Kids not adult-named;
 *  - anything else falls back to All, which is always the profile's own filtered list.
 * Counts are computed with the same filters as the list, so a label and its count always describe the same thing.
 */

/** Whether the active profile (whose rules these are) may open [key]. Virtual lists (All, Favorites, …) are its own. */
internal fun SectionRules.authorizes(key: LiveKey): Boolean = when (key) {
    is LiveKey.Folder -> key.id in knownCategoryIds && key.id !in hiddenCategoryIds
    is LiveKey.Custom -> customizations.customCategories.firstOrNull { it.id == key.id }?.let { c ->
        c.id !in customizations.hiddenCategories && !(isKids && AdultCategoryClassifier.isAdult(c.name))
    } ?: false
    else -> true
}

/**
 * The key a section may actually use: [key] itself when allowed, else [LiveKey.All]. A folder or custom key is never
 * used while the profile's rules are unknown ([rules] null), so nothing can be listed or counted under it.
 */
internal fun effectiveKey(key: LiveKey, rules: SectionRules?): LiveKey = when {
    key !is LiveKey.Folder && key !is LiveKey.Custom -> key
    rules != null && rules.authorizes(key) -> key
    else -> LiveKey.All
}

/**
 * How many rows a scope's base count still includes but its list does not show: hidden titles (and, for a folder,
 * titles moved out of it), when their category is not already left out of the base count by the hidden categories.
 * [rowsByKey] looks rows up by Customize key (called in chunks); [inScope] says whether a row belongs to the scope.
 */
internal suspend fun hiddenRowsInScope(
    rules: SectionRules,
    movedOutKeys: Collection<String>,
    rowsByKey: suspend (List<String>) -> List<HiddenKeyRow>,
    inScope: suspend (List<HiddenKeyRow>) -> (HiddenKeyRow) -> Boolean,
): Int {
    val keys = (rules.customizations.hiddenItems.keys + movedOutKeys).toList()
    if (keys.isEmpty()) return 0
    val rows = keys.chunked(CustomizeKeySql.CHUNK).flatMap { rowsByKey(it) }
        // Only rows whose key really is one of ours (a provider id that is also some other title's name is not).
        .filter { CustomizeKeys.item(it.sourceId, it.remoteId, it.name) in keys }
        .distinctBy { it.id }
        .filter { it.categoryId == null || it.categoryId !in rules.hiddenCategoryIds }
    if (rows.isEmpty()) return 0
    val member = inScope(rows)
    return rows.count(member)
}

/** [base] minus what the list leaves out ([excluded], recomputed whenever the base count changes), never negative. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun visibleCount(base: Flow<Int>, excluded: suspend () -> Int): Flow<Int> =
    base.mapLatest { n -> if (n <= 0) 0 else (n - excluded()).coerceAtLeast(0) }
