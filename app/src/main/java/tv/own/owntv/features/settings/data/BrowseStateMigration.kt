package tv.own.owntv.features.settings.data

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences

/**
 * Phase 10O Stage 6A (PROFILE-BROWSE-ISOLATION-001, SEARCH-RECENT-SHARED-001): how a device-wide browsing value saved
 * by an older version becomes one profile's. Pure functions over one DataStore edit, so [SettingsRepository] applies
 * them atomically and they can be tested without storage.
 *
 * Rules (the same for every value):
 *  - only a non-Kids profile adopts ([adopt] true); a Kids profile neither reads nor removes the old value;
 *  - the profile's own value always wins; the old one only fills a gap;
 *  - once adopted the old value is removed, so no second profile can take it (nothing is copied into several).
 */
internal object BrowseStateMigration {
    /** [own]'s value after adopting [legacy] when allowed; "" when none. */
    fun category(prefs: MutablePreferences, own: Preferences.Key<String>, legacy: Preferences.Key<String>, adopt: Boolean): String {
        if (adopt) {
            if (prefs[own] == null) prefs[legacy]?.takeIf { it.isNotBlank() }?.let { prefs[own] = it }
            prefs.remove(legacy)
        }
        return prefs[own].orEmpty()
    }

    /** [own]'s channel id after adopting [legacy] when allowed; -1 when none. */
    fun channel(prefs: MutablePreferences, own: Preferences.Key<Long>, legacy: Preferences.Key<Long>, adopt: Boolean): Long {
        if (adopt) {
            if (prefs[own] == null) prefs[legacy]?.let { prefs[own] = it }
            prefs.remove(legacy)
        }
        return prefs[own] ?: -1L
    }

    /** Moves the old device-wide recents after [own]'s terms (case-insensitive duplicates dropped, at most [max]). */
    fun recents(prefs: MutablePreferences, own: Preferences.Key<String>, legacy: Preferences.Key<String>, max: Int) {
        val old = split(prefs[legacy])
        if (old.isNotEmpty()) {
            val mine = split(prefs[own])
            val merged = (mine + old.filterNot { l -> mine.any { it.equals(l, ignoreCase = true) } }).take(max)
            prefs[own] = merged.joinToString("\n")
        }
        prefs.remove(legacy)
    }

    /** Puts [query] first in [key]'s list (case-insensitive dedup), at most [max]; queries under 2 characters are ignored. */
    fun pushRecent(prefs: MutablePreferences, key: Preferences.Key<String>, query: String, max: Int) {
        val q = query.trim()
        if (q.length < 2) return
        prefs[key] = (listOf(q) + split(prefs[key]).filterNot { it.equals(q, ignoreCase = true) }).take(max).joinToString("\n")
    }

    fun split(raw: String?): List<String> = raw?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
}
