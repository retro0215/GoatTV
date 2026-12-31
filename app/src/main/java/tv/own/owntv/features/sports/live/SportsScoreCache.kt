package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persistent copy of the device's own scoreboard answers, so returning to Sports after the app restarted shows the
 * last games at once ([EspnSportsStatusFeed]), then refreshes them in the background. Needs its build gate
 * (SPORTS_FEED_PERSIST: on for all four brands since 4.6.5, owner 14 Dec 2026) and the grant's
 * [SportsFeedConfig.cacheEnabled] (on unless the grant switches it off).
 *
 * Per league and ESPN day: the fetch time and, per game, what its scoreboard card shows (v2, 4.6.5): provider id,
 * league, start, state, status text, title, venue, broadcasts, and per team names / abbreviations, score, record,
 * line scores, ESPN logo URL and probables, so a restored card looks and links like a fresh one. No summaries, box
 * scores, fight cards, account or device data. Bounded ([MAX_BYTES], newest days kept) and aged out by the feed
 * ([SportsFeedConfig.cacheMaxAgeMs]). Stored in `noBackupFilesDir`: never in Android backups or GoatTV's own backup
 * export.
 * Read only to show data under a valid grant; deleted when the backend withholds the grant or ESPN refuses access.
 */
interface SportsScoreCache {
    fun load(): List<SportsScoreCacheDay>
    fun save(days: List<SportsScoreCacheDay>)
    fun clear()

    object None : SportsScoreCache {
        override fun load(): List<SportsScoreCacheDay> = emptyList()
        override fun save(days: List<SportsScoreCacheDay>) = Unit
        override fun clear() = Unit
    }
}

/** One league-day as cached: [atMs] = wall-clock time of the answer (age checks across restarts). */
data class SportsScoreCacheDay(val league: String, val day: String, val atMs: Long, val matches: List<NativeSportsMatch>)

/** File implementation: one small JSON document, replaced atomically. Every failure leaves nothing cached. */
class FileSportsScoreCache(private val file: File) : SportsScoreCache {

    @Synchronized
    override fun load(): List<SportsScoreCacheDay> = runCatching {
        if (!file.isFile || file.length() > MAX_BYTES) return emptyList()
        decode(file.readText())
    }.getOrElse { clear(); emptyList() }

    @Synchronized
    override fun save(days: List<SportsScoreCacheDay>) {
        runCatching {
            if (days.isEmpty()) { clear(); return }
            // Bounded: over the size limit, the oldest answers are left out (newest kept) rather than keeping an
            // older file; nothing fits → nothing cached.
            var kept = days.sortedByDescending { it.atMs }
            var text = encode(kept)
            while (text.length > MAX_BYTES && kept.isNotEmpty()) {
                kept = kept.dropLast(1)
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
        const val FILE_NAME = "sports_scores_v1.json"
        /** v2 (4.6.5) adds the card fields; a v1 file is dropped (it was never enabled for customers). */
        private const val VERSION = 2
        private const val MAX_BYTES = 512 * 1024

        fun encode(days: List<SportsScoreCacheDay>): String = JSONObject()
            .put("v", VERSION)
            .put("days", JSONArray().apply {
                for (d in days) put(JSONObject().put("league", d.league).put("day", d.day).put("at", d.atMs).put("games", JSONArray().apply {
                    for (m in d.matches) put(
                        JSONObject()
                            .put("id", m.providerEventId)
                            .put("slug", m.leagueSlug)
                            .put("start", m.startTimeMs)
                            .put("state", m.state.name)
                            .putOpt("detail", m.detail)
                            .putOpt("title", m.title)
                            .putOpt("venue", m.venue)
                            .put("broadcasts", JSONArray().apply { m.broadcasts.forEach { b -> put(JSONObject().put("name", b.name).putOpt("market", b.market)) } })
                            .put("home", team(m.home))
                            .put("away", team(m.away)),
                    )
                }))
            }).toString()

        private fun team(c: NativeCompetitor): JSONObject = JSONObject()
            .put("name", c.displayName)
            .putOpt("short", c.shortDisplayName)
            .putOpt("abbr", c.abbreviation)
            .putOpt("score", c.score)
            .putOpt("record", c.record)
            .putOpt("logo", c.logoUrl)
            .put("lines", JSONArray().apply { c.lineScores.forEach { put(it ?: JSONObject.NULL) } })
            .put("probables", JSONArray().apply { c.probables.forEach { p -> put(JSONObject().put("label", p.label).put("name", p.name).putOpt("summary", p.summary)) } })

        /** Strict: an unknown version or any malformed day drops the whole file (it is only a cache). */
        fun decode(text: String): List<SportsScoreCacheDay> {
            val root = JSONObject(text)
            require(root.optInt("v") == VERSION)
            val arr = root.getJSONArray("days")
            return (0 until arr.length()).map { i ->
                val d = arr.getJSONObject(i)
                val league = d.getString("league")
                require(league in NativeLeagueMap.supportedLeagueIds)
                val at = d.getLong("at")
                val games = d.getJSONArray("games")
                SportsScoreCacheDay(league, d.getString("day"), at, (0 until games.length()).map { j ->
                    val g = games.getJSONObject(j)
                    NativeSportsMatch(
                        providerEventId = g.getString("id"),
                        leagueSlug = g.getString("slug"),
                        startTimeMs = g.getLong("start"),
                        state = NativeMatchState.valueOf(g.getString("state")),
                        detail = g.optString("detail").takeIf { g.has("detail") },
                        home = competitor(g.getJSONObject("home")),
                        away = competitor(g.getJSONObject("away")),
                        updatedAtMs = at,
                        broadcasts = g.optJSONArray("broadcasts")?.let { a ->
                            (0 until a.length()).map { k -> a.getJSONObject(k).let { b -> NativeBroadcast(b.getString("name"), b.optString("market").takeIf { b.has("market") }) } }
                        }.orEmpty().take(NativeSportsMatch.MAX_BROADCASTS),
                        cachedAtMs = at,
                        venue = g.optString("venue").takeIf { g.has("venue") },
                        title = g.optString("title").takeIf { g.has("title") },
                    )
                })
            }
        }

        private fun competitor(o: JSONObject) = NativeCompetitor(
            displayName = o.getString("name"),
            shortDisplayName = o.optString("short").takeIf { o.has("short") },
            abbreviation = o.optString("abbr").takeIf { o.has("abbr") },
            score = o.optString("score").takeIf { o.has("score") },
            record = o.optString("record").takeIf { o.has("record") },
            // ESPN's image CDN only, as the scoreboard parser accepts it.
            logoUrl = o.optString("logo").takeIf { o.has("logo") && it.startsWith("https://a.espncdn.com/") },
            lineScores = o.optJSONArray("lines")?.let { a -> (0 until a.length()).map { k -> if (a.isNull(k)) null else a.getString(k) } }.orEmpty(),
            probables = o.optJSONArray("probables")?.let { a ->
                (0 until a.length()).map { k -> a.getJSONObject(k).let { p -> NativeProbable(p.getString("label"), p.getString("name"), p.optString("summary").takeIf { p.has("summary") }) } }
            }.orEmpty(),
        )
    }
}
