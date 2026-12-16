package tv.own.owntv.features.sports.live

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester

/**
 * Where the user was on the Sports screen. The shell swaps Sports out of composition for fullscreen
 * and Multiscreen (a plain `when` on the section), so everything `remember`ed there is lost; this
 * survives in the activity-scoped [SportsEventsViewModel] and lets Back restore the same place.
 */
class SportsBrowseState {
    /** Vertical scroll of the Sports column, px. */
    var scrollY: Int = 0

    /** Horizontal position per row (row key → first visible item). */
    val rows: MutableMap<String, SportsRowPosition> = HashMap()

    /** Last focused card (event or channel), by stable identity. */
    var focus: SportsFocusTarget? = null

    fun clear() {
        scrollY = 0
        rows.clear()
        focus = null
    }
}

/** First visible item of a row: its stable key (event id / channel id), with index + offset as fallback. */
data class SportsRowPosition(val firstKey: Any?, val firstIndex: Int, val offset: Int)

/** A focused card: its row, its stable key, and its index at the time (fallback if it disappears). */
data class SportsFocusTarget(val rowKey: String, val itemKey: Any, val index: Int)

/** Pure resolution rules (unit-tested): stable identity first, index only as a fallback. */
object SportsBrowseRestoration {

    /** Row start after returning: the same first item by key; else the old index, clamped. */
    fun rowStart(saved: SportsRowPosition?, keys: List<Any>): Pair<Int, Int> {
        if (saved == null || keys.isEmpty()) return 0 to 0
        val byKey = saved.firstKey?.let { keys.indexOf(it) } ?: -1
        return if (byKey >= 0) byKey to saved.offset else saved.firstIndex.coerceIn(0, keys.lastIndex) to 0
    }

    /**
     * The item to focus in [keys] for [target]: the same item by key; if it was removed while away,
     * the nearest item at its old index (clamped); null when the row is now empty.
     */
    fun focusIndex(target: SportsFocusTarget, keys: List<Any>): Int? {
        if (keys.isEmpty()) return null
        val byKey = keys.indexOf(target.itemKey)
        return if (byKey >= 0) byKey else target.index.coerceIn(0, keys.lastIndex)
    }

    /**
     * AND-UX-2: a refresh changed a row's cards while one of its cards had focus (e.g. the game went LIVE or
     * Final and re-sorted). Returns the index focus must move to: the same game by id where it now sits; if
     * it left the row, the nearest card at its old position. Null when nothing needs doing: the row did not
     * have focus, the game kept its place, or the row is now empty. Sorting itself is never changed.
     */
    fun followIndex(last: SportsFocusTarget?, rowFocused: Boolean, keys: List<Any>): Int? {
        if (!rowFocused || last == null || keys.isEmpty()) return null
        val byKey = keys.indexOf(last.itemKey)
        if (byKey == last.index) return null
        return if (byKey >= 0) byKey else last.index.coerceIn(0, keys.lastIndex)
    }
    /**
     * NAV-ORPHAN-001: an event dialog is closing. True: focus goes back to the card that opened it (its game is still
     * listed, by id, so score updates and re-sorting keep it). False: that game left the slate, and focus goes to the
     * nearest card at its old position instead ([SportsBrowseRestorer.returnTarget]).
     */
    fun returnToOpener(opener: SportsFocusTarget?, listedIds: Set<String>): Boolean =
        opener == null || opener.itemKey in listedIds

    /** SPORTS-ROW-START-001: a row not entered yet, not focused and not at its first card goes back to it. */
    fun keepsStart(entered: Boolean, rowFocused: Boolean, firstIndex: Int, firstOffset: Int, size: Int): Boolean =
        !entered && !rowFocused && size > 0 && (firstIndex != 0 || firstOffset != 0)
}

/** Per-row focus memory for [SportsRowFocusFollow]: plain fields, read during composition without recomposing. */
class SportsRowFocusMemo {
    /** The row (any of its cards) holds focus. */
    var rowFocused: Boolean = false

    /** The card that last had focus in this row, with its index then. */
    var last: SportsFocusTarget? = null

    /** The customer has been in this row (or it was restored to a saved place): it is no longer held at its start. */
    var entered: Boolean = false
}

/**
 * Composition side of [SportsBrowseState] for one Sports screen instance. [restoring] is decided once,
 * when Sports is composed: true only when returning from fullscreen / Multiscreen (the shell's
 * `restoreFocus`); entering from the menu starts at the top as before.
 */
@Stable
class SportsBrowseRestorer(
    val state: SportsBrowseState,
    val restoring: Boolean,
    private val onDone: () -> Unit,
) {
    /** True until the saved focus target has been handled (focused, or given up on). */
    var pending: Boolean = restoring
        private set

    fun onItemFocused(rowKey: String, itemKey: Any, index: Int) {
        state.focus = SportsFocusTarget(rowKey, itemKey, index)
    }

    /** The target for [rowKey] while a restore is pending, else null. */
    fun targetFor(rowKey: String): SportsFocusTarget? = state.focus?.takeIf { pending && it.rowKey == rowKey }

    fun finish() {
        if (!pending) return
        pending = false
        onDone()
    }

    /**
     * NAV-ORPHAN-001: an event dialog closed after its card left the row. The row [SportsFocusTarget.rowKey] focuses
     * the nearest card at the old position ([SportsRowFocusReturn]); observed only by event rows, and only changes
     * when such a dialog closes.
     */
    var returnTarget: SportsFocusTarget? by mutableStateOf(null)
}

/**
 * A row's [LazyListState], restored to its saved first item (by key) when returning, and saved again
 * when Sports leaves composition. Created once per row; no work on recomposition.
 */
@Composable
fun rememberSportsRowState(restorer: SportsBrowseRestorer?, rowKey: String, keys: List<Any>): LazyListState {
    val listState = remember(rowKey) {
        val saved = if (restorer?.restoring == true) restorer.state.rows[rowKey] else null
        val (index, offset) = SportsBrowseRestoration.rowStart(saved, keys)
        LazyListState(index, offset)
    }
    if (restorer != null) {
        DisposableEffect(rowKey, listState) {
            onDispose {
                restorer.state.rows[rowKey] = SportsRowPosition(
                    firstKey = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key,
                    firstIndex = listState.firstVisibleItemIndex,
                    offset = listState.firstVisibleItemScrollOffset,
                )
            }
        }
    }
    return listState
}

/**
 * AND-UX-2: keeps focus on the same game when a refresh reorders or removes cards in the focused row. Decided
 * in composition with the new [keys], before the moved card is laid out (and possibly dropped) elsewhere, so
 * focus never falls back to the side menu. Rows that do not hold focus are untouched.
 */
@Composable
fun SportsRowFocusFollow(
    memo: SportsRowFocusMemo,
    keys: List<Any>,
    listState: LazyListState,
    requesters: Map<Any, FocusRequester>,
) {
    val index = remember(keys) { SportsBrowseRestoration.followIndex(memo.last, memo.rowFocused, keys) } ?: return
    androidx.compose.runtime.LaunchedEffect(keys) {
        // The card may already hold focus (no focus event follows): record where it is now.
        memo.last = memo.last?.copy(itemKey = keys[index], index = index)
        if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) runCatching { listState.scrollToItem(index) }
        androidx.compose.runtime.withFrameNanos { } // the card is composed and attached at its new place
        runCatching { requesters[keys[index]]?.requestFocus() }
    }
}

/**
 * SPORTS-ROW-START-001 (owner, 16 Dec 2026: "all sports should start at the beginning of the list"): a row keeps its
 * scroll position anchored to the first card on screen, so games added in front of it while the row fills (device
 * games, earlier finals) slid NCAAB's start near its end before the customer ever reached it. A row the customer has not
 * entered yet goes back to its first card whenever its games change; once entered, nothing changes (AND-UX-2 rules).
 */
@Composable
fun SportsRowKeepStart(memo: SportsRowFocusMemo, keys: List<Any>, listState: LazyListState) {
    androidx.compose.runtime.LaunchedEffect(keys) {
        if (SportsBrowseRestoration.keepsStart(memo.entered, memo.rowFocused, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, keys.size)) {
            runCatching { listState.scrollToItem(0) }
        }
    }
}

/**
 * NAV-ORPHAN-001: an event dialog closed after its game left this row. Focuses the nearest card at the game's old
 * position ([SportsBrowseRestoration.focusIndex]); an emptied row leaves focus to the screen.
 */
@Composable
fun SportsRowFocusReturn(
    restorer: SportsBrowseRestorer?,
    rowKey: String,
    keys: List<Any>,
    listState: LazyListState,
    requesters: Map<Any, FocusRequester>,
) {
    val target = restorer?.returnTarget?.takeIf { it.rowKey == rowKey }
    // Always composed, keyed by the target: clearing the target must not remove (and so cancel) the running effect
    // before it has scrolled and focused, so it is cleared only when the effect ends.
    androidx.compose.runtime.LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect
        try {
            val index = SportsBrowseRestoration.focusIndex(target, keys) ?: return@LaunchedEffect
            if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) runCatching { listState.scrollToItem(index) }
            androidx.compose.runtime.withFrameNanos { } // the card is composed and attached
            runCatching { requesters[keys[index]]?.requestFocus() }
        } finally {
            if (restorer.returnTarget === target) restorer.returnTarget = null
        }
    }
}

/**
 * Focuses this row's saved target once (Sports just came back from fullscreen / Multiscreen): scrolls
 * it into view only if needed, then requests focus on its card. Runs once per screen instance.
 */
@Composable
fun SportsRowFocusRestore(
    restorer: SportsBrowseRestorer?,
    rowKey: String,
    keys: List<Any>,
    listState: LazyListState,
    requesters: Map<Any, FocusRequester>,
) {
    val target = restorer?.targetFor(rowKey) ?: return
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val index = SportsBrowseRestoration.focusIndex(target, keys)
        if (index == null) { restorer.finish(); return@LaunchedEffect }
        if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) runCatching { listState.scrollToItem(index) }
        androidx.compose.runtime.withFrameNanos { } // the card is composed and attached
        runCatching { requesters[keys[index]]?.requestFocus() }
        restorer.finish()
    }
}
