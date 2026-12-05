package tv.own.owntv.features.epg

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * When the Guide should reload because its stored data changed: the programme count, but only while
 * no EPG sync is running ([syncIdle]), de-duplicated and settled for [settleMs]. The first value is
 * dropped because the Guide screen triggers its own initial load.
 *
 * Holding reloads until the sync is idle is what keeps a long EPG import from re-reading the whole
 * guide window after every batch it writes — each of those reloads held a full copy of the window and,
 * stacked up while the user browsed, ran the app out of heap. A sync now causes one reload, at the end.
 */
/**
 * Phase 10O: the Guide's stored programme count for the guide ids in [ids], observed only while [writesIdle] is true
 * (no bulk guide write running; see EpgRepository.guideWritesIdle). Nothing is counted during a write; the count is
 * read again once it ends.
 *
 * Room re-runs an observed COUNT after every committed batch. On the onn each run took 12-17 s over the guide table,
 * so a reader always held an old snapshot, SQLite could never restart its WAL, and it grew to 3.5 GB and filled the
 * device while the guide was pruned and imported.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun guideProgrammeCount(ids: Flow<List<Long>>, writesIdle: Flow<Boolean>, count: (Long) -> Flow<Int>): Flow<Int> =
    ids.distinctUntilChanged().combine(writesIdle.distinctUntilChanged()) { list, idle -> list to idle }
        .distinctUntilChanged()
        .flatMapLatest { (list, idle) ->
            when {
                !idle -> emptyFlow()
                list.isEmpty() -> flowOf(0)
                else -> combine(list.map(count)) { it.sum() }
            }
        }

@OptIn(kotlinx.coroutines.FlowPreview::class)
internal fun guideReloadTriggers(counts: Flow<Int>, syncIdle: Flow<Boolean>, settleMs: Long): Flow<Int> =
    counts.combine(syncIdle) { count, idle -> count to idle }
        .filter { (_, idle) -> idle }
        .map { (count, _) -> count }
        .distinctUntilChanged()
        .debounce(settleMs)
        .drop(1)
