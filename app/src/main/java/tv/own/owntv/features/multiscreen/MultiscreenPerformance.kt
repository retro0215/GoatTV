package tv.own.owntv.features.multiscreen

import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * P2-E: Multiscreen Performance Mode (prototype). Pure: no Android, no clock of its own.
 *
 * The onn's single hardware decoder plays two 1080p60 channels; with three or four, every tile drops most of its
 * frames (Phase 1: 55-89 %). This provider's live channels are single-version streams, so the HLS quality cap
 * ([TileQuality]) never helps them. What can help is the same channel at a lower resolution, which many playlists
 * carry as a separate entry ("ESPN FHD" / "ESPN" / "ESPN 4K").
 *
 * - [TileDropWindow]: a tile is "dropping" when at least [TileDropWindow.ON_RATIO] of its frames were dropped over
 *   [TileDropWindow.WINDOW_MS] (and stops only below [TileDropWindow.OFF_RATIO]). The health monitor's OVERLOADED
 *   verdict only fires when nothing at all is drawn; a tile drawing 20 of 60 fps is badly overloaded too.
 * - [PerformanceSiblings]: another entry is the same channel only if it is in the same playlist, has the same guide id
 *   and the same name once quality words are taken out. The guide id alone is not enough (one id often covers several
 *   regional feeds); the name alone never counts. The name is never used to guess a resolution.
 * - Resolutions are only ever measured: the height the decoder reports while the tile plays. A sibling never measured
 *   is tried, and swapped back at once unless it really plays at a lower height ([PerformanceMode.Verdict]).
 * - A swap stops the old stream before the new one starts (the screen releases the old tile first) and goes through
 *   the same profile-rules and connection-limit check as Replace Channel, so it never needs an extra connection.
 * - The tile with the sound and a fullscreen tile are never swapped. Turning the mode off puts every original back.
 */
internal class TileDropWindow(
    private val windowMs: Long = WINDOW_MS,
    private val minFrames: Long = MIN_FRAMES,
    private val onRatio: Double = ON_RATIO,
    private val offRatio: Double = OFF_RATIO,
) {
    private data class Point(val atMs: Long, val rendered: Long, val dropped: Long)

    private val points = ArrayDeque<Point>()

    var dropping: Boolean = false
        private set

    /** The share of frames dropped over the last full window, or null until a window has been seen. */
    var lastRatio: Double? = null
        private set

    /** Nothing seen before counts: a new decoder, a pause, a layout change. */
    fun clear() {
        points.clear()
        dropping = false
        lastRatio = null
    }

    /**
     * One sample of the tile's cumulative counters while it plays. Counters that go backwards mean a new decoder:
     * the window starts again. Returns [dropping].
     */
    fun add(atMs: Long, rendered: Long, dropped: Long): Boolean {
        val last = points.lastOrNull()
        if (last != null && (rendered < last.rendered || dropped < last.dropped || atMs < last.atMs)) clear()
        points.addLast(Point(atMs, rendered, dropped))
        // Keep exactly one point at or before the window's start, so the span always covers the whole window.
        while (points.size > 2 && points[1].atMs <= atMs - windowMs) points.removeFirst()
        val first = points.first()
        if (atMs - first.atMs < windowMs) return dropping
        val r = rendered - first.rendered
        val d = dropped - first.dropped
        val total = r + d
        if (total < minFrames) return dropping
        val ratio = d.toDouble() / total
        lastRatio = ratio
        dropping = if (dropping) ratio >= offRatio else ratio >= onRatio
        return dropping
    }

    companion object {
        const val WINDOW_MS = 30_000L
        /** Fewer frames than this in a window (a 25 fps channel makes 750) is too little to judge. */
        const val MIN_FRAMES = 300L
        const val ON_RATIO = 0.30
        const val OFF_RATIO = 0.10
    }
}

internal object PerformanceSiblings {
    private val QUALITY = Regex(
        """\b(?:4k|8k|uhd|fhd|qhd|hd|sd|hevc|h\.?265|h\.?264|avc|2160p?|1440p?|1080p?|1080i|720p?|576p?|540p?|480p?|360p?|50fps|60fps|25fps|30fps|hq|lq)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SEPARATORS = Regex("""[\[\](){}|:_\-–—.,/]+""")

    /** The name without quality words and punctuation, lower case: "US: ESPN FHD" and "US : ESPN" give "us espn". */
    fun baseName(name: String): String =
        SEPARATORS.replace(QUALITY.replace(name.lowercase(), " "), " ").split(' ').filter { it.isNotBlank() }.joinToString(" ")

    private val VERY_HIGH = Regex("""\b(?:4k|8k|uhd|2160p?|4320p?)\b""", RegexOption.IGNORE_CASE)

    /** Whether the name claims 4K or more. Used only to rule a version out of a trial, never to rule one in. */
    fun markedVeryHigh(name: String): Boolean = VERY_HIGH.containsMatchIn(name)

    private fun guideId(c: ChannelEntity): String? = c.epgChannelId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** Whether [b] is the same channel as [a] in another version (never [a] itself). */
    fun sameChannel(a: ChannelEntity, b: ChannelEntity): Boolean {
        if (a.id == b.id || a.sourceId != b.sourceId) return false
        val id = guideId(a) ?: return false
        if (id != guideId(b)) return false
        val base = baseName(a.name)
        return base.isNotEmpty() && base == baseName(b.name)
    }

    /** [candidates] (e.g. every entry with the same guide id) reduced to [channel]'s real siblings. */
    fun of(channel: ChannelEntity, candidates: List<ChannelEntity>): List<ChannelEntity> =
        candidates.filter { sameChannel(channel, it) }.distinctBy { it.id }
}

/** Which tile to give a lower version, and which version. */
internal object PerformancePlanner {
    data class Tile(
        val index: Int,
        val channel: ChannelEntity,
        /** The height it plays at, measured; null while unknown. */
        val height: Int?,
        val audible: Boolean,
        val fullscreen: Boolean,
    )

    data class Swap(val index: Int, val from: ChannelEntity, val to: ChannelEntity, val fromHeight: Int, val toHeight: Int?) {
        /** A version never measured: kept only if it proves lower once it plays. */
        val trial: Boolean get() = toHeight == null
    }

    /** Only tiles at least this tall are worth swapping; below it there is little left to save. */
    const val MIN_SWAP_HEIGHT = 700

    /**
     * The swap to make, or null. Tiles: never the audible or a fullscreen one, the tallest measured first (the last
     * of equal ones, so the top-left tiles change last). Versions: not on screen, not known to be no lower; a measured
     * lower one first (the tallest of those, losing the least), else one never measured (a trial), but never one whose
     * name says 4K/UHD: a name never proves a version lower, though it can rule out a trial that would load the box more.
     */
    fun pick(
        tiles: List<Tile>,
        siblingsOf: (ChannelEntity) -> List<ChannelEntity>,
        heightOf: (Long) -> Int?,
        notLower: Set<Pair<Long, Long>>,
    ): Swap? {
        val onScreen = tiles.mapTo(HashSet()) { it.channel.id }
        val order = tiles
            .filter { !it.audible && !it.fullscreen && (it.height ?: 0) >= MIN_SWAP_HEIGHT }
            .sortedWith(compareByDescending<Tile> { it.height }.thenByDescending { it.index })
        for (t in order) {
            val h = t.height ?: continue
            val options = siblingsOf(t.channel).filter { it.id !in onScreen && (t.channel.id to it.id) !in notLower }
            val measured = options.mapNotNull { s -> heightOf(s.id)?.takeIf { it in 1 until h }?.let { s to it } }
            measured.maxByOrNull { it.second }?.let { (s, sh) -> return Swap(t.index, t.channel, s, h, sh) }
            options.firstOrNull { heightOf(it.id) == null && !PerformanceSiblings.markedVeryHigh(it.name) }
                ?.let { return Swap(t.index, t.channel, it, h, null) }
        }
        return null
    }
}

/**
 * The mode's memory across ticks: what was swapped for what, trials waiting for their measurement, pairs found not to
 * be lower, and the pace. One action per [tick]; the screen carries it out and reports back.
 */
internal class PerformanceMode(
    private val cooldownMs: Long = COOLDOWN_MS,
    private val verifyTimeoutMs: Long = VERIFY_TIMEOUT_MS,
) {
    sealed interface Action {
        /** Stop [Swap.from], then put [Swap.to] in its place. */
        data class Apply(val swap: PerformancePlanner.Swap) : Action
        /** Stop [current], then put [original] back at [index] ([why] for the log). */
        data class Restore(val index: Int, val current: ChannelEntity, val original: ChannelEntity, val why: Why) : Action
    }

    enum class Why { NOT_LOWER, NO_PICTURE, MODE_OFF, REFUSED }

    enum class Verdict { KEEP, REVERT, WAIT }

    private data class Trial(val swap: PerformancePlanner.Swap, val sinceMs: Long)

    /** Sibling id -> the original it replaced. */
    private val originals = LinkedHashMap<Long, ChannelEntity>()
    private var trial: Trial? = null
    private val notLowerPairs = HashSet<Pair<Long, Long>>()
    private var lastActionAtMs: Long? = null

    val swapped: Map<Long, ChannelEntity> get() = originals
    val notLower: Set<Pair<Long, Long>> get() = notLowerPairs

    /** Whether the measured [toHeight] makes the trial worth keeping. */
    fun verdict(swap: PerformancePlanner.Swap, toHeight: Int?, sinceMs: Long, atMs: Long): Verdict = when {
        toHeight != null && toHeight in 1 until swap.fromHeight -> Verdict.KEEP
        toHeight != null && toHeight > 0 -> Verdict.REVERT
        atMs - sinceMs >= verifyTimeoutMs -> Verdict.REVERT
        else -> Verdict.WAIT
    }

    /**
     * One look. [enabled]: the customer's choice. [gridShown]: the grid is on screen (no fullscreen, no menu).
     * [dropping]: a tile is dropping frames now. [tiles] in grid order.
     */
    fun tick(
        atMs: Long,
        enabled: Boolean,
        gridShown: Boolean,
        dropping: Boolean,
        tiles: List<PerformancePlanner.Tile>,
        siblingsOf: (ChannelEntity) -> List<ChannelEntity>,
        heightOf: (Long) -> Int?,
    ): Action? {
        // Tiles the customer removed or replaced are no longer ours to restore.
        val ids = tiles.mapTo(HashSet()) { it.channel.id }
        originals.keys.retainAll(ids)
        trial?.let { if (it.swap.to.id !in ids) trial = null }

        if (!enabled) {
            trial = null // its sibling is in [originals] and goes back with the rest
            val (id, original) = originals.entries.firstOrNull() ?: return null
            originals.remove(id)
            lastActionAtMs = atMs
            val tile = tiles.first { it.channel.id == id }
            return Action.Restore(tile.index, tile.channel, original, Why.MODE_OFF)
        }
        trial?.let { t ->
            val index = tiles.indexOfFirst { it.channel.id == t.swap.to.id }
            when (verdict(t.swap, heightOf(t.swap.to.id), t.sinceMs, atMs)) {
                Verdict.KEEP -> trial = null
                Verdict.WAIT -> return null
                Verdict.REVERT -> {
                    trial = null
                    notLowerPairs += t.swap.from.id to t.swap.to.id
                    // The tile goes back to what it showed before the trial; if that was itself a lower version,
                    // its first original is still the one to restore later.
                    originals.remove(t.swap.to.id)?.takeIf { it.id != t.swap.from.id }?.let { originals[t.swap.from.id] = it }
                    lastActionAtMs = atMs
                    val why = if ((heightOf(t.swap.to.id) ?: 0) > 0) Why.NOT_LOWER else Why.NO_PICTURE
                    return Action.Restore(tiles[index].index, t.swap.to, t.swap.from, why)
                }
            }
        }
        if (!gridShown || !dropping) return null
        lastActionAtMs?.let { if (atMs - it < cooldownMs) return null }
        val swap = PerformancePlanner.pick(tiles, siblingsOf, heightOf, notLowerPairs) ?: return null
        lastActionAtMs = atMs
        return Action.Apply(swap)
    }

    /** Multiscreen was opened again: a trial cut short by leaving is judged from now, not by the time spent away. */
    fun reopened(atMs: Long) { trial = trial?.copy(sinceMs = atMs) }

    /** The customer took this tile away: adding that channel again later is their own choice, not a swap. */
    fun forget(channelId: Long) {
        originals.remove(channelId)
        if (trial?.swap?.to?.id == channelId) trial = null
    }

    /** The screen made [swap]. */
    fun applied(swap: PerformancePlanner.Swap, atMs: Long) {
        originals[swap.to.id] = originals.remove(swap.from.id) ?: swap.from
        if (swap.trial) trial = Trial(swap, atMs)
    }

    /**
     * The customer asked for [siblingId]'s original back: returns it (null if the tile is not a swap) and never offers
     * that version for it again.
     */
    fun keepOriginal(siblingId: Long): ChannelEntity? {
        val original = originals.remove(siblingId) ?: return null
        if (trial?.swap?.to?.id == siblingId) trial = null
        notLowerPairs += original.id to siblingId
        return original
    }

    /** The screen could not make [swap] (the profile's rules or the connection limit said no): never try it again. */
    fun refused(swap: PerformancePlanner.Swap) {
        notLowerPairs += swap.from.id to swap.to.id
    }

    companion object {
        /** Between two swaps: the decoders settle and the drop windows fill again. */
        const val COOLDOWN_MS = 40_000L
        /** A trial that shows no picture within this is put back. */
        const val VERIFY_TIMEOUT_MS = 20_000L
    }
}
