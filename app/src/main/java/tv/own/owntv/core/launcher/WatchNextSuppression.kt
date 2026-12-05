package tv.own.owntv.core.launcher

import org.json.JSONArray
import tv.own.owntv.core.database.entity.SeriesEntity

/**
 * BUG-036 (approved behaviour): the series a profile removed from its watch history, which therefore stay out of
 * Android TV's Watch Next row, while every saved episode position, resume point and watched state is kept. Watching
 * the series again (an authorised start that genuinely played) puts it back.
 *
 * Stored as one small JSON array of entry strings in settings (no database table, no migration):
 * `"<profileId>|<sourceId>|r:<remoteId>"`, or `"<profileId>|<sourceId>|id:<seriesRowId>"` for a provider series
 * without an id of its own. Never the display name: two series called the same in different playlists, or in the
 * same one, are different entries. The key is per series row, the same grouping Watch Next itself uses: each
 * alternate version (another row) keeps its own entry, as it keeps its own progress and history row.
 *
 * Lifecycle: an entry leaves when the series is watched again, or when its profile or playlist no longer exists
 * (both ids are AUTOINCREMENT, never reused, so such an entry can never match again: it is confirmed obsolete).
 * Nothing else expires an entry: a catalog refresh keeps the provider's remote id, so a removed series stays out.
 * A series without a remote id is keyed by its row id, which a full catalog replacement does not keep; such an
 * entry then matches nothing (never another title) and is dropped with its playlist. Device-only, like the
 * version choices: not in any backup list, so the backup format is unchanged.
 */
object WatchNextSuppression {

    fun seriesKey(series: SeriesEntity): String =
        series.remoteId?.takeIf { it.isNotBlank() }?.let { "${series.sourceId}|r:$it" } ?: "${series.sourceId}|id:${series.id}"

    fun entryKey(profileId: Long, series: SeriesEntity): String = "$profileId|${seriesKey(series)}"

    private fun entries(json: String?): LinkedHashSet<String> {
        val out = LinkedHashSet<String>()
        val array = runCatching { JSONArray(json ?: return out) }.getOrNull() ?: return out
        for (i in 0 until array.length()) array.optString(i).takeIf { it.count { c -> c == '|' } >= 2 }?.let(out::add)
        return out
    }

    private fun encode(entries: Collection<String>): String = JSONArray().apply { entries.forEach { put(it) } }.toString()

    /** The series keys ([seriesKey]) this profile removed. */
    fun removedFor(json: String?, profileId: Long): Set<String> {
        val prefix = "$profileId|"
        return entries(json).filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.toSet()
    }

    fun isRemoved(json: String?, profileId: Long, series: SeriesEntity): Boolean = entryKey(profileId, series) in entries(json)

    /**
     * [json] with this series removed from the profile's Watch Next (idempotent), and every entry whose profile or
     * playlist no longer exists dropped. Null sets skip that clean-up (an unreadable list never deletes anything).
     */
    fun add(json: String?, profileId: Long, series: SeriesEntity, liveProfiles: Set<Long>?, liveSources: Set<Long>?): String {
        val all = prune(entries(json), liveProfiles, liveSources)
        all.add(entryKey(profileId, series))
        return encode(all)
    }

    /** [json] without this profile's entry for the series; null when there was none (nothing to write). */
    fun remove(json: String?, profileId: Long, series: SeriesEntity): String? {
        val all = entries(json)
        return if (all.remove(entryKey(profileId, series))) encode(all) else null
    }

    private fun prune(all: LinkedHashSet<String>, liveProfiles: Set<Long>?, liveSources: Set<Long>?): LinkedHashSet<String> {
        if (liveProfiles == null || liveSources == null) return all
        all.removeAll { e ->
            val parts = e.split('|', limit = 3)
            val profile = parts[0].toLongOrNull()
            val source = parts.getOrNull(1)?.toLongOrNull()
            profile == null || source == null || profile !in liveProfiles || source !in liveSources
        }
        return all
    }
}
