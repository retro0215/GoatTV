package tv.own.owntv.core.backup

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.withTransaction
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ContentOrderDao
import tv.own.owntv.core.database.dao.ContentOrderExportRow
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.dao.CustomCategoryMemberExportRow
import tv.own.owntv.core.database.dao.SeriesSortOrderDao
import tv.own.owntv.core.database.dao.SeriesSortOrderExportRow
import tv.own.owntv.core.database.dao.FavoriteDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.UserDataExportRow
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.database.dao.KeyedRows
import tv.own.owntv.core.database.dao.resolveExistingProfileId
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.CustomCategoryMemberEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.model.MediaType

private val Context.pendingStore: DataStore<Preferences> by preferencesDataStore(name = "owntv_pending_userdata")
private val PENDING_KEY = stringPreferencesKey("entries")

/**
 * Backs up and restores the per-profile user data that lives on volatile content ids: favorites,
 * watch history, and resume positions. Content rows are clear-then-insert on every sync, so ids
 * can't be exported directly — instead each record is exported with a stable identity
 * (sourceId + provider remoteId, falling back to the name) and re-resolved against the content
 * tables AFTER the post-restore sync repopulates them. Unresolvable records stay pending and are
 * retried after every sync (and after a show's episodes load), so they heal as content appears.
 */
class UserDataResolver(
    private val context: Context,
    private val channelDao: ChannelDao,
    private val movieDao: MovieDao,
    private val seriesDao: SeriesDao,
    private val profileDao: ProfileDao,
    private val favoriteDao: FavoriteDao,
    private val historyDao: HistoryDao,
    private val progressDao: ProgressDao,
    private val contentOrderDao: ContentOrderDao,
    private val customCategoryDao: CustomCategoryDao,
    private val seriesSortOrderDao: SeriesSortOrderDao,
    private val db: tv.own.owntv.core.database.OwnTVDatabase,
    /** The records waiting for their content; the app's own store unless a test supplies a fresh one. */
    pendingStoreOverride: DataStore<Preferences>? = null,
) {
    private val pending: DataStore<Preferences> by lazy { pendingStoreOverride ?: context.pendingStore }

    /** Exports the chosen kinds ("fav" / "his" / "prog" / "order" / "sort" / "member") as stable-key records for the backup file. */
    suspend fun exportAll(kinds: Set<String> = setOf("fav", "his", "prog", "order", "sort", "member")): JSONArray {
        val out = JSONArray()
        if ("fav" in kinds) favoriteDao.getAllOnce().forEach { f ->
            describe(f.mediaType, f.itemId)?.let { out.put(it.put("p", f.profileId).put("kind", "fav").put("at", f.addedAt)) }
        }
        if ("his" in kinds) historyDao.getAllOnce().forEach { h ->
            describe(h.mediaType, h.itemId)?.let { out.put(it.put("p", h.profileId).put("kind", "his").put("at", h.watchedAt)) }
        }
        if ("prog" in kinds) progressDao.getAllOnce().forEach { pr ->
            describe(pr.mediaType, pr.itemId)?.let {
                out.put(it.put("p", pr.profileId).put("kind", "prog").put("at", pr.updatedAt).put("pos", pr.positionMs).put("dur", pr.durationMs))
            }
        }
        if ("order" in kinds) contentOrderDao.getAllOnce().forEach { o ->
            describe(o.mediaType, o.itemId)?.let {
                out.put(it.put("p", o.profileId).put("kind", "order").put("ctx", o.contextKey).put("pos", o.position))
            }
        }
        if ("member" in kinds) customCategoryDao.getAllOnce().forEach { m ->
            describe(m.mediaType, m.itemId)?.let {
                out.put(it.put("p", m.profileId).put("kind", "member").put("ctx", m.contextKey).put("pos", m.position))
            }
        }
        // Per-series season/episode order. Always MediaType.SERIES, so it re-resolves through the
        // ordinary SERIES branch of [resolveAndInsert].
        if ("sort" in kinds) seriesSortOrderDao.getAllOnce().forEach { o ->
            describe(MediaType.SERIES, o.seriesId)?.let {
                out.put(it.put("p", o.profileId).put("kind", "sort").put("sdesc", o.seasonsDescending).put("edesc", o.episodesDescending))
            }
        }
        return out
    }

    /**
     * Exports only the rows attached to [sourceId], so a single-source re-sync starts promptly.
     *
     * "order" is in the default set (B1): manual Move positions orphan on a resync exactly like
     * favorites do — content is clear-then-insert, so every itemId in `content_order` goes stale —
     * and leaving them out of the snapshot silently threw away the user's hand-arranged folders.
     */
    suspend fun exportForSource(sourceId: Long, kinds: Set<String> = setOf("fav", "his", "prog", "order", "sort", "member")): JSONArray {
        val out = JSONArray()
        if ("fav" in kinds) favoriteDao.exportRowsForSource(sourceId).forEach { row -> row.toJson("fav")?.let { out.put(it) } }
        if ("his" in kinds) historyDao.exportRowsForSource(sourceId).forEach { row -> row.toJson("his")?.let { out.put(it) } }
        if ("prog" in kinds) progressDao.exportRowsForSource(sourceId).forEach { row -> row.toJson("prog")?.let { out.put(it) } }
        if ("order" in kinds) contentOrderDao.exportRowsForSource(sourceId).forEach { row -> row.toJson()?.let { out.put(it) } }
        if ("sort" in kinds) seriesSortOrderDao.exportRowsForSource(sourceId).forEach { row -> row.toJson()?.let { out.put(it) } }
        if ("member" in kinds) customCategoryDao.exportRowsForSource(sourceId).forEach { row -> row.toJson()?.let { out.put(it) } }
        return out
    }

    private fun ContentOrderExportRow.toJson(): JSONObject? {
        val itemName = name ?: return null
        return JSONObject().put("t", mediaType.name).put("src", sourceId).putOpt("rid", remoteId).put("name", itemName)
            .put("p", profileId).put("kind", "order").put("ctx", contextKey).put("pos", position)
            .put("oid", itemId).put("v", SNAPSHOT_FORMAT)
    }

    private fun CustomCategoryMemberExportRow.toJson(): JSONObject? {
        val itemName = name ?: return null
        return JSONObject().put("t", mediaType.name).put("src", sourceId).putOpt("rid", remoteId).put("name", itemName)
            .put("p", profileId).put("kind", "member").put("ctx", contextKey).put("pos", position)
            .put("oid", itemId).put("v", SNAPSHOT_FORMAT)
    }

    private fun SeriesSortOrderExportRow.toJson(): JSONObject? {
        val itemName = name ?: return null
        return JSONObject().put("t", MediaType.SERIES.name).put("src", sourceId).putOpt("rid", remoteId).put("name", itemName)
            .put("p", profileId).put("kind", "sort").put("sdesc", seasonsDescending).put("edesc", episodesDescending)
            .put("oid", seriesId).put("v", SNAPSHOT_FORMAT)
    }

    private fun UserDataExportRow.toJson(kind: String): JSONObject? {
        val json = when (mediaType) {
            MediaType.LIVE, MediaType.MOVIE, MediaType.SERIES -> {
                val itemName = name ?: return null
                JSONObject().put("t", mediaType.name).put("src", sourceId).putOpt("rid", remoteId).put("name", itemName)
            }
            MediaType.EPISODE -> {
                val showName = seriesName ?: return null
                JSONObject().put("t", mediaType.name).put("src", sourceId)
                    .putOpt("srid", seriesRemoteId).put("sname", showName)
                    .putOpt("rid", remoteId).put("season", seasonNumber ?: 0).put("ep", episodeNumber ?: 0)
            }
        }
        json.put("p", profileId).put("kind", kind).put("at", at).put("oid", itemId).put("v", SNAPSHOT_FORMAT)
        if (kind == "prog") json.put("pos", positionMs).put("dur", durationMs)
        return json
    }

    /**
     * Heals favorites/history/resume across a source re-sync. Content rows are clear-then-insert, so
     * their ids change every refresh and the user-data rows (keyed on the old ids) orphan — the count
     * badge still showed them, but the join returned nothing. Capture [exportAll] BEFORE the sync (ids
     * still valid → stable keys), then call this AFTER it: re-resolve each record to the new ids, and
     * (only when [purge] is true) drop the now-orphaned rows so counts and lists agree. Keep anything
     * still unresolvable (e.g. not-yet-loaded episodes) pending for a later sync / show-open.
     *
     * [purge] must be false when the sync didn't fully succeed (e.g. it failed partway through a
     * chunked import): the clear-then-insert is deferred per chunk, so a partial import can leave
     * content rows missing that are still valid — purging in that case would permanently delete
     * favorites for content that's simply not re-synced yet, instead of leaving them to heal on the
     * next successful sync.
     */
    suspend fun relinkAfterSync(snapshot: JSONArray, purge: Boolean = true) {
        val unresolved = resolveAllChunked(snapshot)
        // Purge is strictly snapshot-scoped: only rows this snapshot captured (by their old ids) may
        // be dropped, and only when their content row is genuinely gone. An EMPTY snapshot must never
        // purge — the old fallback ran a GLOBAL orphan purge across ALL sources, which could delete
        // another source's favorites while that source's own sync had its content mid-rewrite
        // (M3U clear-then-insert / Xtream stale-prune run concurrently on startup refresh).
        val purging = purge && snapshot.hasSourceSnapshotIds()
        // Phase 10O: history and resume points that could not be re-attached yet keep their row where it is and only
        // their key waits; a row the purge is about to delete is kept aside with its CURRENT values, read in the same
        // transaction as the purge, never the ones captured before the sync. A row the customer removed or cleared
        // during the sync is not kept at all.
        val waiting = JSONArray()
        db.withTransaction {
            for (i in 0 until unresolved.length()) {
                val e = unresolved.getJSONObject(i)
                when {
                    e.isWatchState() -> watchStateToKeep(e, purging)?.let { waiting.put(it) }
                    e.isAutomaticPreference() -> preferenceToKeep(e, purging)?.let { waiting.put(it) }
                    else -> waiting.put(e)
                }
            }
            if (purging) purgeSnapshotOrphans(snapshot)
        }
        if (waiting.length() > 0) addPending(waiting)
        resolvePending() // also retries any in-flight backup restore
    }

    private fun JSONObject.isWatchState(): Boolean = has("oid") && optString("kind").let { it == "his" || it == "prog" }

    /** What waits for an unresolved history or resume record: its key, its current values if the purge removes its row, or nothing. */
    private suspend fun watchStateToKeep(e: JSONObject, purging: Boolean): JSONObject? {
        val type = runCatching { MediaType.valueOf(e.getString("t")) }.getOrNull() ?: return null
        val profileId = e.getLong("p")
        val oid = e.getLong("oid")
        val kind = e.getString("kind")
        val row = watchRows(kind).findKeyed(profileId, type, oid) ?: return null // removed or cleared during the sync
        val kept = JSONObject(e.toString()).put("v", SNAPSHOT_FORMAT)
        // Episodes are never purged (they load lazily); other rows only when their content row is gone.
        val purgedNow = purging && type != MediaType.EPISODE && !contentExists(type, oid)
        if (!purgedNow) return kept
        kept.put("purged", true).put("at", row.at)
        if (kind == "prog") {
            val current = progressDao.get(profileId, type, oid) ?: return null
            kept.put("pos", current.positionMs).put("dur", current.durationMs).put("at", current.updatedAt)
        }
        return kept
    }

    private fun watchRows(kind: String): KeyedRows = if (kind == "his") historyDao else progressDao

    /** C2: favourites, custom ordering, custom-category members and series sort from a re-sync snapshot. */
    private fun JSONObject.isAutomaticPreference(): Boolean = has("oid") && optString("kind") in PREFERENCE_KINDS

    /** What waits for an unresolved preference record: as [watchStateToKeep], with the row's current value if purged. */
    private suspend fun preferenceToKeep(e: JSONObject, purging: Boolean): JSONObject? {
        val type = runCatching { MediaType.valueOf(e.getString("t")) }.getOrNull() ?: return null
        val profileId = e.getLong("p")
        val oid = e.getLong("oid")
        val kept = JSONObject(e.toString()).put("v", SNAPSHOT_FORMAT)
        val purgedNow = purging && type != MediaType.EPISODE && !contentExists(type, oid)
        when (e.getString("kind")) {
            "fav" -> favoriteDao.findKeyed(profileId, type, oid)?.let { if (purgedNow) kept.put("at", it.at) } ?: return null
            "order" -> contentOrderDao.findInContext(profileId, type, e.getString("ctx"), oid)?.let { if (purgedNow) kept.put("pos", it.position) } ?: return null
            "member" -> customCategoryDao.findInContext(profileId, type, e.getString("ctx"), oid)?.let { if (purgedNow) kept.put("pos", it.position) } ?: return null
            "sort" -> seriesSortOrderDao.get(profileId, oid)?.let { if (purgedNow) kept.put("sdesc", it.seasonsDescending).put("edesc", it.episodesDescending) } ?: return null
            else -> return null
        }
        return if (purgedNow) kept.put("purged", true) else kept
    }

    private suspend fun preferenceRowExists(e: JSONObject, profileId: Long, type: MediaType, itemId: Long): Boolean = when (e.getString("kind")) {
        "fav" -> favoriteDao.findKeyed(profileId, type, itemId) != null
        "order" -> contentOrderDao.findInContext(profileId, type, e.getString("ctx"), itemId) != null
        "member" -> customCategoryDao.findInContext(profileId, type, e.getString("ctx"), itemId) != null
        else -> seriesSortOrderDao.findRowId(profileId, itemId) != null
    }

    /**
     * C2, automatic records only: the row is moved to the item's current id with whatever the customer last did to it
     * (a Move, a reset, a removal, a new sort); no position or value from before the sync is written. A record kept
     * while its content was missing (or left by an older version) is added only where the item has no row now.
     */
    private suspend fun relinkPreference(e: JSONObject, type: MediaType): Boolean {
        val profileId = profileDao.existingProfileIdOrNull(e.getLong("p")) ?: return true
        val oid = e.getLong("oid")
        val target = (if (sameItem(e, type, oid)) oid else resolveItemId(e, type)) ?: return false
        val kind = e.getString("kind")
        val keptValues = e.optBoolean("purged", false) || (!e.has("v") && !preferenceRowExists(e, profileId, type, oid))
        if (!keptValues) {
            when (kind) {
                "fav" -> favoriteDao.relinkItem(profileId, type, oid, target)
                "order" -> contentOrderDao.relinkItem(profileId, type, e.getString("ctx"), oid, target)
                "member" -> customCategoryDao.relinkItem(profileId, type, e.getString("ctx"), oid, target)
                "sort" -> seriesSortOrderDao.relinkSeries(profileId, oid, target)
            }
            return true
        }
        when (kind) {
            "fav" -> favoriteDao.add(FavoriteEntity(profileId = profileId, mediaType = type, itemId = target, addedAt = e.optLong("at", 0L)))
            "order" -> contentOrderDao.insertIgnore(
                ContentOrderEntity(profileId = profileId, mediaType = type, contextKey = e.getString("ctx"), itemId = target, position = e.getInt("pos")),
            )
            "member" -> customCategoryDao.insertIgnore(
                CustomCategoryMemberEntity(profileId = profileId, mediaType = type, contextKey = e.getString("ctx"), itemId = target, position = e.getInt("pos")),
            )
            "sort" -> seriesSortOrderDao.setOrderIfAbsent(profileId, target, e.optBoolean("sdesc", false), e.optBoolean("edesc", false))
        }
        return true
    }

    private suspend fun contentExists(type: MediaType, id: Long): Boolean = when (type) {
        MediaType.LIVE -> channelDao.getById(id) != null
        MediaType.MOVIE -> movieDao.getById(id) != null
        MediaType.SERIES -> seriesDao.getSeriesById(id) != null
        MediaType.EPISODE -> seriesDao.getEpisodeById(id) != null
    }

    /**
     * Settings' "Clear watch history": the automatic re-sync records of that history waiting for their content are
     * dropped too, so none of them can come back later. Records from a manual backup restore are left as they are.
     * [historyTypes] / [progressTypes] null = every type.
     */
    suspend fun forgetAutomaticWatchState(profileId: Long, historyTypes: Set<MediaType>?, progressTypes: Set<MediaType>?) {
        pending.edit { prefs ->
            val existing = prefs[PENDING_KEY]?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return@edit
            val kept = JSONArray()
            for (i in 0 until existing.length()) {
                val e = existing.getJSONObject(i)
                val type = runCatching { MediaType.valueOf(e.getString("t")) }.getOrNull()
                val types = when (e.optString("kind")) { "his" -> historyTypes; "prog" -> progressTypes; else -> emptySet() }
                val drop = e.isWatchState() && e.optLong("p", -1L) == profileId && (types == null || type in types)
                if (!drop) kept.put(e)
            }
            if (kept.length() == 0) prefs.remove(PENDING_KEY) else prefs[PENDING_KEY] = kept.toString()
        }
    }

    private fun JSONArray.hasSourceSnapshotIds(): Boolean =
        length() > 0 && (0 until length()).all { getJSONObject(it).has("oid") }

    private suspend fun purgeSnapshotOrphans(snapshot: JSONArray) = db.withTransaction {
        val rows = ArrayList<SnapshotRow>(snapshot.length())
        for (i in 0 until snapshot.length()) {
            val e = snapshot.getJSONObject(i)
            val type = runCatching { MediaType.valueOf(e.getString("t")) }.getOrNull() ?: continue
            rows += SnapshotRow(e.optString("kind"), e.getLong("p"), type, e.getLong("oid"))
        }
        // These tables have a unique (profileId, mediaType, itemId) index: one indexed delete per row.
        for (row in rows) {
            when (row.kind) {
                "fav" -> favoriteDao.purgeSnapshotOrphan(row.profileId, row.type, row.itemId)
                "his" -> historyDao.purgeSnapshotOrphan(row.profileId, row.type, row.itemId)
                "prog" -> progressDao.purgeSnapshotOrphan(row.profileId, row.type, row.itemId)
                "sort" -> seriesSortOrderDao.purgeSnapshotOrphan(row.profileId, row.itemId)
            }
        }
        // These two are keyed by folder first, so a one-row delete scanned every row of the profile —
        // minutes to hours under the writer lock with tens of thousands of custom-category members.
        for (batch in snapshotPurgeBatches(rows, SET_PURGE_KINDS)) {
            when (batch.kind) {
                "order" -> contentOrderDao.purgeSnapshotOrphans(batch.profileId, batch.type, batch.itemIds)
                "member" -> customCategoryDao.purgeSnapshotOrphans(batch.profileId, batch.type, batch.itemIds)
            }
        }
    }

    /** Appends records to the pending set (de-duplicated by content), so they heal on a later resolve. */
    private suspend fun addPending(extra: JSONArray) {
        pending.edit { prefs ->
            val existing = prefs[PENDING_KEY]?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
            val seen = HashSet<String>()
            for (i in 0 until existing.length()) seen.add(existing.getJSONObject(i).toString())
            for (i in 0 until extra.length()) {
                val s = extra.getJSONObject(i).toString()
                if (seen.add(s)) existing.put(extra.getJSONObject(i))
            }
            prefs[PENDING_KEY] = existing.toString()
        }
    }

    /** Merge-restore (backup): appends the backup's records to the pending set (deduplicated) and
     *  tries resolving — never drops records already pending for profiles not in the backup. */
    suspend fun importAll(entries: JSONArray?) {
        if (entries != null && entries.length() > 0) addPending(entries)
        resolvePending()
    }

    /**
     * Tries to attach pending records to current content rows. Called after every successful source
     * sync and after a show's episodes load; resolved records are inserted (idempotently — the user
     * data tables have unique (profile, type, item) indices) and removed from the pending set.
     */
    suspend fun resolvePending() {
        val raw = pending.data.first()[PENDING_KEY] ?: return
        val entries = runCatching { JSONArray(raw) }.getOrNull() ?: return
        if (entries.length() == 0) return

        val remaining = resolveAllChunked(entries)
        // Phase 10O: remove only the records resolved here. Writing back the whole remaining list undid a record added
        // (another sync) or dropped (Settings' clear) while this resolution ran.
        val left = HashSet<String>().apply { for (i in 0 until remaining.length()) add(remaining.getJSONObject(i).toString()) }
        val resolved = HashSet<String>().apply { for (i in 0 until entries.length()) entries.getJSONObject(i).toString().let { if (it !in left) add(it) } }
        pending.edit { prefs ->
            val current = prefs[PENDING_KEY]?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return@edit
            val kept = JSONArray()
            for (i in 0 until current.length()) current.getJSONObject(i).let { if (it.toString() !in resolved) kept.put(it) }
            if (kept.length() == 0) prefs.remove(PENDING_KEY) else prefs[PENDING_KEY] = kept.toString()
        }
    }

    /**
     * Resolves and inserts records in chunked transactions (B3): each record used to be 2–4 lookups
     * plus a single-row insert in its OWN write transaction (one fsync each) — a restore of
     * thousands of favorites/history rows became thousands of fsyncs. Per-record failures are
     * still caught individually (a bad record never aborts its chunk); chunking keeps any single
     * transaction short so sync/UI writers aren't starved. Returns the records that didn't resolve.
     */
    private suspend fun resolveAllChunked(entries: JSONArray): JSONArray {
        val unresolved = JSONArray()
        var i = 0
        while (i < entries.length()) {
            val end = minOf(i + RESOLVE_CHUNK, entries.length())
            db.withTransaction {
                for (j in i until end) {
                    val e = entries.getJSONObject(j)
                    val ok = runCatching { resolveAndInsert(e) }.getOrDefault(false)
                    if (!ok) unresolved.put(e)
                }
            }
            i = end
        }
        return unresolved
    }

    // --- export side: content row → stable identity ---

    private suspend fun describe(type: MediaType, itemId: Long): JSONObject? = when (type) {
        MediaType.LIVE -> channelDao.getById(itemId)?.let {
            JSONObject().put("t", type.name).put("src", it.sourceId).putOpt("rid", it.remoteId).put("name", it.name)
        }
        MediaType.MOVIE -> movieDao.getById(itemId)?.let {
            JSONObject().put("t", type.name).put("src", it.sourceId).putOpt("rid", it.remoteId).put("name", it.name)
        }
        MediaType.SERIES -> seriesDao.getSeriesById(itemId)?.let {
            JSONObject().put("t", type.name).put("src", it.sourceId).putOpt("rid", it.remoteId).put("name", it.name)
        }
        MediaType.EPISODE -> {
            val ep = seriesDao.getEpisodeById(itemId) ?: return null
            val show = seriesDao.getSeriesById(ep.seriesId) ?: return null
            JSONObject().put("t", type.name).put("src", show.sourceId)
                .putOpt("srid", show.remoteId).put("sname", show.name)
                .putOpt("rid", ep.remoteId).put("season", ep.seasonNumber).put("ep", ep.episodeNumber)
        }
    }

    // --- restore side: stable identity → current content row ---

    private suspend fun resolveAndInsert(e: JSONObject): Boolean {
        val type = runCatching { MediaType.valueOf(e.getString("t")) }.getOrNull() ?: return true // drop garbage
        if (e.isWatchState()) return relinkWatchState(e, type)
        if (e.isAutomaticPreference()) return relinkPreference(e, type)
        val itemId = resolveItemId(e, type) ?: return false
        return insertResolved(e, type, itemId)
    }

    /**
     * Phase 10O, automatic records (a re-sync snapshot, never a backup): the newest legitimate customer action wins.
     * - The row is moved to the item's current id, keeping its id and whatever the customer last did to it; nothing
     *   captured before the sync is written. A row removed or cleared meanwhile stays removed (GONE).
     * - A record kept when the purge removed its row (or left by an older version) is written only where the item has
     *   no row or an older one.
     * - A profile that no longer exists gets nothing, and nothing goes to another profile instead.
     * Returns false while the item cannot be found yet (the record keeps waiting).
     */
    private suspend fun relinkWatchState(e: JSONObject, type: MediaType): Boolean {
        val profileId = profileDao.existingProfileIdOrNull(e.getLong("p")) ?: return true
        val oid = e.getLong("oid")
        val target = (if (sameItem(e, type, oid)) oid else resolveItemId(e, type)) ?: return false
        val kind = e.getString("kind")
        val olderVersion = !e.has("v")
        val keptValues = e.optBoolean("purged", false) || (olderVersion && watchRows(kind).findKeyed(profileId, type, oid) == null)
        if (!keptValues) {
            if (kind == "his") historyDao.relinkItem(profileId, type, oid, target) else progressDao.relinkItem(profileId, type, oid, target)
            return true
        }
        val at = e.optLong("at", 0L)
        if (kind == "his") {
            historyDao.recordIfNewer(WatchHistoryEntity(profileId = profileId, mediaType = type, itemId = target, watchedAt = at))
        } else {
            progressDao.saveIfNewer(
                PlaybackProgressEntity(profileId = profileId, mediaType = type, itemId = target, positionMs = e.optLong("pos", 0), durationMs = e.optLong("dur", 0), updatedAt = at),
            )
        }
        return true
    }

    /** Whether the content row [id] is still the item the record describes (same source, same provider id or name). */
    private suspend fun sameItem(e: JSONObject, type: MediaType, id: Long): Boolean {
        val src = e.getLong("src")
        val rid = e.optStringOrNull("rid")
        fun same(sourceId: Long, remoteId: String?, name: String): Boolean =
            sourceId == src && if (rid != null) remoteId == rid else name == e.optString("name")
        return when (type) {
            MediaType.LIVE -> channelDao.getById(id)?.let { same(it.sourceId, it.remoteId, it.name) } == true
            MediaType.MOVIE -> movieDao.getById(id)?.let { same(it.sourceId, it.remoteId, it.name) } == true
            MediaType.SERIES -> seriesDao.getSeriesById(id)?.let { same(it.sourceId, it.remoteId, it.name) } == true
            MediaType.EPISODE -> {
                val episode = seriesDao.getEpisodeById(id) ?: return false
                val show = seriesDao.getSeriesById(episode.seriesId) ?: return false
                show.sourceId == src && if (rid != null) episode.remoteId == rid
                else episode.seasonNumber == e.optInt("season") && episode.episodeNumber == e.optInt("ep")
            }
        }
    }

    /** The current content id for a record's stable identity, or null while it is not there. */
    private suspend fun resolveItemId(e: JSONObject, type: MediaType): Long? {
        val src = e.getLong("src")
        val rid = e.optStringOrNull("rid")
        return when (type) {
            MediaType.LIVE -> (rid?.let { channelDao.findByRemote(src, it) } ?: channelDao.findByName(src, e.getString("name")))?.id
            MediaType.MOVIE -> (rid?.let { movieDao.findByRemote(src, it) } ?: movieDao.findByName(src, e.getString("name")))?.id
            MediaType.SERIES -> (rid?.let { seriesDao.findSeriesByRemote(src, it) } ?: seriesDao.findSeriesByName(src, e.getString("name")))?.id
            MediaType.EPISODE -> {
                val srid = e.optStringOrNull("srid")
                val show = (srid?.let { seriesDao.findSeriesByRemote(src, it) } ?: seriesDao.findSeriesByName(src, e.getString("sname")))
                    ?: return null
                (rid?.let { seriesDao.findEpisodeByRemote(show.id, it) }
                    ?: seriesDao.findEpisodeByNumber(show.id, e.getInt("season"), e.getInt("ep")))?.id
            }
        }
    }

    /** Writes a resolved record with its own values: backup restores, and the kinds not re-pointed above. */
    private suspend fun insertResolved(e: JSONObject, type: MediaType, itemId: Long): Boolean {
        val pid = profileDao.resolveExistingProfileId(e.getLong("p")) ?: return false
        val at = e.optLong("at", System.currentTimeMillis())
        return runCatching {
            when (e.getString("kind")) {
                "fav" -> favoriteDao.add(FavoriteEntity(profileId = pid, mediaType = type, itemId = itemId, addedAt = at))
                "his" -> historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = type, itemId = itemId, watchedAt = at))
                "prog" -> progressDao.save(
                    PlaybackProgressEntity(
                        profileId = pid, mediaType = type, itemId = itemId,
                        positionMs = e.optLong("pos", 0), durationMs = e.optLong("dur", 0), updatedAt = at,
                    ),
                )
                "order" -> contentOrderDao.insertAll(
                    listOf(ContentOrderEntity(profileId = pid, mediaType = type, contextKey = e.getString("ctx"), itemId = itemId, position = e.getInt("pos"))),
                )
                "member" -> customCategoryDao.insertAll(
                    listOf(CustomCategoryMemberEntity(profileId = pid, mediaType = type, contextKey = e.getString("ctx"), itemId = itemId, position = e.getInt("pos"))),
                )
                "sort" -> seriesSortOrderDao.setOrder(
                    profileId = pid, seriesId = itemId,
                    seasonsDescending = e.optBoolean("sdesc", false), episodesDescending = e.optBoolean("edesc", false),
                )
            }
            true
        }.getOrDefault(false)
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

    private companion object {
        /** Records per write transaction in [resolveAllChunked]. */
        const val RESOLVE_CHUNK = 500

        /** Phase 10O: re-sync snapshot records written by this version (re-pointed, never replayed). */
        const val SNAPSHOT_FORMAT = 2

        /** C2: the preference kinds re-pointed like history (confirmed stale-restoration defects). */
        val PREFERENCE_KINDS = setOf("fav", "order", "member", "sort")
    }
}

/** Snapshot kinds purged as sets of ids ([snapshotPurgeBatches]) instead of one row at a time. */
private val SET_PURGE_KINDS = setOf("order", "member")

/** One row of a re-sync snapshot, as the orphan purge needs it. */
internal data class SnapshotRow(val kind: String, val profileId: Long, val type: MediaType, val itemId: Long)

/** Ids of one kind, profile and type, deleted in one statement. */
internal data class SnapshotPurgeBatch(val kind: String, val profileId: Long, val type: MediaType, val itemIds: List<Long>)

/**
 * [rows] of [kinds], grouped by kind, profile and type, each id once, at most [chunk] ids a batch.
 * Reference: upstream OwnTV_Core 1de78b1e.
 */
internal fun snapshotPurgeBatches(
    rows: List<SnapshotRow>,
    kinds: Set<String>,
    chunk: Int = tv.own.owntv.core.database.dao.SnapshotPurgeSql.CHUNK,
): List<SnapshotPurgeBatch> =
    rows.filter { it.kind in kinds }
        .groupBy { Triple(it.kind, it.profileId, it.type) }
        .flatMap { (key, group) ->
            group.map { it.itemId }.distinct().chunked(chunk).map { SnapshotPurgeBatch(key.first, key.second, key.third, it) }
        }
