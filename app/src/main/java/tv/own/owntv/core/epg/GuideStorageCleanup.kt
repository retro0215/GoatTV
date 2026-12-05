package tv.own.owntv.core.epg

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import tv.own.owntv.core.database.entity.SourceEntity

/**
 * STORAGE-005: a deleted playlist's guide.
 *
 * A playlist's guide is stored two ways, neither linked to the playlist row: as an [EpgSource] (negative id, in
 * DataStore) that the semi-auto sync and the v2.2 migration register under the playlist's guide URL, and as rows
 * keyed by the playlist's own id from a smart-match full re-sync. Deleting the playlist only deleted its row, so
 * the feed kept refreshing with the deleted playlist's credentials, its rows and its `epg_<id>.xmltv` cache stayed
 * forever, and re-adding the playlist with a new address created a second full copy of the guide.
 *
 * Ownership is the guide URL the playlist itself resolves to ([guideUrl], which carries the playlist's own
 * credentials) — the same match the semi-auto sync uses to re-use a feed. A feed is removed only when NO remaining
 * playlist, in any profile, resolves to its URL; a feed with any other URL (a standalone XMLTV guide) is never
 * touched. Everything is decided again when the work is done, so a failed playlist delete removes nothing.
 *
 * Interruption: the ids are written to a [Ledger] before the playlist row goes. The feed entry is removed at once
 * (that alone hides the guide and stops its refreshes: readers only read live ids); the rows and cache file are
 * cleared under the guide import gate, never while an import runs. If the gate is busy, or the process dies, the
 * ledger stays and the next [processLedger] (the daily storage maintenance) finishes it. Every step is idempotent.
 */
class GuideStorageCleanup(
    private val feeds: Feeds,
    private val guide: Guide,
    private val playlists: suspend () -> List<SourceEntity>,
    private val guideUrl: (SourceEntity) -> String?,
    private val ledger: Ledger,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The standalone guide feeds ([EpgSourceStore] in production). */
    interface Feeds {
        /** All feeds, or null when the stored list cannot be read reliably (then nothing is removed). */
        suspend fun all(): List<EpgSource>?
        suspend fun remove(id: Long)
        suspend fun update(source: EpgSource)
    }

    /** The guide tables and cache files ([tv.own.owntv.core.repository.EpgRepository] in production). */
    interface Guide {
        /** Runs [block] only when no guide import holds the gate; null (nothing run, nothing waited) otherwise. */
        suspend fun <T : Any> whenNoImport(block: suspend () -> T): T?
        /** Remove one guide id's programmes (bounded batches), channels and promoted cache file. */
        suspend fun clear(storeId: Long): Int
        /** Guide ids with stored rows or a cache file. */
        suspend fun storedIds(): Set<Long>
        fun sweepExpiredCaches(now: Long): Int
        /** Cancel a queued or running background refresh of [storeId]. */
        fun cancelRefresh(storeId: Long)
    }

    /** Guide ids whose removal is pending, kept across process death. */
    interface Ledger {
        fun add(ids: Collection<Long>)
        fun all(): Set<Long>
        fun remove(id: Long)
    }

    data class SweepReport(val orphanGuides: Int, val programmesRemoved: Int, val expiredCaches: Int)

    /**
     * Before the playlist row is deleted: record its own guide id and every feed that only it uses. Nothing is
     * removed yet, so if the delete then fails [processLedger] keeps everything (the playlist still resolves).
     */
    suspend fun beforePlaylistDeleted(source: SourceEntity) {
        ledger.add(listOf(source.id) + exclusiveFeeds(source).map { it.id })
    }

    /**
     * After a playlist edit: when its guide URL changed (new server or password), the feed registered under the old
     * URL would keep failing with the old credentials and a later semi-auto sync would add a second copy under the
     * new one. A feed only this playlist used follows the playlist: it takes the new URL and keeps its id and rows
     * (the next refresh replaces them), or, if the new URL already has its own feed, the old duplicate is removed.
     * A playlist whose guide URL was cleared keeps its feed (the user can delete it in Settings → EPG).
     */
    suspend fun playlistGuideChanged(before: SourceEntity, after: SourceEntity) {
        val old = guideUrl(before)?.trim() ?: return
        val new = guideUrl(after)?.trim() ?: return
        if (old == new) return
        val all = feeds.all() ?: return
        val stillUsed = playlists().filter { it.id != after.id }.mapNotNullTo(HashSet()) { guideUrl(it)?.trim() }
        if (old in stillUsed) return
        val owned = all.filter { it.url.trim() == old }
        if (owned.isEmpty()) return
        if (all.any { it.url.trim() == new }) {
            ledger.add(owned.map { it.id })
            processLedger()
        } else {
            val keep = owned.first()
            feeds.update(keep.copy(url = new, userAgent = after.userAgent ?: keep.userAgent, lastError = null))
            if (owned.size > 1) { ledger.add(owned.drop(1).map { it.id }); processLedger() }
        }
    }

    /**
     * Finish pending removals. A pending id is dropped (kept stored) when its guide is still in use: a playlist id
     * that still exists, or a feed whose URL a remaining playlist resolves to. Returns the programmes removed.
     */
    suspend fun processLedger(): Int {
        val pending = ledger.all()
        if (pending.isEmpty()) return 0
        val all = feeds.all()
        val live = playlists()
        val liveIds = live.mapTo(HashSet()) { it.id }
        val liveUrls = live.mapNotNullTo(HashSet()) { guideUrl(it)?.trim() }
        val toClear = ArrayList<Long>()
        for (id in pending) {
            when {
                id > 0 -> if (id in liveIds) ledger.remove(id) else toClear += id
                all == null -> Unit // the feed list is unreadable: decide next time
                else -> {
                    val feed = all.firstOrNull { it.id == id }
                    if (feed != null && feed.url.trim() in liveUrls) {
                        ledger.remove(id)
                    } else {
                        if (feed != null) {
                            guide.cancelRefresh(id)
                            feeds.remove(id)
                        }
                        toClear += id
                    }
                }
            }
        }
        if (toClear.isEmpty()) return 0
        return guide.whenNoImport {
            var removed = 0
            for (id in toClear) {
                removed += guide.clear(id)
                ledger.remove(id)
            }
            removed
        } ?: 0
    }

    /**
     * Daily (storage maintenance): finish the ledger, then remove stored guide data whose id is neither a playlist
     * nor a feed (left by older versions' playlist deletes and by restores), and promoted caches past their TTL.
     * The live ids are read with the import gate held, so a guide being added and imported is never mistaken for
     * an orphan. Nothing runs when the gate is busy or the feed list is unreadable.
     */
    suspend fun sweep(): SweepReport {
        val fromLedger = processLedger()
        return guide.whenNoImport {
            val all = feeds.all() ?: return@whenNoImport SweepReport(0, fromLedger, 0)
            val known = playlists().mapTo(HashSet()) { it.id } + all.map { it.id }
            val orphans = guide.storedIds() - known
            var removed = fromLedger
            for (id in orphans) removed += guide.clear(id)
            SweepReport(orphans.size, removed, guide.sweepExpiredCaches(clock()))
        } ?: SweepReport(0, fromLedger, 0)
    }

    private suspend fun exclusiveFeeds(source: SourceEntity): List<EpgSource> {
        val url = guideUrl(source)?.trim() ?: return emptyList()
        val all = feeds.all() ?: return emptyList()
        val others = playlists().filter { it.id != source.id }.mapNotNullTo(HashSet()) { guideUrl(it)?.trim() }
        if (url in others) return emptyList()
        return all.filter { it.url.trim() == url }
    }
}

/** [GuideStorageCleanup.Ledger] in a private SharedPreferences file (synchronous commits: it must survive a kill). */
class SharedPrefsGuideLedger(context: Context) : GuideStorageCleanup.Ledger {
    private val prefs: SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun add(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        synchronized(this) { prefs.edit(commit = true) { putStringSet(KEY, read() + ids.map(Long::toString)) } }
    }

    override fun all(): Set<Long> = read().mapNotNullTo(HashSet()) { it.toLongOrNull() }

    override fun remove(id: Long) {
        synchronized(this) { prefs.edit(commit = true) { putStringSet(KEY, read() - id.toString()) } }
    }

    private fun read(): Set<String> = prefs.getStringSet(KEY, emptySet()).orEmpty().toSet()

    private companion object {
        const val FILE = "guide_cleanup"
        const val KEY = "pending_guides"
    }
}
