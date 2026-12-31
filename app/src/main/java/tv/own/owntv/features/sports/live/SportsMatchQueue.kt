package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 4.6.6 MATCH-LATENCY: channel matching for device-discovered games, decoupled from the backend refresh.
 *
 * 4.6.5 asked the backend only inside a store refresh (every 30 s to 5 min), 20 games at a time in alphabetical league
 * order, marked every game "attempted" before anything was sent, locked a game out for 5 min after any miss and the
 * whole device out for at least 5 min after a 429, and kept answers in memory only. Opening a game changed nothing.
 *
 * Here the overlay [offer]s the games on screen; [run] (started while Sports is visible) sends one request at a time:
 *  - order: the selected game (Where to Watch / Game Center / focused card, [prioritize]) first — it may use the last two
 *    requests of the minute, which background work never does ([BACKGROUND_PER_MINUTE]); then live games, the league
 *    in view, games starting within [SOON_MS], the rest by start; re-checks of answered games last;
 *  - a game is attempted only when its request really went out ([SportsDiscoveryLinker.lastSentIds]); a failed game
 *    is retried after 15 s, 30 s, 60 s, then every [MAX_GAME_RETRY_MS] (never a 5 min lock-out);
 *  - the linker's own wait ([SportsDiscoveryLinker.readyAtMs]: rate cap, Retry-After) is waited out, not polled;
 *  - every request has its own timeout ([requestTimeoutMs]); nothing here runs on the main thread.
 * Answers are kept per game and request key (start, teams, broadcasts: [SportsStatusOverlay] linkKey), shown until
 * replaced and re-checked in the background after [REVALIDATE_MS]; a changed key or an answer past its show limit is
 * never shown. Channel answers are also kept on disk ([SportsLinkCache]) so Sports shows them at once after a
 * restart; channels are verified against the playlist on the device before anything is offered (unchanged).
 * Every new answer bumps [revision]; the Sports screen applies it at once ([SportsLiveStore.applyDeviceUpdate]).
 */
class SportsMatchQueue(
    private val linker: SportsDiscoveryLinker,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cache: SportsLinkCache = SportsLinkCache.None,
    private val requestTimeoutMs: Long = 5_000L,
    private val log: (String) -> Unit = SportsTiming::match,
) {
    /** One game to match: [key] changes whenever the answer could (start, teams, broadcasts). */
    data class Want(val candidate: SportsLinkCandidate, val key: String) {
        val id: String get() = candidate.event.id
    }

    private class Held(val answer: SportsLinkAnswer, val key: String, val atMs: Long)
    private class Tries(var lastSentMs: Long, var failures: Int)

    private val lock = Any()
    private val wants = LinkedHashMap<String, Want>()
    private val held = HashMap<String, Held>()
    private val tries = HashMap<String, Tries>()
    private val inFlight = HashSet<String>()
    private val backgroundSent = ArrayDeque<Long>()
    @Volatile private var selected: Set<String> = emptySet()
    @Volatile private var selectedAtMs: Long = 0L
    private var focus: Set<String> = emptySet()
    private var loaded = false
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val _revision = MutableStateFlow(0L)

    /** Bumped on every stored answer: the screen applies it at once. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /** [run] is active (Sports visible): the refresh never sends match requests itself then. */
    @Volatile var running: Boolean = false
        private set

    /** The games on screen that may be asked now ([focus]: leagues in view). Replaces the previous set. */
    fun offer(list: List<Want>, focus: Set<String>) {
        ensureLoaded()
        val due = synchronized(lock) {
            wants.clear()
            list.forEach { wants[it.id] = it }
            this.focus = focus
            dueLocked(clock()).isNotEmpty()
        }
        if (due) wake.trySend(Unit)
    }

    /** The selected game(s): asked before anything else, now. */
    fun prioritize(ids: Set<String>) {
        if (ids == selected) return
        selected = ids
        if (ids.isNotEmpty()) {
            selectedAtMs = clock()
            log("open sel=${ids.size}")
        }
        wake.trySend(Unit)
    }

    /** The current answer for [id] under [key], or null (none yet, older key, or past its show limit). */
    fun answer(id: String, key: String): SportsLinkAnswer? = synchronized(lock) { validLocked(id, key, clock())?.answer }

    /** Why [id] has no channel yet; null when its channels are known (or it is not offered for matching). */
    fun status(id: String, key: String): SportsChannelStatus? {
        val now = clock()
        return synchronized(lock) {
            when (val a = validLocked(id, key, now)?.answer) {
                is SportsLinkAnswer.Channels -> if (a.refs.isEmpty()) SportsChannelStatus.NONE else null
                SportsLinkAnswer.Unresolvable -> SportsChannelStatus.NONE
                is SportsLinkAnswer.Stored -> null
                null -> when {
                    id !in wants -> null
                    linker.featureOff(now) -> SportsChannelStatus.NONE
                    (tries[id]?.failures ?: 0) > 0 -> SportsChannelStatus.RETRYING
                    else -> SportsChannelStatus.PENDING
                }
            }
        }
    }

    /**
     * 4.6.7 background initialization: a game offered for matching has never been asked yet (or is being asked now).
     * Retries after a failure do not count: the first fill is done once every offered game was asked once.
     */
    fun firstPassPending(): Boolean {
        val now = clock()
        return synchronized(lock) {
            inFlight.isNotEmpty() || wants.values.any { validLocked(it.id, it.key, now) == null && tries[it.id] == null }
        }
    }

    /** Matching switched off: forget everything held in memory (the disk copy ages out on its own). */
    fun reset() = synchronized(lock) {
        wants.clear(); held.clear(); tries.clear()
    }

    /**
     * Runs while Sports is visible (cancelled when it leaves): one request at a time, highest priority first, waiting
     * for the linker's budget instead of polling it.
     */
    suspend fun run(paused: () -> Boolean = { false }) {
        running = true
        try {
            withContext(Dispatchers.Default) {
                ensureLoaded()
                while (true) {
                    // 4.6.7: background loading held for playback: nothing new is sent (a request on the wire finishes).
                    if (paused()) { withTimeoutOrNull(PAUSED_POLL_MS) { wake.receive() }; continue }
                    val waitMs = step()
                    if (waitMs > 0) withTimeoutOrNull(waitMs) { wake.receive() }
                }
            }
        } finally {
            running = false
        }
    }

    /**
     * Fallback when [run] is not active (a refresh outside the Sports screen, tests): up to [maxRequests] requests
     * inline, within [timeoutMs] in all.
     */
    suspend fun pumpInline(maxRequests: Int, timeoutMs: Long) {
        if (running) return
        withTimeoutOrNull(timeoutMs) {
            var sent = 0
            while (sent < maxRequests) {
                val now = clock()
                val next = synchronized(lock) { nextBatchLocked(now) } ?: break
                if (linker.readyAtMs(now) > now) break
                send(next.first, next.second, now)
                sent++
            }
        }
    }

    /** Sends the next batch if one is due and allowed; returns how long to wait before looking again (0 = now). */
    internal suspend fun step(): Long {
        val now = clock()
        val next = synchronized(lock) { nextBatchLocked(now) } ?: return synchronized(lock) { idleWaitLocked(now) }
        val (batch, priority) = next
        val ready = linker.readyAtMs(now)
        if (ready > now) {
            log("deferred reason=budget waitMs=${ready - now} prio=$priority")
            return ready - now
        }
        if (priority > PRIO_SELECTED) {
            val wait = synchronized(lock) {
                while (backgroundSent.isNotEmpty() && now - backgroundSent.first() >= 60_000L) backgroundSent.removeFirst()
                if (backgroundSent.size >= BACKGROUND_PER_MINUTE) backgroundSent.first() + 60_000L - now else 0L
            }
            if (wait > 0) {
                log("deferred reason=reserve waitMs=$wait prio=$priority")
                return wait
            }
        }
        send(batch, priority, now)
        return 0L
    }

    private suspend fun send(batch: List<Want>, priority: Int, now: Long) {
        val ids = batch.mapTo(LinkedHashSet()) { it.id }
        synchronized(lock) {
            inFlight += ids
            if (priority > PRIO_SELECTED) backgroundSent.addLast(now)
        }
        val started = clock()
        log("send league=${batch.first().candidate.event.leagueId} n=${batch.size} prio=$priority")
        val result = try {
            withTimeoutOrNull(requestTimeoutMs) { linker.link(batch.map { it.candidate }) }
        } catch (c: CancellationException) {
            synchronized(lock) { inFlight -= ids }
            throw c
        } catch (_: Exception) {
            null
        }
        val sent = linker.lastSentIds() ?: ids
        val at = clock()
        var matched = 0; var none = 0; var failed = 0
        val selectedAnswered = synchronized(lock) {
            inFlight -= ids
            var sel = false
            for (w in batch) {
                val a = result?.get(w.id)
                if (a != null) {
                    held[w.id] = Held(a, w.key, at)
                    tries[w.id] = Tries(at, 0)
                    if (a is SportsLinkAnswer.Channels && a.refs.isNotEmpty() || a is SportsLinkAnswer.Stored) matched++ else none++
                    if (w.id in selected) sel = true
                } else if (w.id in sent) {
                    val t = tries.getOrPut(w.id) { Tries(at, 0) }
                    t.lastSentMs = at
                    t.failures++
                    failed++
                }
            }
            sel
        }
        val sel = if (selectedAnswered) " sel=1 sinceOpenMs=${at - selectedAtMs}" else ""
        log("answer n=${batch.size} matched=$matched none=$none failed=$failed ms=${at - started}$sel")
        if (matched + none > 0) {
            _revision.value++
            persist()
        } else if (failed > 0) {
            _revision.value++ // PENDING → RETRYING is shown too
        }
    }

    /** Highest-priority due game's league, up to [SportsChannelMatch.MAX_PER_REQUEST] due games of it, best first. */
    private fun nextBatchLocked(now: Long): Pair<List<Want>, Int>? {
        val due = dueLocked(now)
        if (due.isEmpty()) return null
        val top = due.first()
        val league = top.second.candidate.event.leagueId
        val batch = due.filter { it.second.candidate.event.leagueId == league }.take(SportsChannelMatch.MAX_PER_REQUEST)
        return batch.map { it.second } to top.first
    }

    /** Due games with their priority, best first. */
    private fun dueLocked(now: Long): List<Pair<Int, Want>> {
        val out = ArrayList<Pair<Int, Want>>()
        for (w in wants.values) {
            if (w.id in inFlight) continue
            val h = validLocked(w.id, w.key, now)
            val t = tries[w.id]
            val sel = w.id in selected
            val m = w.candidate.match
            val live = m.state == NativeMatchState.IN || m.state == NativeMatchState.DELAYED
            val p = if (h == null) {
                if (t != null && t.failures > 0 && now - t.lastSentMs < gameRetryMs(t.failures)) continue
                when {
                    sel -> PRIO_SELECTED
                    live -> PRIO_LIVE
                    w.candidate.event.leagueId in focus -> PRIO_IN_VIEW
                    m.startTimeMs - now <= SOON_MS -> PRIO_SOON
                    else -> PRIO_LATER
                }
            } else {
                if (now - h.atMs < revalidateMs(h.answer)) continue
                if (t != null && t.failures > 0 && now - t.lastSentMs < gameRetryMs(t.failures)) continue
                if (sel || live) PRIO_RECHECK_NOW else PRIO_RECHECK
            }
            out += p to w
        }
        out.sortWith(compareBy({ it.first }, { it.second.candidate.match.startTimeMs }, { it.second.id }))
        return out
    }

    /** Nothing due: wake when the earliest retry or re-check comes due (at most [IDLE_MS]). */
    private fun idleWaitLocked(now: Long): Long {
        var next = now + IDLE_MS
        for (w in wants.values) {
            val t = tries[w.id]
            if (t != null && t.failures > 0) next = minOf(next, t.lastSentMs + gameRetryMs(t.failures))
            held[w.id]?.takeIf { it.key == w.key }?.let { next = minOf(next, it.atMs + revalidateMs(it.answer)) }
        }
        return (next - now).coerceAtLeast(MIN_WAIT_MS)
    }

    private fun validLocked(id: String, key: String, now: Long): Held? =
        held[id]?.takeIf { it.key == key && now - it.atMs in 0..showMs(it.answer) }

    private fun ensureLoaded() {
        if (synchronized(lock) { loaded.also { loaded = true } }) return
        val now = clock()
        val entries = runCatching { cache.load() }.getOrDefault(emptyList())
        synchronized(lock) {
            for (e in entries) {
                val answer = e.refs?.let { SportsLinkAnswer.Channels(it) } ?: SportsLinkAnswer.Unresolvable
                if (now - e.atMs !in 0..showMs(answer)) continue
                if (held[e.eventId] == null) held[e.eventId] = Held(answer, e.key, e.atMs)
            }
        }
        if (entries.isNotEmpty()) log("restored n=${entries.size}")
    }

    /** Channel and "unresolvable" answers still within their show limit (a stored backend game is not kept on disk). */
    private suspend fun persist() {
        if (cache === SportsLinkCache.None) return
        val now = clock()
        val entries = synchronized(lock) {
            held.entries.mapNotNull { (id, h) ->
                if (now - h.atMs !in 0..showMs(h.answer)) return@mapNotNull null
                when (val a = h.answer) {
                    is SportsLinkAnswer.Channels -> SportsLinkCacheEntry(id, h.key, h.atMs, a.refs)
                    SportsLinkAnswer.Unresolvable -> SportsLinkCacheEntry(id, h.key, h.atMs, null)
                    is SportsLinkAnswer.Stored -> null
                }
            }
        }
        withContext(Dispatchers.IO) { runCatching { cache.save(entries) } }
    }

    companion object {
        const val PRIO_SELECTED = 0
        const val PRIO_LIVE = 1
        const val PRIO_IN_VIEW = 2
        const val PRIO_SOON = 3
        const val PRIO_LATER = 4
        const val PRIO_RECHECK_NOW = 5
        const val PRIO_RECHECK = 6

        /** Background work leaves the last 2 requests of each minute ([BackendChannelMatchLinker] allows 5) to opened games. */
        const val BACKGROUND_PER_MINUTE = 3
        const val SOON_MS = 3 * 3_600_000L
        /** An answer is re-checked in the background after this, and still shown meanwhile. */
        const val REVALIDATE_MS = 10 * 60_000L
        /** A channel / "none" answer not re-confirmed within this is no longer shown. */
        const val SHOW_MS = 30 * 60_000L
        /** "Cannot identify the game" and a stored backend game: re-checked after 30 min, shown up to 60 min. */
        const val SLOW_REVALIDATE_MS = 30 * 60_000L
        const val SLOW_SHOW_MS = 60 * 60_000L
        const val MAX_GAME_RETRY_MS = 120_000L
        const val IDLE_MS = 30_000L
        /** How often a paused queue (background loading held for playback) looks again. */
        const val PAUSED_POLL_MS = 1_000L
        const val MIN_WAIT_MS = 250L

        fun revalidateMs(a: SportsLinkAnswer): Long = if (a is SportsLinkAnswer.Channels) REVALIDATE_MS else SLOW_REVALIDATE_MS
        fun showMs(a: SportsLinkAnswer): Long = if (a is SportsLinkAnswer.Channels) SHOW_MS else SLOW_SHOW_MS

        /** 15 s, 30 s, 60 s, then every 2 min. */
        fun gameRetryMs(failures: Int): Long = (15_000L shl (failures - 1).coerceIn(0, 3)).coerceAtMost(MAX_GAME_RETRY_MS)
    }
}

/** One kept answer: [refs] null = the backend cannot identify the game. */
data class SportsLinkCacheEntry(val eventId: String, val key: String, val atMs: Long, val refs: List<SportsChannelRef>?)

/**
 * Persistent copy of channel-match answers (4.6.6 MATCH-LATENCY), so Sports shows known channels at once after a
 * restart. Holds only what the backend answered for device games: the device event id (league + ESPN game id), the
 * request key, the answer time and the brand's channel references. No account, device, profile or stream data.
 */
interface SportsLinkCache {
    fun load(): List<SportsLinkCacheEntry>
    fun save(entries: List<SportsLinkCacheEntry>)
    fun clear()

    object None : SportsLinkCache {
        override fun load(): List<SportsLinkCacheEntry> = emptyList()
        override fun save(entries: List<SportsLinkCacheEntry>) = Unit
        override fun clear() = Unit
    }
}

/** One small JSON file, replaced atomically; any failure leaves nothing cached. In `noBackupFilesDir`. */
class FileSportsLinkCache(private val file: File) : SportsLinkCache {

    @Synchronized
    override fun load(): List<SportsLinkCacheEntry> = runCatching {
        if (!file.isFile || file.length() > MAX_BYTES) return emptyList()
        decode(file.readText())
    }.getOrElse { clear(); emptyList() }

    @Synchronized
    override fun save(entries: List<SportsLinkCacheEntry>) {
        runCatching {
            if (entries.isEmpty()) { clear(); return }
            var kept = entries.sortedByDescending { it.atMs }
            var text = encode(kept)
            while (text.length > MAX_BYTES && kept.isNotEmpty()) {
                kept = kept.dropLast(maxOf(1, kept.size / 4))
                text = encode(kept)
            }
            if (kept.isEmpty()) { clear(); return }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }.onFailure { clear() }
    }

    @Synchronized
    override fun clear() {
        runCatching { file.delete(); File(file.parentFile, file.name + ".tmp").delete() }
    }

    companion object {
        const val FILE_NAME = "sports_links_v1.json"
        private const val VERSION = 1
        private const val MAX_BYTES = 256 * 1024

        fun encode(entries: List<SportsLinkCacheEntry>): String = JSONObject()
            .put("v", VERSION)
            .put("links", JSONArray().apply {
                for (e in entries) put(
                    JSONObject().put("id", e.eventId).put("key", e.key).put("at", e.atMs).apply {
                        e.refs?.let { refs -> put("channels", JSONArray().apply { refs.forEach { put(ref(it)) } }) }
                    },
                )
            }).toString()

        private fun ref(r: SportsChannelRef): JSONObject = JSONObject()
            .put("channelId", r.channelId)
            .put("remoteId", r.remoteId)
            .putOpt("epgChannelId", r.epgChannelId)
            .put("name", r.name)
            .putOpt("category", r.category)
            .putOpt("logoUrl", r.logoUrl)
            .putOpt("networkKey", r.networkKey)
            .put("confidence", r.confidence)
            .put("reason", r.reason)

        /** Strict: an unknown version or any malformed entry drops the whole file (it is only a cache). */
        fun decode(text: String): List<SportsLinkCacheEntry> {
            val root = JSONObject(text)
            require(root.optInt("v") == VERSION)
            val arr = root.getJSONArray("links")
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val id = o.getString("id")
                require(SportsHybridDiscovery.isDeviceEventId(id))
                SportsLinkCacheEntry(
                    eventId = id,
                    key = o.getString("key"),
                    atMs = o.getLong("at"),
                    refs = o.optJSONArray("channels")?.let { a ->
                        (0 until a.length()).map { j ->
                            val c = a.getJSONObject(j)
                            val r = SportsChannelRef(
                                channelId = c.getString("channelId"),
                                remoteId = c.getString("remoteId"),
                                epgChannelId = c.optString("epgChannelId").takeIf { c.has("epgChannelId") },
                                name = c.getString("name"),
                                category = c.optString("category").takeIf { c.has("category") },
                                logoUrl = c.optString("logoUrl").takeIf { c.has("logoUrl") },
                                networkKey = c.optString("networkKey").takeIf { c.has("networkKey") },
                                confidence = c.getInt("confidence"),
                                reason = c.getString("reason"),
                            )
                            // Same contract filter as a fresh answer: nothing outside it is ever restored.
                            require(r.reason in SportsChannelMatch.ACCEPTED_REASONS && r.confidence >= SportsChannelMatch.MIN_CONFIDENCE && r.remoteId.isNotBlank())
                            r
                        }.take(SportsChannelMatch.MAX_CHANNELS)
                    },
                )
            }
        }
    }
}
