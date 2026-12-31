package tv.own.owntv.core.repository

import android.os.SystemClock
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import tv.own.owntv.core.database.WalGuard
import tv.own.owntv.core.epg.GuidePrune
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.core.database.entity.EpgChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.computeContentHash
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XmltvParser
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Fetches and stores the bulk XMLTV guide for a source (Xtream `xmltv.php`, or a M3U playlist's
 * `url-tvg`). Only programmes overlapping a rolling window are kept, and finished rows are pruned, so
 * the guide stays bounded. The grid reads from [EpgDao]; per-channel now/next still uses Xtream's
 * short-EPG separately.
 */
class EpgRepository(
    private val epgDao: EpgDao,
    private val http: HttpClient,
    private val xtream: XtreamClient,
    private val channelDao: ChannelDao,
    private val customize: CustomizationStore,
    private val settings: SettingsRepository,
    private val context: android.content.Context,
    private val db: tv.own.owntv.core.database.OwnTVDatabase,
    private val bulkInsertHelper: BulkInsertHelper,
    walGuardOverride: WalGuard? = null,
    private val budgets: Budgets = Budgets(),
    /** Phase 10O: whether a catalogue sync is bulk-writing right now (Guide deletions give way to it). */
    private val catalogBusy: () -> Boolean = { tv.own.owntv.core.database.CatalogWriteGate.shared.writing },
) {

    /** Phase 10O: per-run limits of the guide's clean-up steps, and of the programmes compared in memory at once. */
    data class Budgets(
        val preImportPrune: GuidePrune.Budget = PRE_IMPORT_PRUNE_BUDGET,
        val prune: GuidePrune.Budget = PRUNE_BUDGET,
        val staleSweep: GuidePrune.Budget = STALE_SWEEP_BUDGET,
        val trackerCap: Int = MAX_TRACKED_PROGRAMMES,
        /** At most this long per run, Guide deletions wait for a catalogue sync's writes; then they go ahead anyway. */
        val maxDeferMs: Long = MAX_DEFER_MS,
        val deferPollMs: Long = DEFER_POLL_MS,
        /** Below this much free space, deletions never wait: they are how space comes back. */
        val urgentFreeBytes: Long = URGENT_FREE_BYTES,
    )

    /**
     * Phase 10O, measured on the onn: catalogue writes took 3.16 ms per row while the Guide prune was deleting and
     * 0.75 ms while the Guide only downloaded (4.2x). Guide deletions therefore wait before each batch while a
     * catalogue sync is writing, for at most [Budgets.maxDeferMs] per run (so they are never starved), never when
     * storage is short ([Budgets.urgentFreeBytes]), and cancellably. Nothing is persisted or scheduled: what a run
     * leaves is done by the next import or the daily maintenance, as before. The catalogue never waits for the Guide.
     */
    private inner class CatalogYield {
        private var waited = 0L

        fun urgent(): Boolean = walGuard.freeBytes() < budgets.urgentFreeBytes

        suspend fun pause(): Long {
            if (waited >= budgets.maxDeferMs || !catalogBusy() || urgent()) return 0L
            val started = System.nanoTime()
            fun now() = (System.nanoTime() - started) / 1_000_000
            while (catalogBusy() && !urgent() && waited + now() < budgets.maxDeferMs) delay(budgets.deferPollMs)
            val w = now()
            waited += w
            if (w > 0) SafeLog.i("EpgRepository", "EPG clean-up waited for the catalogue sync ms=$w total=$waited")
            return w
        }
    }


    /** Phase 10O: stops a long run of guide writes before it fills the device (see [WalGuard]). */
    private val walGuard: WalGuard = walGuardOverride ?: WalGuard(tv.own.owntv.core.database.RoomWal(db, context))

    /** Bulk guide writes running now: imports, prunes, removals and cache fills (every one of them is in this class). */
    private val bulkWrites = MutableStateFlow(0)

    /**
     * Phase 10O: false while bulk guide writes run, so screens that show the programme count observe it only in
     * between. Room re-runs an observed COUNT after every committed batch; on the onn each run took 12-17 s, so a
     * reader always held an old snapshot, the WAL could never restart, and it grew to 3.5 GB and filled the device.
     */
    val guideWritesIdle: Flow<Boolean> = bulkWrites.map { it == 0 }.distinctUntilChanged()

    private suspend fun <T> bulkWrite(block: suspend () -> T): T {
        bulkWrites.update { it + 1 }
        try {
            return block()
        } finally {
            bulkWrites.update { it - 1 }
        }
    }

    /** Where a source's downloaded XMLTV is cached, so a later smart-match can top up programmes from it
     *  without re-hitting the network (see [storeProgrammesForIdsFromCache]). */
    private fun cacheFile(storeId: Long) = java.io.File(context.cacheDir, "epg_$storeId$EPG_CACHE_SUFFIX")

    /**
     * Where the download is tee'd *while it runs*. It only becomes [cacheFile] once the parse has
     * completed cleanly, so a guide truncated by a network drop is never left behind under the name
     * readers trust (E1). The `.tmp` suffix also keeps it out of [storeProgrammesForIdsFromCache]'s
     * `endsWith(".xmltv")` scan while it's being written.
     */
    private fun tempCacheFile(storeId: Long) = java.io.File(context.cacheDir, "epg_$storeId$EPG_CACHE_TEMP_SUFFIX")

    /**
     * Drop temp caches abandoned by a killed process. Only files older than the cache TTL are touched:
     * a *fresh* `.tmp` may belong to another source syncing right now, and deleting it would silently
     * cost that sync its cache.
     */
    private fun sweepOrphanedTempCaches(now: Long) {
        runCatching {
            context.cacheDir.listFiles()
                ?.forEach { if (isOrphanedEpgTempCache(it.name, it.lastModified(), now, CACHE_TTL_MS)) it.delete() }
        }
    }

    /**
     * Ensure every non-unique `epg_programmes` index exists — the Guide read-index
     * `(sourceId, epgChannelId)` turns the "which channels have guide data" lookup from a
     * multi-second full scan into a fast index scan; the others are Room-declared and get dropped
     * by an eligible fresh EPG bulk import, so this pass must recreate ALL of them (the canonical
     * list is shared with BulkInsertHelper's restore and the migration heal — a missing index would
     * crash the next migration's schema validation). Indexes are **permanent** and
     * **auto-maintained** by SQLite, so this builds them exactly once (in the background) and is an
     * instant no-op every call after. Run at startup (for users who already have EPG) and after
     * each EPG sync (for brand-new EPG).
     */
    suspend fun ensureEpgIndexes() = withContext(Dispatchers.IO) {
        try {
            val startedAt = SystemClock.elapsedRealtime()
            val w = db.openHelper.writableDatabase
            tv.own.owntv.core.database.OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES
                .getValue("epg_programmes")
                .forEach { w.execSQL(it) }
            SafeLog.d("EpgRepository", "ensureEpgIndexes ms=${SystemClock.elapsedRealtime() - startedAt}")
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            SafeLog.w("EpgRepository", "Unable to create EPG guide index", e)
        }
    }

    suspend fun countProgrammes(storeId: Long): Int = withContext(Dispatchers.IO) {
        epgDao.countForSources(listOf(storeId))
    }

    /**
     * The set of normalised EPG ids the user's channels actually reference: every channel's tvg-id plus
     * any persisted smart-match overrides. Public XMLTV feeds carry thousands of channels the user doesn't
     * have, so the bulk sync filters programmes to this set instead of storing the whole feed. Returns null
     * when we can't determine any ids (no channels / no tvg-ids) — caller then stores everything (never
     * filter the guide down to empty).
     */
    private suspend fun neededEpgIds(): Set<String>? {
        val ids = HashSet<String>()
        try {
            channelDao.allEpgChannelIds().forEach { ids.add(it) } // already lower+trim from SQL
        } catch (c: CancellationException) {
            throw c
        } catch (e: NoProgrammesInWindowException) {
            throw e
        } catch (e: Exception) {
            SafeLog.w("EpgRepository", "Unable to read channel EPG ids — using unfiltered guide sync", e)
        }
        ids.addAll(customEpgMatchIds() ?: return null.also {
            SafeLog.w("EpgRepository", "Unable to read custom EPG matches — using unfiltered guide sync")
        })
        return ids.ifEmpty { null }
    }

    /** Guide ids the active profile matched by hand; null when they cannot be read. */
    private suspend fun customEpgMatchIds(): Set<String>? = try {
        val pid = settings.activeProfileId.first()
        if (pid < 0) emptySet() else customize.observe(pid, MediaType.LIVE).first().epgMatches.values.mapTo(HashSet()) { it.trim().lowercase() }
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        SafeLog.w("EpgRepository", "Unable to read custom EPG matches", e)
        null
    }

    /**
     * P2-C: how far back this import keeps each channel's programmes ([tv.own.owntv.core.epg.GuidePastWindow]). Anything
     * it cannot read keeps the full window, so a failed read never loses catch-up programmes.
     */
    private suspend fun guidePastWindow(now: Long, needed: Set<String>?): tv.own.owntv.core.epg.GuidePastWindow {
        val full = tv.own.owntv.core.epg.GuidePastWindow(now, emptyMap(), emptySet(), unfiltered = true)
        if (needed == null) return full
        val archive = try {
            channelDao.catchupEpgIds().associate { it.epgId to it.days }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            SafeLog.w("EpgRepository", "Unable to read catch-up channels — keeping the full guide past", e)
            return full
        }
        val custom = customEpgMatchIds() ?: return full
        return tv.own.owntv.core.epg.GuidePastWindow(now, archive, custom, unfiltered = false)
    }
    /** The guide URL for a source, or null if it has no EPG feed. A manual EPG URL always wins. */
    fun guideUrl(source: SourceEntity): String? = when (source.type) {
        SourceType.XTREAM -> source.epgUrl?.takeIf { it.isNotBlank() } ?: xtream.xmltvUrl(source)
        SourceType.M3U -> source.epgUrl?.takeIf { it.isNotBlank() }
        SourceType.LOCAL_BACKUP -> null
        // Stalker: user-pasted XMLTV, or the portal-advertised one adopted into epgUrl at sync
        // (StalkerSyncer.adoptPortalXmltvUrl, Phase E §5.5). Bulk get_epg_info is never used (OOM risk).
        SourceType.STALKER -> source.epgUrl?.takeIf { it.isNotBlank() }
    }

    fun hasGuide(source: SourceEntity): Boolean = guideUrl(source) != null

    /** Refresh one playlist source's guide (used by the one-time migration). Returns programmes written. */
    suspend fun refresh(source: SourceEntity, onProgress: (channels: Int, programmes: Int) -> Unit = { _, _ -> }): Int {
        val url = guideUrl(source) ?: return 0
        return refreshUrl(source.id, url, source.userAgent, onProgress)
    }

    /** Every guide import goes through here, one at a time (see [EpgImportGate]). */
    private val importGate = tv.own.owntv.core.epg.EpgImportGate()

    /**
     * Download [url] (XMLTV, gzip-aware) into the guide tables keyed by [storeId], keeping only the
     * rolling window. Used for standalone EPG sources (negative ids). Throws on network/parse failure.
     * Waits for any import already running. [onSuccess] (programmes written) runs before the next import
     * may start — record the guide as synced there, see [tv.own.owntv.core.epg.EpgImportGate].
     */
    suspend fun refreshUrl(
        storeId: Long,
        url: String,
        userAgent: String?,
        onProgress: (channels: Int, programmes: Int) -> Unit = { _, _ -> },
        onSuccess: suspend (programmes: Int) -> Unit = {},
    ): Int = importGate.exclusive(onSuccess) { bulkWrite { refreshUrlExclusive(storeId, url, userAgent, onProgress) } }

    /** Whether a guide import is running right now (a hint for the worker; [tryRefreshUrlIfStillNeeded] decides). */
    fun isImportRunning(): Boolean = importGate.isBusy

    /**
     * [refreshUrl] for automatic runs. Never waits for another import (4.6.1): [Turn.Busy] when one holds
     * the gate, so the worker can defer instead of spending Android's job window queued. With the gate,
     * [stillNeeded] decides whether the import is still worth doing ([Turn.NotNeeded] when another import
     * refreshed this source meanwhile).
     */
    suspend fun tryRefreshUrlIfStillNeeded(
        storeId: Long,
        url: String,
        userAgent: String?,
        stillNeeded: suspend () -> Boolean,
        onProgress: (channels: Int, programmes: Int) -> Unit = { _, _ -> },
        onSuccess: suspend (programmes: Int) -> Unit = {},
    ): tv.own.owntv.core.epg.EpgImportGate.Turn<Int> =
        importGate.tryExclusiveIfStillNeeded(stillNeeded, onSuccess) { bulkWrite { refreshUrlExclusive(storeId, url, userAgent, onProgress) } }

    private suspend fun refreshUrlExclusive(
        storeId: Long,
        url: String,
        userAgent: String?,
        onProgress: (channels: Int, programmes: Int) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val startedAt = SystemClock.elapsedRealtime()
        val from = now - WINDOW_BACK_MS
        val to = now + WINDOW_AHEAD_MS
        walGuard.beforeRun() // Phase 10O: never start an import on a device that is already short of space
        val globallyEmpty = bulkInsertHelper.tableIsEmpty("epg_programmes")
        val sourceEmpty = epgDao.countForSources(listOf(storeId)) == 0
        val freshSource = sourceEmpty

        // Filter programmes to the channels the user actually has (tvg-ids + persisted matches). Public
        // feeds carry far more channels than the user owns, so this is the single biggest sync speedup —
        // ~10–20× fewer rows. We still store ALL <channel> entries (cheap, needed as smart-match candidates).
        // Null = couldn't determine any ids → don't filter (never reduce the guide to empty).
        // STORAGE-001: expired programmes are removed FIRST, on every attempt. The prune used to run only after
        // the import, so a large guide that Android kept stopping (or that failed) never pruned at all, and each
        // attempt added days without removing any. Bounded batches, cancellable between them.
        val catalogYield = CatalogYield()
        try {
            // Phase 10O: while a catalogue sync is writing, the prune waits for after the import (it runs there anyway).
            if (catalogBusy() && !catalogYield.urgent()) {
                Log.i("EpgRepository", "EPG pre-import prune deferred: a catalogue sync is writing")
            } else {
                pruneExpired(now, budgets.preImportPrune, catalogYield)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // Phase 10O: the onn ran out of storage here, and the import still started. A storage failure ends the run.
            if (WalGuard.isStorageFailure(e)) throw e
            SafeLog.w("EpgRepository", "EPG pre-import prune failed", e)
        }
        // STORAGE-002: what the source covered before this run, for the incomplete-guide guard below.
        val channelsBefore = if (sourceEmpty) 0 else epgDao.channelsInWindow(storeId, from, to)
        val needed = neededEpgIds()
        SafeLog.d("EpgRepository", "EPG channel filter sourceId=$storeId ids=${needed?.size ?: 0} active=${needed != null}")
        // P2-C: past only where retention keeps it, and a feed's second copy of a programme dropped while reading.
        val past = guidePastWindow(now, needed)
        val feedDedupe = tv.own.owntv.core.epg.FeedDedupe()
        var outsidePast = 0
        var inFeedRepeats = 0
        val chunkSize = if (freshSource) BulkInsertHelper.CHUNK_FRESH else BulkInsertHelper.CHUNK
        val channels = LinkedHashMap<String, EpgChannelEntity>()
        val channelsWithProgrammes = HashSet<String>()
        val buffer = ArrayList<EpgProgrammeEntity>(chunkSize)
        // Per-channel, lazily-loaded and capped hash tracker: huge guides (millions of programme rows)
        // must never be mirrored into one giant in-memory map on a low-RAM TV box. Channels beyond the
        // cap degrade to write-through (REPLACE on the natural-key unique index keeps that correct).
        val hashTracker = ProgrammeHashTracker(epgDao, storeId, freshSource, budgets.trackerCap)
        var processedCount = 0
        var writtenCount = 0
        var inserted = 0
        var updated = 0
        var skipped = 0
        var parseCompleted = false
        // Set when the download or parse stopped part-way. The rows read so far are kept, but the import
        // is NOT reported as a success: it is rethrown at the end, so callers never stamp lastSyncAt
        // (which would make a half guide look fresh and skip retries for a day).
        var incomplete: Exception? = null
        var removedProgrammes = 0
        var removedChannels = 0

        // Stream the feed: parse it as it downloads (no waiting for the whole file) while ALSO teeing the raw
        // bytes into a local cache file. The retained file lets a later smart-match top up just that channel's
        // programmes without another network round-trip — without slowing the live sync. The first
        // replacement batch is committed atomically so readers keep seeing the old guide until the new rows
        // are ready.
        // …tee'd to a temp name and promoted only on a clean parse: a truncated file would otherwise be
        // indistinguishable from a complete one for a full day, and a smart-match reading it would
        // conclude the missing channels simply have no schedule.
        val file = cacheFile(storeId)
        val tmpFile = tempCacheFile(storeId)
        sweepOrphanedTempCaches(now)
        suspend fun storeProgrammes(batch: List<EpgProgrammeEntity>) {
            if (batch.isEmpty()) return
            val startedAt = SystemClock.elapsedRealtime()
            db.withTransaction {
                epgDao.upsertProgrammes(batch)
            }
            SafeLog.d(
                "EpgRepository",
                "EPG batch store sourceId=$storeId rows=${batch.size} writeMs=${SystemClock.elapsedRealtime() - startedAt}",
            )
            walGuard.afterBatch()
        }
        try {
            bulkInsertHelper.withOptimizedBulkInsert(
                "epg_programmes",
                ftsTable = null,
                eligible = globallyEmpty,
                ftsOnly = false,
            ) {
                tmpFile.outputStream().use { out ->
                    http.get(url, userAgent, maxAttempts = EPG_DOWNLOAD_ATTEMPTS) { input ->
                        XmltvParser.parse(
                            TeeInputStream(input, out),
                            onChannel = { id, name, icon ->
                                // Ids are stored normalized (trim+lowercase) so guide lookups can use the
                                // (epgChannelId, startMs) index directly — XMLTV ids often differ from the
                                // panel's epg_channel_id only in case.
                                val key = id.trim().lowercase()
                                channels.getOrPut(key) {
                                    EpgChannelEntity(sourceId = storeId, epgChannelId = key, displayName = name, iconUrl = icon)
                                }
                            },
                            onProgramme = { channelId, startMs, stopMs, title, desc ->
                                val key = channelId.trim().lowercase()
                                if (stopMs > from && startMs < to && (needed == null || key in needed)) {
                                  if (stopMs <= past.from(key)) {
                                    outsidePast++
                                  } else if (!feedDedupe.accept(key, startMs, stopMs, title)) {
                                    // dropped: counted by feedDedupe
                                  } else {
                                    channelsWithProgrammes.add(key)
                                    val programme = EpgProgrammeEntity(
                                        sourceId = storeId,
                                        epgChannelId = key,
                                        startMs = startMs,
                                        stopMs = stopMs,
                                        title = title,
                                        description = desc,
                                    )
                                    val hash = programme.computeContentHash()
                                    when (val decision = hashTracker.observe(key, startMs, hash)) {
                                        is ProgrammeDecision.New -> {
                                            buffer.add(programme.copy(contentHash = hash))
                                            inserted++
                                        }
                                        is ProgrammeDecision.Changed -> {
                                            buffer.add(programme.copy(id = decision.id, contentHash = hash))
                                            updated++
                                        }
                                        ProgrammeDecision.Unchanged -> skipped++
                                        // P2-C: a second programme at a start this run already took: the first wins.
                                        ProgrammeDecision.Repeat -> inFeedRepeats++
                                        // Over the memory cap (or duplicate-in-feed fallback): write through —
                                        // the unique (sourceId, epgChannelId, startMs) index + REPLACE dedupe.
                                        ProgrammeDecision.WriteThrough -> {
                                            buffer.add(programme.copy(contentHash = hash))
                                            inserted++
                                        }
                                    }
                                    processedCount++
                                    if (buffer.size >= chunkSize) {
                                        val batchSize = buffer.size
                                        storeProgrammes(buffer.toList())
                                        writtenCount += batchSize
                                        buffer.clear()
                                        onProgress(channelsWithProgrammes.size, processedCount)
                                    } else if (processedCount == 1 || processedCount % PROGRESS_PROGRAMME_STEP == 0) {
                                        onProgress(channelsWithProgrammes.size, processedCount)
                                    }
                                  }
                                }
                            },
                            channelFilter = needed,
                        )
                    }
                }
                if (buffer.isNotEmpty()) {
                    val batchSize = buffer.size
                    storeProgrammes(buffer.toList())
                    writtenCount += batchSize
                    buffer.clear()
                }
                if (channels.isNotEmpty()) {
                    val channelsStartedAt = SystemClock.elapsedRealtime()
                    epgDao.upsertChannels(channels.values.toList())
                    SafeLog.d(
                        "EpgRepository",
                        "EPG channels store sourceId=$storeId rows=${channels.size} ms=${SystemClock.elapsedRealtime() - channelsStartedAt}",
                    )
                }
                parseCompleted = true
            }
            if (parseCompleted && channels.isNotEmpty() && processedCount == 0) {
                throw NoProgrammesInWindowException()
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: NoProgrammesInWindowException) {
            throw e
        } catch (e: Exception) {
            // Phase 10O: out of storage (or the guard stopped the run first). Writing what is buffered would only fail
            // again; the rows already committed stay, and the run ends as a failure.
            if (WalGuard.isStorageFailure(e)) {
                SafeLog.w("EpgRepository", "EPG sync stopped: storage (written=$writtenCount accepted=$processedCount)", e)
                throw e
            }
            // Network drop or an unrecoverable parse position. Keep whatever we already pulled — a partial
            // guide beats none — and only fail outright if we got nothing at all.
            if (writtenCount == 0 && buffer.isEmpty() && channels.isEmpty()) throw e
            if (buffer.isNotEmpty()) {
                val batchSize = buffer.size
                storeProgrammes(buffer.toList())
                writtenCount += batchSize
                buffer.clear()
            }
            if (channels.isNotEmpty()) {
                val channelsStartedAt = SystemClock.elapsedRealtime()
                epgDao.upsertChannels(channels.values.toList())
                SafeLog.d(
                    "EpgRepository",
                    "EPG channels store sourceId=$storeId rows=${channels.size} ms=${SystemClock.elapsedRealtime() - channelsStartedAt}",
                )
            }
            SafeLog.w("EpgRepository", "EPG sync incomplete — keeping partial (written=$writtenCount accepted=$processedCount inserted=$inserted updated=$updated skipped=$skipped)", e)
            incomplete = e
        } finally {
            // The rows already written stay (a partial guide still beats none) — only the *cache file*
            // is held to a completeness bar, because unlike the rows it gets re-read later as if it were
            // the whole feed. Anything short of a clean parse leaves the previous good cache in place.
            if (parseCompleted && tmpFile.length() > 0) {
                if (!(file.delete() || !file.exists()) || !tmpFile.renameTo(file)) {
                    SafeLog.w("EpgRepository", "EPG cache promote failed storeId=$storeId — cache skipped this run")
                }
            }
            if (tmpFile.exists()) tmpFile.delete() // no-op after a successful rename
        }
        hashTracker.finish()
        if (parseCompleted) {
            if (GuideSweepGuard.allows(channelsBefore, channelsWithProgrammes.size)) {
                // Phase 10O: the guide is stored by now, so the clean-up is bounded and a storage stop ends only the clean-up.
                removedProgrammes = afterImport("stale sweep") { sweepStale(storeId, hashTracker, catalogYield) } ?: 0
                // Channels that had programmes count as present even when the feed lists no <channel> entry for them:
                // a feed without those entries used to read as "every channel left" and removed the guide it had just stored.
                removedChannels = afterImport("channel prune") { pruneRemovedChannels(storeId, channels.keys + channelsWithProgrammes) } ?: 0
            } else {
                // A feed that suddenly covers far fewer channels is more likely a short answer from the provider
                // than a real line-up change: keep the stored guide (the age prune still bounds it).
                SafeLog.w("EpgRepository", "EPG stale sweep skipped sourceId=$storeId channels before=$channelsBefore now=${channelsWithProgrammes.size}")
            }
        }
        afterImport("expiry prune") { pruneExpired(now, budgets.prune, catalogYield) }
        walGuard.finish()
        ensureEpgIndexes() // new/refreshed EPG → make sure the Guide read-index exists (no-op if already there)
        val analyzeStartedAt = SystemClock.elapsedRealtime()
        runCatching { bulkInsertHelper.analyzeTables("epg_programmes", "epg_channels") }
            .onSuccess {
                SafeLog.d("EpgRepository", "EPG analyze sourceId=$storeId ms=${SystemClock.elapsedRealtime() - analyzeStartedAt}")
            }
            .onFailure { SafeLog.w("EpgRepository", "Unable to analyze EPG tables", it) }
        onProgress(channelsWithProgrammes.size, processedCount)
        SafeLog.i(
            "EpgRepository",
            "EPG incremental sync sourceId=$storeId inserted=$inserted updated=$updated skipped=$skipped removedProgrammes=$removedProgrammes removedChannels=$removedChannels " +
                "outsidePast=$outsidePast feedCopies=${feedDedupe.dropped} repeats=$inFeedRepeats " +
                "accepted=$processedCount written=$writtenCount incomplete=${incomplete != null} " +
                "ms=${SystemClock.elapsedRealtime() - startedAt}",
        )
        incomplete?.let { throw it }
        writtenCount
    }

    class NoProgrammesInWindowException : java.io.IOException()

    /**
     * STORAGE-001: delete programmes that finished before the retention window, in bounded batches (each one a
     * short transaction on the `stopMs` index), checking for cancellation between them. Imports call it inside
     * the import gate; anything else uses [maintainWhenIdle] so it never overlaps one. Returns rows deleted.
     */
    suspend fun pruneExpired(
        now: Long = System.currentTimeMillis(),
        budget: GuidePrune.Budget = budgets.prune,
    ): Int = pruneExpired(now, budget, CatalogYield())

    private suspend fun pruneExpired(now: Long, budget: GuidePrune.Budget, catalogYield: CatalogYield): Int = withContext(Dispatchers.IO) {
        bulkWrite {
            val before = now - WINDOW_BACK_MS
            // Phase 10O: bounded per run, reported as it goes, and stopped by the storage guard between batches.
            val result = GuidePrune.run(
                budget = budget,
                batchSize = PRUNE_BATCH,
                clock = SystemClock::elapsedRealtime,
                batch = {
                    currentCoroutineContext().ensureActive()
                    epgDao.pruneBatch(before, PRUNE_BATCH)
                },
                afterBatch = walGuard::afterBatch,
                report = { SafeLog.i("EpgRepository", "EPG prune progress removed=${it.removed} batches=${it.batches} ms=${it.ms}") },
                pause = catalogYield::pause,
            )
            walGuard.finish()
            SafeLog.i(
                "EpgRepository",
                "EPG prune removed=${result.removed} batches=${result.batches} complete=${result.complete} ms=${result.ms}",
            )
            result.removed
        }
    }

    /**
     * Run [block] only while no guide import is running, holding the import gate so none starts meanwhile
     * (STORAGE-003: maintenance must not overlap an import). Never waits: null when an import holds the gate.
     */
    suspend fun <T : Any> maintainWhenIdle(block: suspend () -> T): T? =
        when (val turn = importGate.tryExclusiveIfStillNeeded({ true }) { block() }) {
            is tv.own.owntv.core.epg.EpgImportGate.Turn.Ran -> turn.value
            else -> null
        }

    /**
     * Phase 10O: clean-up after an import that is already stored. A storage stop ends the clean-up and is logged; the
     * import still succeeds, because the guide itself is complete. Anything else (and cancellation) propagates as before.
     */
    private suspend fun <T> afterImport(step: String, block: suspend () -> T): T? = try {
        block()
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        if (!WalGuard.isStorageFailure(e)) throw e
        SafeLog.w("EpgRepository", "EPG $step stopped for storage; the imported guide is kept", e)
        null
    }

    /**
     * STORAGE-002: programmes the feed no longer carries (an 18:00 to 18:05 shift leaves both rows, overlapping), after
     * a complete parse. First the rows the tracker found while reading, then the channels past its memory cap, compared
     * with their stored rows one channel at a time. Phase 10O, from the onn: the second part ran for 15.6 minutes with
     * no limit (1,379,935 rows). Now both share one budget ([Budgets.staleSweep]), [PRUNE_BATCH] rows per transaction,
     * the storage guard after each, progress in the log. What is left is found again by the next import, which
     * compares every channel afresh.
     */
    private suspend fun sweepStale(sourceId: Long, tracker: ProgrammeHashTracker, catalogYield: CatalogYield): Int {
        val tracked = tracker.staleIds()
        var next = 0
        val untracked = tracker.untrackedSeen().entries.iterator()
        val result = GuidePrune.run(
            budget = budgets.staleSweep,
            batchSize = PRUNE_BATCH,
            clock = SystemClock::elapsedRealtime,
            batch = {
                currentCoroutineContext().ensureActive()
                val ids = ArrayList<Long>(PRUNE_BATCH)
                while (ids.size < PRUNE_BATCH && next < tracked.size) ids.add(tracked[next++])
                while (ids.size < PRUNE_BATCH && untracked.hasNext()) {
                    val (channel, seen) = untracked.next()
                    epgDao.epgHashesForChannel(sourceId, channel).forEach { if (!seen.contains(it.startMs)) ids.add(it.id) }
                }
                if (ids.isNotEmpty()) db.withTransaction { ids.chunked(QUERY_CHUNK).forEach { epgDao.deleteProgrammesByIds(it) } }
                ids.size
            },
            afterBatch = walGuard::afterBatch,
            report = { SafeLog.i("EpgRepository", "EPG stale sweep progress removed=${it.removed} batches=${it.batches} ms=${it.ms}") },
            pause = catalogYield::pause,
        )
        SafeLog.i(
            "EpgRepository",
            "EPG stale sweep sourceId=$sourceId removed=${result.removed} batches=${result.batches} complete=${result.complete} " +
                "untracked=${tracker.overflowed} ms=${result.ms}",
        )
        return result.removed
    }

    /**
     * Channels no longer in the feed: their channel rows and programmes, [REMOVED_CHANNEL_CHUNK] channels per statement.
     * Phase 10O: these used to go 500 channels per statement, or, for a feed with no channel at all, the whole source
     * in one. Removing rows is how space comes back, so storage never stops it; the log is checkpointed between statements.
     */
    private suspend fun pruneRemovedChannels(sourceId: Long, seenChannelIds: Set<String>): Int {
        val startedAt = SystemClock.elapsedRealtime()
        val stale = epgDao.epgChannelIdsForSource(sourceId).filterNot(seenChannelIds::contains)
        stale.chunked(REMOVED_CHANNEL_CHUNK).forEach {
            currentCoroutineContext().ensureActive()
            epgDao.deleteChannelsByEpgIds(sourceId, it)
            // The tracker never loads channels absent from the feed, so their programmes are dropped here.
            epgDao.deleteProgrammesForChannels(sourceId, it)
            walGuard.finish()
        }
        SafeLog.d("EpgRepository", "EPG channel prune sourceId=$sourceId stale=${stale.size} ms=${SystemClock.elapsedRealtime() - startedAt}")
        return stale.size
    }

    /**
     * Top up programmes for newly-matched [epgIds] from the **cached** XMLTV file(s) — no network. Used right
     * after a smart-match so the channels' guide fills in instantly (the bulk sync filters to the channels you
     * have, so a freshly-matched id wasn't stored). Parses each cache file ONCE for the whole id set. Returns
     * false if there's no fresh (≤24h) cache to read — the caller then does a full network re-sync.
     */
    suspend fun storeProgrammesForIdsFromCache(epgIds: Set<String>): Boolean = withContext(Dispatchers.IO) { bulkWrite { storeFromCache(epgIds) } }

    private suspend fun storeFromCache(epgIds: Set<String>): Boolean = withContext(Dispatchers.IO) {
        val keys = epgIds.map { it.trim().lowercase() }.filterTo(HashSet()) { it.isNotBlank() }
        if (keys.isEmpty()) return@withContext true
        val now = System.currentTimeMillis()
        val from = now - WINDOW_BACK_MS; val to = now + WINDOW_AHEAD_MS
        // Only promoted (complete) caches are eligible — an in-flight or abandoned `.xmltv.tmp` is
        // excluded by name, so a truncated download can't be mistaken for the whole feed (E1).
        val files = context.cacheDir.listFiles()
            ?.filter { isUsableEpgCache(it.name, it.length(), it.lastModified(), now, CACHE_TTL_MS) }
            ?: emptyList<java.io.File>()
        if (files.isEmpty()) return@withContext false // no fresh cache → caller falls back to a network re-sync
        SafeLog.d("EpgRepository", "Cached EPG channel filter ids=${keys.size} files=${files.size}")

        val storeFiles = files.mapNotNull { f ->
            epgCacheStoreId(f.name)?.let { it to f }
        }
        val storeIds = storeFiles.map { it.first }
        val collected = HashMap<String, MutableList<EpgProgrammeEntity>>()
        // P2-C: the same past window, copy filter and first-copy rule as the import, or a channel whose feed holds only
        // old programmes is emptied by every sync and filled again here after every catalog sync (seen on the onn).
        val past = guidePastWindow(now, keys)
        for ((storeId, file) in storeFiles) {
            val feedDedupe = tv.own.owntv.core.epg.FeedDedupe() // per feed: each feed's rows are its own
            val starts = HashMap<String, HashSet<Long>>()
            var foundHere = 0
            runCatching {
                file.inputStream().use { input ->
                    XmltvParser.parse(
                        input,
                        onChannel = { _, _, _ -> },
                        onProgramme = { channelId, startMs, stopMs, title, desc ->
                            val key = channelId.trim().lowercase()
                            if (key in keys && stopMs > from && startMs < to && stopMs > past.from(key) &&
                                feedDedupe.accept(key, startMs, stopMs, title) && starts.getOrPut(key) { HashSet() }.add(startMs)
                            ) {
                                collected.getOrPut(key) { ArrayList() }
                                    .add(EpgProgrammeEntity(sourceId = storeId, epgChannelId = key, startMs = startMs, stopMs = stopMs, title = title, description = desc))
                                foundHere++
                            }
                        },
                        channelFilter = keys,
                    )
                }
            }.onFailure { SafeLog.w("EpgRepository", "cacheFill parse failed storeId=$storeId (other sources unaffected)", it) }
        }

        var insertedTotal = 0
        var sinceCheck = 0
        for ((key, rows) in collected) {
            if (rows.isEmpty()) continue
            epgDao.clearChannelForSources(key, storeIds)
            rows.chunked(QUERY_CHUNK).forEach { epgDao.upsertProgrammes(it) }
            insertedTotal += rows.size
            sinceCheck += rows.size
            // Phase 10O: a fill for many channels is a bulk write too; the storage guard runs every PRUNE_BATCH rows.
            if (sinceCheck >= PRUNE_BATCH) {
                walGuard.afterBatch()
                sinceCheck = 0
            }
        }
        walGuard.finish()
        // Report handled ONLY if the cache actually yielded programmes for a requested id. A fresh cache
        // that contains none of them (stale file, or a channel whose programmes weren't in the earlier
        // tee'd download) must fall through to a network re-sync — the match is now persisted, so the
        // re-sync's channel filter includes it and will fetch the missing schedule. Returning true here
        // used to leave a just-matched channel permanently empty with no fallback.
        insertedTotal > 0
    }

    /**
     * Fill guide gaps left by a catalog sync that finished after the guide sync started (S9).
     *
     * [refreshUrl] filters the feed down to the channels the user owns, and reads that set **once**,
     * at the start. Sync a playlist and a guide at the same time and every channel the playlist
     * hadn't written yet is treated as "not mine" and skipped — the sync still reports success, and
     * the missing programmes stay missing until the user happens to re-sync EPG. (Observed: a guide
     * synced alongside a Stalker import stored 130k programmes; the same feed re-synced afterwards
     * stored 220k.) The same hole opens whenever a later resync adds channels.
     *
     * This runs after a catalog sync and repairs it **from the cached feed — no network**. Only
     * channels with no guide data at all are considered, so a normal resync finds nothing and does no
     * work beyond one indexed query. Returns the number of channels it filled.
     *
     * Deliberately never starts a download: EPG is opt-in, and no cache means the user hasn't synced
     * a guide for this feed yet.
     */
    suspend fun fillGuideGapsForSource(sourceId: Long): Int = withContext(Dispatchers.IO) { bulkWrite { fillGuideGaps(sourceId) } }

    private suspend fun fillGuideGaps(sourceId: Long): Int = withContext(Dispatchers.IO) {
        // Nothing to repair before the user has ever synced a guide — and without this the query
        // below would return every channel the source has.
        if (bulkInsertHelper.tableIsEmpty("epg_programmes")) return@withContext 0
        // P2-C: a guide import is writing right now (seen on the onn: the catalogue sync finished 30 s into the first
        // import, so 12,821 channels looked empty and the whole feed was parsed twice at once). The import fills them;
        // nothing is remembered, so the next catalogue sync looks again.
        if (importGate.isBusy) {
            SafeLog.i("EpgRepository", "guide gap fill sourceId=$sourceId skipped — a guide import is running")
            return@withContext 0
        }
        val missing = channelDao.epgChannelIdsWithoutProgrammes(sourceId)
            .filterTo(HashSet()) { it.isNotBlank() }
        if (missing.isEmpty()) return@withContext 0

        // Most channels without guide data are not a gap at all — their tvg-id simply isn't in any
        // feed the user subscribes to (observed in the field: 760 of 11,527). Parsing the whole
        // cached XMLTV for those takes ~14s and will never find anything, so don't repeat an attempt
        // that already came up empty against the same missing set and the same cache files. Held in
        // memory only: one wasted pass per process is a fair price for never persisting a decision
        // that could go stale.
        val fingerprint = "${missing.size}|${missing.hashCode()}|${cacheFingerprint()}"
        if (futileGapFills[sourceId] == fingerprint) {
            SafeLog.d("EpgRepository", "guide gap fill sourceId=$sourceId skipped — same gap and same cache as the last empty attempt")
            return@withContext 0
        }
        SafeLog.i("EpgRepository", "guide gap fill sourceId=$sourceId channelsWithoutProgrammes=${missing.size}")
        val filled = runCatching { storeProgrammesForIdsFromCache(missing) }
            .onFailure { SafeLog.w("EpgRepository", "guide gap fill failed sourceId=$sourceId", it) }
            .getOrDefault(false)
        // A false return means no fresh cache, or the cache genuinely carries nothing for these ids
        // (they may simply not be in this feed) — either way there is nothing more to do offline.
        val remaining = if (filled) channelDao.epgChannelIdsWithoutProgrammes(sourceId).size else missing.size
        val repaired = (missing.size - remaining).coerceAtLeast(0)
        SafeLog.i("EpgRepository", "guide gap fill done sourceId=$sourceId repaired=$repaired stillMissing=$remaining")
        if (repaired == 0) futileGapFills[sourceId] = fingerprint else futileGapFills.remove(sourceId)
        repaired
    }

    /** Per-source fingerprint of the last gap fill that found nothing — see [fillGuideGapsForSource]. */
    private val futileGapFills = java.util.concurrent.ConcurrentHashMap<Long, String>()

    /** Identifies the current set of usable cache files, so a new/refreshed guide invalidates a skip. */
    private fun cacheFingerprint(): String {
        val now = System.currentTimeMillis()
        return context.cacheDir.listFiles()
            ?.filter { isUsableEpgCache(it.name, it.length(), it.lastModified(), now, CACHE_TTL_MS) }
            ?.sortedBy { it.name }
            ?.joinToString(",") { "${it.name}:${it.length()}:${it.lastModified()}" }
            .orEmpty()
    }

    /** An InputStream that mirrors every byte it reads into [out] — lets us parse a download while caching it. */
    private class TeeInputStream(
        private val src: java.io.InputStream,
        private val out: java.io.OutputStream,
    ) : java.io.InputStream() {
        override fun read(): Int { val b = src.read(); if (b >= 0) out.write(b); return b }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = src.read(b, off, len); if (n > 0) out.write(b, off, n); return n
        }
        override fun close() = src.close() // the caller owns [out] (closed by its own use{})
    }

    /** Drop a removed EPG source's stored programmes, channels and cached download (see [clearStoredGuide]). */
    suspend fun clear(storeId: Long) { clearStoredGuide(storeId) }

    /**
     * STORAGE-005: remove everything stored for one guide id: its programmes in bounded batches ([PRUNE_BATCH]
     * rows per transaction, cancellable between them), its channels, and its promoted XMLTV cache file. Returns
     * the programmes removed. An in-flight `.xmltv.tmp` is left to the age-based temp sweep, never deleted here.
     */
    suspend fun clearStoredGuide(storeId: Long): Int = withContext(Dispatchers.IO) { bulkWrite { clearGuide(storeId) } }

    private suspend fun clearGuide(storeId: Long): Int = withContext(Dispatchers.IO) {
        var removed = 0
        while (true) {
            ensureActive()
            val n = epgDao.clearSourceBatch(storeId, PRUNE_BATCH)
            removed += n
            if (n < PRUNE_BATCH) break
            // Phase 10O: checkpoint only. Removing a guide is how space comes back, so storage never stops it.
            walGuard.finish()
        }
        walGuard.finish()
        epgDao.clearChannelsForSource(storeId)
        runCatching { cacheFile(storeId).delete() }
        futileGapFills.remove(storeId)
        removed
    }

    /** STORAGE-005: guide ids with stored rows or a promoted cache file (the orphan sweep compares them with the live ids). */
    suspend fun storedGuideIds(): Set<Long> = withContext(Dispatchers.IO) {
        val ids = epgDao.storedGuideSourceIds().toMutableSet()
        context.cacheDir.listFiles()?.forEach { f -> epgCacheStoreId(f.name)?.let(ids::add) }
        ids
    }

    /**
     * STORAGE-005: delete promoted XMLTV caches that can never be read again — older than the cache TTL, so
     * [isUsableEpgCache] already rejects them (a whole uncompressed feed each, often 50–200 MB). The next refresh
     * of that guide writes a fresh one. Call with the import gate held.
     */
    fun sweepExpiredGuideCaches(now: Long): Int = runCatching {
        context.cacheDir.listFiles()
            ?.filter { isExpiredEpgCache(it.name, it.lastModified(), now, CACHE_TTL_MS) && it.delete() }
            ?.size ?: 0
    }.getOrDefault(0)

    companion object {
        // Keep up to ~7 days of just-aired programmes so the Guide can browse a long catch-up archive
        // (still bounded, and ultimately limited by how much past data the EPG feed actually provides —
        // many xmltv.php feeds only return 1–2 days of past programmes, so storage rarely reaches 7 days).
        private const val WINDOW_BACK_MS = 7L * 24 * 60 * 60 * 1000
        private const val WINDOW_AHEAD_MS = 48L * 60 * 60 * 1000 // and 48h ahead
        private const val QUERY_CHUNK = 500
        /** Channels per removal statement: each one takes all of its programmes with it. */
        internal const val REMOVED_CHANNEL_CHUNK = 20
        /** Rows per expiry-prune transaction (STORAGE-001). */
        internal const val PRUNE_BATCH = 5_000

        /** Phase 10O: at most 300,000 rows or two minutes per run; the next import or maintenance run continues. */
        internal val PRUNE_BUDGET = GuidePrune.Budget(maxBatches = 60, maxMs = 120_000L)

        /** Before a download: short, so the new guide arrives sooner; the prune after the import continues the work. */
        internal val PRE_IMPORT_PRUNE_BUDGET = GuidePrune.Budget(maxBatches = 12, maxMs = 30_000L)

        /** Programmes the feed no longer carries: at most 300,000 rows or two minutes per import; the next import finds the rest. */
        internal val STALE_SWEEP_BUDGET = GuidePrune.Budget(maxBatches = 60, maxMs = 120_000L)
        private const val CACHE_TTL_MS = 24L * 60 * 60 * 1000 // reuse a cached XMLTV for incremental matches up to 24h
        private const val PROGRESS_PROGRAMME_STEP = 500
        private const val EPG_DOWNLOAD_ATTEMPTS = 3

        // Upper bound on programme (id, hash) entries kept in memory during an incremental EPG sync.
        // ~100k entries is roughly 15–20 MB of Java heap — safe on low-RAM TV boxes. Channels beyond
        // the cap fall back to write-through (correct via the natural-key unique index + REPLACE),
        // they just lose the skip-unchanged and precise-prune optimizations for this run.
        internal const val MAX_TRACKED_PROGRAMMES = 100_000

        /** Phase 10O: Guide deletions wait at most 10 minutes per run for catalogue writes, polling each second. */
        internal const val MAX_DEFER_MS = 10L * 60 * 1000
        internal const val DEFER_POLL_MS = 1_000L
        internal const val URGENT_FREE_BYTES = 1L shl 30
    }
}

/** Decision for one parsed programme, from [ProgrammeHashTracker.observe]. */
internal sealed interface ProgrammeDecision {
    data object New : ProgrammeDecision
    data class Changed(val id: Long) : ProgrammeDecision
    data object Unchanged : ProgrammeDecision
    /** P2-C: the feed already gave a programme at this channel and start in this run; the first one wins. */
    data object Repeat : ProgrammeDecision
    data object WriteThrough : ProgrammeDecision
}

/**
 * Memory-bounded change tracker for one import. Phase 10O, from the onn: the old tracker kept every channel it had
 * read in memory and stopped at [maxEntries] (100,000) programmes, so on a 670,000-programme guide 85% of the feed
 * was rewritten on every sync and then swept channel by channel. A feed lists programmes channel by channel, so now
 * the stored rows are compared one channel at a time: a channel's stored hashes are loaded when the feed reaches it,
 * and when the feed moves on, its stored rows the feed did not carry become stale candidates and its hashes are
 * dropped; only the start times seen are kept (8 bytes each). Every channel is compared, whatever the guide's size,
 * and unchanged programmes are skipped instead of rewritten. A channel the feed comes back to is reloaded and kept
 * whole until the end. Only when those kept channels would pass [maxEntries] does a channel fall back to
 * write-through, and the stale sweep compares it after the import. For a fresh source nothing is loaded and nothing
 * is stale; the maps only dedupe repeats inside the feed itself.
 */
internal class ProgrammeHashTracker(
    private val dao: tv.own.owntv.core.database.dao.EpgDao,
    private val sourceId: Long,
    private val freshSource: Boolean,
    private val maxEntries: Int,
) {
    /** startMs -> (rowId, contentHash); rowId 0 = a row inserted during this run. */
    private class Open(val map: MutableMap<Long, Pair<Long, Int>>, val seen: SortedLongSet) {
        /** P2-C: start times decided in this run (the open channel only), so a repeat cannot flip the row. */
        val decided = HashSet<Long>()
    }

    private var current: String? = null
    private var currentOpen: Open? = null
    /** Channels the feed has left: the start times it carried for each. */
    private val finishedSeen = HashMap<String, SortedLongSet>()
    /** Their stored rows the feed did not carry (row ids). */
    private val staleByChannel = HashMap<String, LongArray>()
    /** Channels the feed came back to: kept whole and compared at the end. */
    private val revisited = HashMap<String, Open>()
    private val untrackedChannels = HashSet<String>()
    /** STORAGE-002: start times the feed carried for untracked channels (only for a source that had rows). */
    private val untrackedSeenByChannel = HashMap<String, SortedLongSet>()
    private var entries = 0
    var overflowed = false
        private set

    suspend fun observe(channel: String, startMs: Long, hash: Int): ProgrammeDecision {
        if (channel in untrackedChannels) return writeThrough(channel, startMs)
        val open = (if (channel == current) currentOpen else revisited[channel])
            ?: open(channel)
            ?: return writeThrough(channel, startMs)
        // P2-C (upstream 5a1ff5fc): feeds list "X" and "Live: X" at one start. Last-wins made the row flip between them
        // and both were rewritten every sync; the first one the feed lists now wins and the rest are dropped.
        if (!open.decided.add(startMs)) return ProgrammeDecision.Repeat
        open.seen.add(startMs)
        val map = open.map
        val existing = map[startMs]
        return when {
            existing == null -> {
                map[startMs] = 0L to hash
                entries++
                ProgrammeDecision.New
            }
            existing.second == hash -> ProgrammeDecision.Unchanged
            else -> {
                map[startMs] = existing.first to hash
                ProgrammeDecision.Changed(existing.first)
            }
        }
    }

    /** The feed reached [channel]: closes the channel it was reading and opens this one; null when over the cap. */
    private suspend fun open(channel: String): Open? {
        closeCurrent()
        val returning = finishedSeen.remove(channel)
        if (returning != null) staleByChannel.remove(channel) // compared again at the end, with everything it carries
        // A returning channel is read back even for a fresh source: its rows from earlier in this feed are stored now.
        val loaded: MutableMap<Long, Pair<Long, Int>> = if (freshSource && returning == null) {
            HashMap()
        } else {
            dao.epgHashesForChannel(sourceId, channel).associateTo(HashMap()) { it.startMs to (it.id to it.contentHash) }
        }
        if (entries + loaded.size > maxEntries) {
            untrackedChannels.add(channel)
            if (returning != null && !freshSource) untrackedSeenByChannel[channel] = returning
            if (!overflowed) {
                overflowed = true
                SafeLog.w("EpgRepository", "EPG hash tracker cap ($maxEntries) reached for sourceId=$sourceId — further channels sync write-through")
            }
            return null
        }
        entries += loaded.size
        val o = Open(loaded, returning ?: SortedLongSet())
        // P2-C: starts the feed already gave this channel on its earlier visit were decided then.
        returning?.forEach { o.decided.add(it) }
        if (returning != null) {
            revisited[channel] = o
        } else {
            current = channel
            currentOpen = o
        }
        return o
    }

    private fun closeCurrent() {
        val channel = current ?: return
        val o = currentOpen ?: return
        if (!freshSource) {
            val stale = o.map.entries.filter { it.value.first != 0L && !o.seen.contains(it.key) }.map { it.value.first }
            if (stale.isNotEmpty()) staleByChannel[channel] = stale.toLongArray()
        }
        finishedSeen[channel] = o.seen
        entries -= o.map.size
        current = null
        currentOpen = null
    }

    /** The parse ended: closes the channel it was reading. */
    fun finish() = closeCurrent()

    private fun writeThrough(channel: String, startMs: Long): ProgrammeDecision {
        if (!freshSource) untrackedSeenByChannel.getOrPut(channel) { SortedLongSet() }.add(startMs)
        return ProgrammeDecision.WriteThrough
    }

    /** Untracked channels and the start times the feed carried for them (empty for a fresh source). */
    fun untrackedSeen(): Map<String, SortedLongSet> = untrackedSeenByChannel

    /** Row ids of compared programmes that existed before this run but never appeared in the feed (call after [finish]). */
    fun staleIds(): LongArray {
        if (freshSource) return LongArray(0)
        val out = ArrayList<Long>()
        for (ids in staleByChannel.values) ids.forEach(out::add)
        for (o in revisited.values) {
            for ((startMs, value) in o.map) if (value.first != 0L && !o.seen.contains(startMs)) out.add(value.first)
        }
        return out.toLongArray()
    }
}

/** A growable primitive set of longs: 8 bytes per value, sorted once on first lookup. */
internal class SortedLongSet {
    private var values = LongArray(16)
    private var size = 0
    private var sorted = true

    fun add(v: Long) {
        if (size == values.size) values = values.copyOf(size * 2)
        if (size > 0 && values[size - 1] > v) sorted = false
        values[size++] = v
    }

    fun forEach(action: (Long) -> Unit) {
        for (i in 0 until size) action(values[i])
    }

    fun contains(v: Long): Boolean {
        if (!sorted) {
            java.util.Arrays.sort(values, 0, size)
            sorted = true
        }
        return java.util.Arrays.binarySearch(values, 0, size, v) >= 0
    }
}

/**
 * STORAGE-002: when the stale-row sweeps may run. A completed parse covering under half the guide channels the
 * source had (with at least [MIN_CHANNELS] before) looks like a short provider answer, not a line-up change, so
 * that run keeps the stored guide. Channel counts, not rows, because stale duplicates inflate the row count.
 */
internal object GuideSweepGuard {
    const val MIN_CHANNELS = 20
    const val MIN_RATIO = 0.5

    fun allows(channelsBefore: Int, channelsNow: Int): Boolean =
        channelsBefore < MIN_CHANNELS || channelsNow >= channelsBefore * MIN_RATIO
}
