package tv.own.owntv.core.storage

import java.io.File

/**
 * STORAGE-007: retention for the small stores that had none. Only disposable data is limited; favourites,
 * history, Continue Watching, settings, subtitle choices and offsets, pending restore data and valid reminders
 * are permanent customer data and are never touched here.
 *
 * | Store | Kind | Rule |
 * |---|---|---|
 * | `metadata_cache`, `metadata_match` (TMDB details, trailer keys, matches) | re-fetchable cache | not refreshed for [METADATA_TTL_MS] (90 days, the existing TTL) — now daily, before only when a playlist import finished |
 * | `provider_metadata_cache` (provider plot, cast, trailer) | re-fetchable cache, re-fetched after 7 days anyway | not refreshed for [PROVIDER_METADATA_TTL_MS] (90 days), or its playlist was deleted |
 * | `reminders` of a deleted profile (no foreign key) | dead rows: never shown, still scheduled | removed with their jobs, after the 4.5.0 owner repair |
 * | `cacheDir/subshift_*` (time-shifted subtitle copies) | derived, rebuilt on demand | untouched for [SUBTITLE_SHIFT_TTL_MS] (7 days), never while a player is open |
 *
 * 90 days keeps every title someone actually browses cached (a row is refreshed whenever it is shown and found
 * stale), so expiry costs at most one request for a title not opened in three months.
 */
class DataRetention(
    private val stores: Stores,
    private val cacheDir: () -> File?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface Stores {
        /** Both TMDB tables; returns the rows removed. */
        suspend fun evictMetadataOlderThan(cutoff: Long): Int
        suspend fun evictProviderMetadataOlderThan(cutoff: Long): Int
        suspend fun deleteProviderMetadataOfDeletedPlaylists(): Int
        suspend fun removeRemindersOfDeletedProfiles(): Int
    }

    data class Report(
        val metadata: Int,
        val providerMetadata: Int,
        val orphanReminders: Int,
        val subtitleShiftFiles: Int,
    )

    suspend fun run(playerOpen: Boolean): Report {
        val now = clock()
        val metadata = stores.evictMetadataOlderThan(now - METADATA_TTL_MS)
        val provider = stores.evictProviderMetadataOlderThan(now - PROVIDER_METADATA_TTL_MS) +
            stores.deleteProviderMetadataOfDeletedPlaylists()
        val reminders = stores.removeRemindersOfDeletedProfiles()
        val shifted = if (playerOpen) 0 else sweepSubtitleShiftCopies(now)
        return Report(metadata, provider, reminders, shifted)
    }

    private fun sweepSubtitleShiftCopies(now: Long): Int = runCatching {
        cacheDir()?.listFiles()
            ?.filter { isExpiredSubtitleShiftCopy(it.name, it.isFile, it.lastModified(), now) && it.delete() }
            ?.size ?: 0
    }.getOrDefault(0)

    companion object {
        const val METADATA_TTL_MS = 90L * 24 * 60 * 60 * 1000
        const val PROVIDER_METADATA_TTL_MS = 90L * 24 * 60 * 60 * 1000
        const val SUBTITLE_SHIFT_TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val SUBTITLE_SHIFT_PREFIX = "subshift_"

        /** A shifted subtitle copy (only that name pattern, only a regular file) not written for a week. */
        fun isExpiredSubtitleShiftCopy(name: String, isFile: Boolean, lastModified: Long, now: Long): Boolean =
            isFile && name.startsWith(SUBTITLE_SHIFT_PREFIX) && now - lastModified >= SUBTITLE_SHIFT_TTL_MS
    }
}

/** The retention SQL, shared by the DAOs and the real-SQLite tests. */
object RetentionSql {
    const val PROVIDER_METADATA_OLDER_THAN = "DELETE FROM provider_metadata_cache WHERE updatedAt < :cutoff"
    const val PROVIDER_METADATA_OF_DELETED_PLAYLISTS =
        "DELETE FROM provider_metadata_cache WHERE sourceId NOT IN (SELECT id FROM sources)"
    const val REMINDERS_OF_DELETED_PROFILES = "SELECT * FROM reminders WHERE profileId NOT IN (SELECT id FROM profiles)"
}
