package tv.own.owntv.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/** What the player engine said about the stream (typed; never a title, address or account detail). */
data class PlaybackReadout(
    val engine: StreamEngine? = null,
    val video: StreamInfoValue.Video? = null,
    val decoder: StreamInfoValue.Decoder? = null,
    val audio: StreamInfoValue.Audio? = null,
    val audioOutput: AudioOutputKind? = null,
    val bufferedMs: Long? = null,
    /** The engine's own running total; [PlaybackHealth] turns it into a total for the whole viewing. */
    val droppedFrames: Long? = null,
    val audioTracks: Int? = null,
) {
    companion object {
        fun of(rows: List<StreamInfoRow>, audioTracks: Int?): PlaybackReadout {
            var r = PlaybackReadout(audioTracks = audioTracks)
            rows.forEach { row ->
                r = when (val v = row.value) {
                    is StreamInfoValue.Engine -> r.copy(engine = v.engine)
                    is StreamInfoValue.Video -> r.copy(video = v)
                    is StreamInfoValue.Decoder -> r.copy(decoder = v)
                    is StreamInfoValue.Audio -> r.copy(audio = v)
                    is StreamInfoValue.AudioOutput -> r.copy(audioOutput = v.kind)
                    is StreamInfoValue.Buffer -> r.copy(bufferedMs = v.bufferedMs, droppedFrames = v.droppedFrames)
                    else -> r // the source address and technical text stay out
                }
            }
            // The engine names a decoder also while nothing has been decoded: without a video that is not a measurement.
            return if (r.video == null) r.copy(decoder = null) else r
        }
    }
}

/** One viewing, as measured on this device. Counts cover this viewing only; "recent" ones the last [PlaybackHealth.RECENT_MS]. */
data class PlaybackFact(
    val live: Boolean,
    val startedAgoMs: Long = 0L,
    /** Null while it is still open. */
    val endedAgoMs: Long?,
    val playing: Boolean,
    val buffering: Boolean,
    /** Time actually spent playing. */
    val playedMs: Long,
    /** Times the picture stopped to load after it had started (a seek is not one). */
    val recentRebuffers: Int,
    val totalRebuffers: Int,
    val recentReconnects: Int,
    val totalReconnects: Int,
    /** Null: the engine did not report it. */
    val droppedFrames: Long?,
    /** The last failure of this viewing that has not been followed by healthy playback. */
    val failure: PlayerFailureReason?,
    val failed: Boolean,
    val readout: PlaybackReadout?,
    /** Numbers of this viewing and of what it plays (in memory only): the same item opened again is a new viewing. */
    val viewing: Long = 0L,
    val item: Long = 0L,
    /** Time played since the last stop to load or reconnect of this viewing. */
    val calmMs: Long = 0L,
)

/**
 * Counts what happens while something plays (Smart Device Diagnostics). In memory only: nothing is written, logged or
 * sent. It watches the same flows the keep-awake policy does and never touches an engine. The detailed readout
 * (resolution, decoder, dropped frames) is read only while [sampling] says so, i.e. while Ask AI is open to this
 * customer.
 */
class PlaybackHealth(
    private val sampling: () -> Boolean = { true },
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private class Viewing(val holder: String, val item: Any?, val live: Boolean, val startedAt: Long, val number: Long, val itemNumber: Long) {
        var endedAt: Long? = null
        var lastSeenAt = 0L
        var playing = false
        var buffering = false
        var everPlayed = false
        var playedMs = 0L
        var playingSince: Long? = null
        var playedAtTrouble = 0L
        fun played(t: Long): Long = playedMs + (playingSince?.let { t - it } ?: 0L)
        val rebuffers = ArrayDeque<Long>()
        val reconnects = ArrayDeque<Long>()
        var totalRebuffers = 0
        var totalReconnects = 0
        var seekUntil = Long.MIN_VALUE
        var dropsBefore = 0L
        var dropsLast: Long? = null
        var failed = false
        var failure: PlayerFailureReason? = null
        var readout: PlaybackReadout? = null
    }

    private val engines = LinkedHashMap<String, suspend () -> PlaybackReadout>()
    private var current: Viewing? = null
    private var viewings = 0L
    /** What played lately and its number, so that a film opened again after something else is still the same film. */
    private val items = object : LinkedHashMap<Any, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, Long>) = size > MAX_ITEMS
    }
    private var itemNumbers = 0L

    /** The engine [holder] reports its state. [item] identifies what plays (any value that changes with it). */
    @Synchronized fun state(holder: String, item: Any?, live: Boolean, hasMedia: Boolean, playing: Boolean, buffering: Boolean, failed: Boolean, reason: PlayerFailureReason?) {
        val t = now()
        var v = current
        if (!hasMedia) {
            if (v != null && v.holder == holder && v.endedAt == null) end(v, t)
            return
        }
        if (v == null || v.endedAt != null || v.holder != holder || v.item != item) {
            // Another engine that is only loaded, not playing, never replaces what is being watched.
            if (v != null && v.endedAt == null && v.holder != holder && !playing && !buffering) return
            v?.let { if (it.endedAt == null) end(it, t) }
            // The same item keeps its number, also on another engine; two unknown items are never taken for the same.
            v = Viewing(holder, item, live, t, ++viewings, if (item == null) ++itemNumbers else items.getOrPut(item) { ++itemNumbers })
            current = v
        }
        if (playing && v.playingSince == null) v.playingSince = t
        if (!playing) settle(v, t)
        // Playing again after it started, unless the customer just moved to another point.
        if (buffering && !v.buffering && v.everPlayed && t >= v.seekUntil) {
            v.totalRebuffers++
            v.playedAtTrouble = v.played(t)
            v.rebuffers.add(t, keep = MAX_EVENTS)
        }
        if (playing && !buffering) v.everPlayed = true
        if (failed) {
            v.failed = true
            v.failure = reason
        } else if (playing && !buffering) {
            v.failed = false
            v.failure = null
        }
        v.playing = playing
        v.buffering = buffering
        v.lastSeenAt = t
    }

    /** An automatic reconnect attempt of the engine [holder]. */
    @Synchronized fun reconnect(holder: String) {
        val v = current?.takeIf { it.holder == holder && it.endedAt == null } ?: return
        val t = now()
        v.totalReconnects++
        v.playedAtTrouble = v.played(t)
        v.reconnects.add(t, keep = MAX_EVENTS)
    }

    /** The customer moved to another point: the loading that follows is expected. */
    @Synchronized fun seeking(holder: String) {
        current?.takeIf { it.holder == holder }?.seekUntil = now() + SEEK_GRACE_MS
    }

    @Synchronized private fun readout(holder: String, item: Any?, r: PlaybackReadout) {
        val v = current?.takeIf { it.holder == holder && it.item == item && it.endedAt == null } ?: return
        r.droppedFrames?.let { drops ->
            // A smaller total belongs to a new decoder: keep what was counted before it.
            val last = v.dropsLast
            if (last != null && drops < last) v.dropsBefore += last
            v.dropsLast = drops
        }
        // Between two decoders the engine reports little; the last useful readout of the same viewing stays.
        if (r.video != null || r.audio != null || v.readout == null) v.readout = r
    }

    /** The current or last viewing, with a fresh readout when it is still open; null when nothing was watched. */
    suspend fun read(): PlaybackFact? {
        val open = synchronized(this) { current?.takeIf { it.endedAt == null } }
        if (open != null) sample(open.holder)
        return snapshot()
    }

    @Synchronized fun snapshot(): PlaybackFact? {
        val v = current ?: return null
        val t = now()
        val recent = { q: ArrayDeque<Long> -> q.count { t - it <= RECENT_MS } }
        return PlaybackFact(
            live = v.live,
            startedAgoMs = t - v.startedAt,
            endedAgoMs = v.endedAt?.let { t - it },
            playing = v.playing && v.endedAt == null,
            buffering = v.buffering && v.endedAt == null,
            playedMs = v.played(t),
            recentRebuffers = recent(v.rebuffers),
            totalRebuffers = v.totalRebuffers,
            recentReconnects = recent(v.reconnects),
            totalReconnects = v.totalReconnects,
            droppedFrames = v.dropsLast?.let { it + v.dropsBefore },
            failure = v.failure,
            failed = v.failed,
            readout = v.readout,
            viewing = v.number,
            item = v.itemNumber,
            calmMs = v.played(t) - v.playedAtTrouble,
        )
    }

    /** Another profile must not see what the previous one's playback was like. */
    @Synchronized fun forget() {
        current = null
        items.clear()
    }

    private suspend fun sample(holder: String) {
        val read = synchronized(this) { engines[holder] } ?: return
        val item = synchronized(this) { current?.takeIf { it.holder == holder }?.item }
        val r = try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        readout(holder, item, r)
    }

    /**
     * Watches one app-wide engine for the life of the process. [scope] must run on the main thread (ExoPlayer needs it).
     * [started]: this load has really begun to play. mpv says "playing" as soon as it is not paused, also while it is
     * still trying to open a dead address, so without it a failed channel looked healthy (seen on the onn).
     */
    fun attach(
        scope: CoroutineScope,
        holder: String,
        isPlaying: StateFlow<Boolean>,
        buffering: StateFlow<Boolean>,
        error: StateFlow<PlaybackFailure?>,
        errorInfo: StateFlow<ErrorInfo?>,
        hasMedia: StateFlow<Boolean>,
        item: Flow<Any?>,
        live: () -> Boolean,
        started: Flow<Boolean> = flowOf(true),
        read: suspend () -> PlaybackReadout,
    ): Job {
        synchronized(this) { engines[holder] = read }
        return scope.launch {
            launch {
                combine(combine(isPlaying, started) { p, s -> p && s }, buffering, combine(error, errorInfo) { e, i -> (e != null) to i?.reason }, hasMedia, item) { playing, buf, err, media, what ->
                    Seen(what, media, playing, buf, err.first, err.second)
                }.distinctUntilChanged().collect { s ->
                    state(holder, s.item, live(), s.hasMedia, s.playing, s.buffering, s.failed, s.reason)
                }
            }
            launch {
                while (true) {
                    delay(SAMPLE_MS)
                    if (sampling() && isPlaying.value) sample(holder)
                }
            }
        }
    }

    private data class Seen(val item: Any?, val hasMedia: Boolean, val playing: Boolean, val buffering: Boolean, val failed: Boolean, val reason: PlayerFailureReason?)

    private fun end(v: Viewing, t: Long) {
        settle(v, t)
        v.endedAt = t
        v.playing = false
        v.buffering = false
    }

    private fun settle(v: Viewing, t: Long) {
        v.playingSince?.let { v.playedMs += t - it }
        v.playingSince = null
    }

    private fun ArrayDeque<Long>.add(t: Long, keep: Int) {
        addLast(t)
        while (size > keep) removeFirst()
    }

    companion object {
        const val RECENT_MS = 10L * 60_000
        const val SEEK_GRACE_MS = 5_000L
        const val SAMPLE_MS = 20_000L
        private const val MAX_EVENTS = 200
        private const val MAX_ITEMS = 50

        /**
         * What tells one item from another. Catch-up, live rewind and downloads have no key of their own: everything
         * that describes them counts, and without any name the item is unknown (null). In memory only.
         */
        fun itemOf(m: MediaMeta): Any? = when {
            m.contentKey == null && m.title.isNullOrBlank() -> null
            else -> listOf(m.contentKey ?: m.title, m.subtitle.takeIf { m.contentKey == null }, m.seasonNumber, m.episodeNumber, m.rewindStartMs)
        }

        /** Set by the DI module, for the engines' own reconnect paths; null in tests and tools. */
        @Volatile var instance: PlaybackHealth? = null
    }
}
