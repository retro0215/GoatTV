package tv.own.owntv.core.sync

import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import tv.own.owntv.core.database.WalGuard
import tv.own.owntv.core.database.dao.SortOrderMove
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Phase 10O: one sync phase's provider order, collected while the rows stream in and written once at the end.
 *
 * During the stream [SyncSupport.upsertStable] writes only content: an unchanged row is never written, even when the
 * provider moved it; a changed row keeps its stored position; a new row gets the position of the existing row just
 * before it ([provisional]). [apply] then sees the whole order, keeps every stored position it can
 * ([ProviderPositions.plan]) and writes the rest as position-only updates, [CHUNK] per transaction.
 *
 * The writes go from the end of the list towards the start. If a first, spacing renumber is stopped part-way
 * (cancelled, process killed, storage), the rows already written hold larger values than the untouched ones before
 * them, so the stored order is still the provider's, and the next sync keeps both parts instead of starting the full
 * rewrite again. A storage stop ends the position pass, never the sync: the content is already stored.
 */
internal class PositionPlanner(private val label: String) {

    private var size = 0
    private var providerIndex = IntArray(1024)
    private var rowId = LongArray(1024)
    private var stored = LongArray(1024)
    private val newRemoteIds = HashMap<Int, String>()
    private val seenIds = HashSet<Long>()
    private val seenRemoteIds = HashSet<String>()

    /** The stored position of the last existing row seen: where a new row waits until [apply]. */
    var provisional: Int = 0
        private set

    /** An existing row at [index] in the provider's list. A remote id the provider lists twice counts once. */
    fun existing(index: Int, id: Long, storedOrder: Int) {
        if (!seenIds.add(id)) return
        add(index, id, storedOrder.toLong())
        provisional = storedOrder
    }

    /** A row new in this sync, at [index]; its local id is looked up by [remoteId] in [apply]. */
    fun added(index: Int, remoteId: String) {
        if (!seenRemoteIds.add(remoteId)) return
        newRemoteIds[size] = remoteId
        add(index, 0L, ProviderPositions.NEW)
    }

    private fun add(index: Int, id: Long, value: Long) {
        if (size == providerIndex.size) {
            providerIndex = providerIndex.copyOf(size * 2)
            rowId = rowId.copyOf(size * 2)
            stored = stored.copyOf(size * 2)
        }
        providerIndex[size] = index
        rowId[size] = id
        stored[size] = value
        size++
    }

    data class Result(val rows: Int, val kept: Int, val written: Int, val renumbered: Boolean, val complete: Boolean, val ms: Long)

    /**
     * Plans and writes the positions. [idsFor] looks up new rows' local ids by remote id; [write] is one transaction of
     * position-only updates; [guard] runs after each (the storage guard: it may stop the pass).
     */
    suspend fun apply(
        idsFor: suspend (List<String>) -> Map<String, Long>,
        write: suspend (List<SortOrderMove>) -> Unit,
        guard: WalGuard?,
    ): Result {
        val startedAt = SystemClock.elapsedRealtime()
        // Provider order: arrival order for most syncers, the provider index for any that fetch in parallel.
        val order = (0 until size).sortedWith(compareBy({ providerIndex[it] }, { it }))
        val inOrder = LongArray(size) { stored[order[it]] }
        val plan = ProviderPositions.plan(inOrder)
        val ids = HashMap<String, Long>()
        newRemoteIds.values.chunked(SyncSupport.QUERY_CHUNK).forEach { ids.putAll(idsFor(it)) }
        val moves = ArrayList<SortOrderMove>()
        for (k in size - 1 downTo 0) { // end of the list first: see the class comment
            val e = order[k]
            if (inOrder[k] != ProviderPositions.NEW && inOrder[k] == plan.values[k].toLong()) continue
            val id = if (inOrder[k] == ProviderPositions.NEW) ids[newRemoteIds[e]] ?: continue else rowId[e]
            moves.add(SortOrderMove(id, plan.values[k]))
        }
        var written = 0
        var complete = true
        try {
            for (chunk in moves.chunked(CHUNK)) {
                currentCoroutineContext().ensureActive()
                write(chunk)
                written += chunk.size
                guard?.afterBatch()
            }
            guard?.finish()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException || !WalGuard.isStorageFailure(e)) throw e
            complete = false
            SafeLog.w(TAG, "$label positions stopped for storage after $written of ${moves.size}; the stored order stays valid", e)
        }
        val result = Result(size, plan.kept, written, plan.renumbered, complete, SystemClock.elapsedRealtime() - startedAt)
        SafeLog.i(TAG, "$label positions rows=${result.rows} kept=${result.kept} written=${result.written} renumbered=${result.renumbered} complete=$complete ms=${result.ms}")
        return result
    }

    companion object {
        private const val TAG = "SyncManager"

        /** Position-only updates per transaction. */
        const val CHUNK = 5_000
    }
}
