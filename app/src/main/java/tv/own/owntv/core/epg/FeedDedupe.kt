package tv.own.owntv.core.epg

/**
 * P2-C: drops the second copy of a programme inside one feed, while it is being read.
 *
 * Hand port of upstream OwnTV_Core 5a1ff5fc (GPL-3.0). Feeds list some channels twice under ids that differ only by
 * case ("SkyCinemaClassics.de" and "skycinemaclassics.de"), with the same films a minute or two apart. Ids are stored
 * lowercased, so both copies landed on one guide row as overlapping programmes. Same title and overlapping time on
 * one channel = a copy; the first one the feed lists wins, so the kept row is the same on every sync.
 *
 * GoatTV version: a copy must overlap at least half of the shorter of the two, so back-to-back episodes of one show
 * whose times overlap by a minute (sloppy feeds) both stay; copies a minute or two apart overlap almost completely.
 * Also compact per-channel primitive arrays (20 bytes a programme: start, stop, title hash) instead of
 * objects, and a [cap] past which it stops recording (and so stops dropping) rather than grow on a huge guide.
 */
class FeedDedupe(private val cap: Int = DEFAULT_CAP) {
    private class Slots {
        var starts = LongArray(16)
        var stops = LongArray(16)
        var titles = IntArray(16)
        var size = 0

        fun add(start: Long, stop: Long, title: Int) {
            if (size == starts.size) {
                starts = starts.copyOf(size * 2); stops = stops.copyOf(size * 2); titles = titles.copyOf(size * 2)
            }
            starts[size] = start; stops[size] = stop; titles[size] = title; size++
        }

        fun overlapsSameTitle(start: Long, stop: Long, title: Int): Boolean {
            for (i in 0 until size) if (titles[i] == title && isCopy(starts[i], stops[i], start, stop)) return true
            return false
        }
    }

    private val byChannel = HashMap<String, Slots>()
    private var recorded = 0

    /** Programmes dropped as copies so far. */
    var dropped = 0
        private set

    /** True when this programme is new for [channelKey]; false for a copy of one already accepted. */
    fun accept(channelKey: String, startMs: Long, stopMs: Long, title: String): Boolean {
        val t = title.hashCode()
        val slots = byChannel[channelKey]
        if (slots != null && slots.overlapsSameTitle(startMs, stopMs, t)) {
            dropped++
            return false
        }
        if (recorded < cap) {
            (slots ?: Slots().also { byChannel[channelKey] = it }).add(startMs, stopMs, t)
            recorded++
        }
        return true
    }

    companion object {
        /** Same title and overlapping for at least half of the shorter programme (a zero-length entry: any overlap). */
        internal fun isCopy(aStart: Long, aStop: Long, bStart: Long, bStop: Long): Boolean {
            val overlap = minOf(aStop, bStop) - maxOf(aStart, bStart)
            if (overlap <= 0) return aStart == bStart
            val shorter = minOf(aStop - aStart, bStop - bStart).coerceAtLeast(1)
            return overlap * 2 >= shorter
        }

        /** 400,000 programmes x 20 bytes = 8 MB at most, the same bound upstream gave its hash tracker. */
        const val DEFAULT_CAP = 400_000
    }
}
