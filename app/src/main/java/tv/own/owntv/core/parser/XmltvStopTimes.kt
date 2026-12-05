package tv.own.owntv.core.parser

/**
 * EPG-001: XMLTV allows a `<programme>` without `stop` (the next programme's start ends it). Such programmes parsed with
 * stop = 0 and the `stop > start` check dropped every one of them, so channels whose feed omits `stop` showed
 * "No information".
 *
 * The policy, per guide feed (one parse = one guide source, so sources never mix) and per channel (the feed's own
 * channel id, compared case- and space-insensitively; never another channel):
 *  - an explicit, valid `stop` is used as is and passed on at once (unchanged behaviour);
 *  - a missing, unparseable or reversed `stop` ends at the NEAREST later start on the same channel, explicit or not,
 *    when that gap is at most [MAX_INFERRED_MS]; a longer gap is not a programme length anyone can vouch for, and the
 *    programme is dropped (as before) rather than stretched over it;
 *  - out of order (Phase 10J review): such a programme is held until [WINDOW] more programmes of its channel have been
 *    read, keeping the nearest later start seen; each channel also remembers its last [RECENT] starts for a programme
 *    that arrives after its successor. So 08:00, 10:00, 09:00 ends 08:00 at 09:00 (not 10:00), and 10:00, 08:00, 09:00
 *    ends 08:00 at 09:00, with no overlap. Listings displaced further than that window are ended at the nearest start
 *    known by then;
 *  - memory: at most [WINDOW] held programmes and [RECENT] start times per channel, whatever the size of the feed (the
 *    feed is never buffered or sorted);
 *  - a duplicate start (same channel, same start) never ends anything; between two open-ended programmes the first
 *    read is kept, and a programme with an explicit stop wins over an open-ended one at the same start;
 *  - a missing or invalid `start` is dropped, as before;
 *  - the LAST programme of a channel, with no later start in the feed, has no reliable end: it is dropped (as before),
 *    never given an invented duration.
 */
internal class XmltvStopTimes(private val maxInferredMs: Long = MAX_INFERRED_MS) {

    data class Programme(val channelId: String, val startMs: Long, val stopMs: Long, val title: String, val description: String?)

    private class Open(val channelId: String, val startMs: Long, val title: String, val description: String?) {
        /** The nearest later start seen on this channel so far; 0 = none yet. */
        var nextStartMs = 0L
        /** Programmes of this channel read since this one. */
        var readAfter = 0
    }

    private class Channel {
        val held = ArrayList<Open>(WINDOW)
        val recentStarts = LongArray(RECENT)
        val recentExplicit = BooleanArray(RECENT)
        var recentCount = 0
        var recentNext = 0

        fun remember(startMs: Long, explicit: Boolean) {
            recentStarts[recentNext] = startMs
            recentExplicit[recentNext] = explicit
            recentNext = (recentNext + 1) % RECENT
            if (recentCount < RECENT) recentCount++
        }

        fun nearestRecentAfter(startMs: Long): Long {
            var best = 0L
            for (i in 0 until recentCount) {
                val s = recentStarts[i]
                if (s > startMs && (best == 0L || s < best)) best = s
            }
            return best
        }

        fun recentExplicitAt(startMs: Long): Boolean {
            for (i in 0 until recentCount) if (recentExplicit[i] && recentStarts[i] == startMs) return true
            return false
        }
    }

    private val channels = HashMap<String, Channel>()

    /** Programmes whose stop was inferred (for the log and the tests). */
    var inferred = 0
        private set

    /** Open-ended programmes dropped: no later start within [maxInferredMs], a duplicate start, or last in the feed. */
    var dropped = 0
        private set

    /** Open-ended programmes held right now, all channels together (for the tests). */
    val heldNow: Int get() = channels.values.sumOf { it.held.size }

    /** One parsed programme; returns those now complete, in the order they can be stored. */
    fun accept(channelId: String, startMs: Long, stopMs: Long, title: String, description: String?): List<Programme> {
        if (channelId.isBlank() || startMs <= 0) return emptyList()
        val channel = channels.getOrPut(channelId.trim().lowercase()) { Channel() }
        val explicit = stopMs > startMs
        val out = ArrayList<Programme>(2)

        // This programme's start is news for every open-ended programme of the channel still held.
        val held = channel.held.iterator()
        while (held.hasNext()) {
            val open = held.next()
            if (explicit && open.startMs == startMs) { held.remove(); dropped++; continue } // the explicit one wins
            if (startMs > open.startMs && (open.nextStartMs == 0L || startMs < open.nextStartMs)) open.nextStartMs = startMs
            if (++open.readAfter >= WINDOW) {
                held.remove()
                close(open)?.let(out::add)
            }
        }

        if (explicit) {
            out += Programme(channelId, startMs, stopMs, title, description)
        } else if (channel.held.any { it.startMs == startMs } || channel.recentExplicitAt(startMs)) {
            dropped++ // a duplicate start: the first open-ended one, or the explicit one, is kept
        } else {
            channel.held += Open(channelId, startMs, title, description).apply { nextStartMs = channel.nearestRecentAfter(startMs) }
        }
        channel.remember(startMs, explicit)
        return out
    }

    /** End of the feed: the programmes still held are ended at the nearest later start seen; the rest are dropped. */
    fun finish(): List<Programme> {
        val out = ArrayList<Programme>()
        for (channel in channels.values) {
            for (open in channel.held) close(open)?.let(out::add)
            channel.held.clear()
        }
        channels.clear()
        return out
    }

    private fun close(p: Open): Programme? {
        val length = p.nextStartMs - p.startMs
        if (p.nextStartMs == 0L || length <= 0 || length > maxInferredMs) { dropped++; return null }
        inferred++
        return Programme(p.channelId, p.startMs, p.nextStartMs, p.title, p.description)
    }

    companion object {
        /** The longest gap accepted as a programme's length (overnight filler included). */
        const val MAX_INFERRED_MS = 12 * 60 * 60 * 1000L

        /** How many further programmes of a channel are read before an open-ended one is ended. */
        const val WINDOW = 3

        /** How many recent start times each channel keeps for programmes listed after their successor. */
        const val RECENT = 8
    }
}
