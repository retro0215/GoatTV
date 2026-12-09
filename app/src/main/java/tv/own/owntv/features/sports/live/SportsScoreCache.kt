package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persistent copy of the device's own scoreboard answers, so returning to Sports after the app restarted can show
 * the last scores at once ([EspnSportsStatusFeed]). OFF unless BOTH its build gate (SPORTS_FEED_PERSIST) and the
 * remote grant's [SportsFeedConfig.cacheEnabled] allow it, pending written ESPN caching authorization.
 *
 * Kept minimal: per league and ESPN day, the fetch time and, per game, the provider id, league, start, state,
 * status text, team names / abbreviations and scores. No records, line scores, broadcasts, summaries, box scores,
 * account or device data. Stored in `noBackupFilesDir`: never in Android backups or GoatTV's own backup export.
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
            val text = encode(days)
            if (text.length > MAX_BYTES) return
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
        private const val VERSION = 1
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
                        cachedAtMs = at,
                    )
                })
            }
        }

        private fun competitor(o: JSONObject) = NativeCompetitor(
            displayName = o.getString("name"),
            shortDisplayName = o.optString("short").takeIf { o.has("short") },
            abbreviation = o.optString("abbr").takeIf { o.has("abbr") },
            score = o.optString("score").takeIf { o.has("score") },
        )
    }
}
