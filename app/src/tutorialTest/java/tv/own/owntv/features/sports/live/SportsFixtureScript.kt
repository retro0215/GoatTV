package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * GoatTV Test ONLY (src/tutorialTest). Scripted scoreboards built from the saved ESPN fixtures, served in memory to
 * the REAL [EspnSportsStatusFeed] / [EspnScoreboard] parser. Times are relative to [epochMs], the moment fixture mode
 * was switched on, so every activation replays the same story:
 *
 *  NCAAB (scoreboard_ncaab_2026-02-14.json)
 *   - Ohio State–Virginia ......... upcoming until +2 min, live +2…+8 min (score steps every 20 s), then final
 *   - Prairie View–Southern ....... live since −30 min, score steps every 20 s
 *   - Kansas City–St. Thomas ...... upcoming, +3 h
 *   - SC State–Morgan State ....... postponed (as saved), +1 h
 *  NFL (scoreboard_nfl_scheduled.json)
 *   - Browns–Steelers ............. upcoming, +5 h
 *   - Commanders–Colts ............ delayed since −15 min
 *  MLB (scoreboard_mlb_final.json)
 *   - Braves–Phillies ............. final, −4 h
 *  Any supported league with backend games on screen:
 *   - MIRROR: a copy of a real backend game (same teams and start), live with stepping scores → the overlay must
 *     update that backend card and duplicate prevention must NOT add a second card;
 *   - AMBIGUOUS: another backend game listed with abbreviations only → never added, never linked.
 *
 * Option C answers per game are in [scenarioFor] (keyed by the home team's display name).
 */
internal class SportsFixtureScript(
    private val boards: Map<String, String>,
    val epochMs: Long,
) {
    /** Mocked channel-match answer for a discovered game, by home team display name. */
    enum class Scenario { MATCHED, NO_CHANNELS, UNRESOLVABLE, STORED_MISMATCH, UNAVAILABLE }

    data class Plan(
        val league: String,
        val sourceId: String,
        val startOffsetMs: Long,
        val kind: Kind,
        val scenario: Scenario,
    )

    enum class Kind { TRANSITION, LIVE, UPCOMING, AS_SAVED, DELAYED, FINAL }

    fun scenarioFor(homeName: String): Scenario =
        PLANS.firstOrNull { p -> homeNames[p.sourceId]?.equals(homeName.trim(), ignoreCase = true) == true }?.scenario
            ?: Scenario.NO_CHANNELS

    /** 0-based index of this game among the MATCHED plans (its own donor-channel slice), or -1. */
    fun matchedSlot(homeName: String): Int =
        PLANS.filter { it.scenario == Scenario.MATCHED }
            .indexOfFirst { p -> homeNames[p.sourceId]?.equals(homeName.trim(), ignoreCase = true) == true }

    private val homeNames: Map<String, String> by lazy {
        val out = HashMap<String, String>()
        for ((_, body) in boards) {
            val events = runCatching { JSONObject(body).optJSONArray("events") }.getOrNull() ?: continue
            for (i in 0 until events.length()) {
                val e = events.optJSONObject(i) ?: continue
                val home = competitors(e).firstOrNull { it.optString("homeAway") == "home" } ?: continue
                out[e.optString("id")] = home.optJSONObject("team")?.optString("displayName").orEmpty()
            }
        }
        out
    }

    /** Scoreboard body for an ESPN scoreboard [url] at [nowMs], plus mirror/ambiguous copies of [backend] games. */
    fun body(url: String, nowMs: Long, backend: List<SportsEvent>): String {
        val league = leagueOf(url) ?: return EMPTY
        val out = JSONArray()
        boards[league]?.let { raw ->
            val events = runCatching { JSONObject(raw).optJSONArray("events") }.getOrNull()
            for (i in 0 until (events?.length() ?: 0)) {
                val e = events!!.optJSONObject(i) ?: continue
                val plan = PLANS.firstOrNull { it.league == league && it.sourceId == e.optString("id") } ?: continue
                out.put(scripted(JSONObject(e.toString()), plan, nowMs))
            }
        }
        val donors = backend.filter {
            it.leagueId == league && it.home != null && it.away != null && it.fight == null &&
                kotlin.math.abs(it.startTimeMs - nowMs) <= 12 * HOUR
        }.sortedBy { it.startTimeMs }
        donors.getOrNull(0)?.let { out.put(mirror(it, nowMs)) }
        donors.getOrNull(1)?.let { d -> ambiguous(d)?.let(out::put) }
        return JSONObject().put("events", out).toString()
    }

    private fun scripted(e: JSONObject, p: Plan, nowMs: Long): JSONObject {
        val start = epochMs + p.startOffsetMs
        setDate(e, start)
        when (p.kind) {
            Kind.UPCOMING -> status(e, "STATUS_SCHEDULED", "pre", "Fixture · upcoming", scores = null)
            Kind.AS_SAVED -> Unit // e.g. STATUS_POSTPONED exactly as captured
            Kind.FINAL -> Unit // saved final, scores as captured
            Kind.DELAYED -> status(e, "STATUS_DELAYED", "in", "Delayed", scores = stepScores(nowMs - start, freeze = true))
            Kind.LIVE -> status(e, "STATUS_IN_PROGRESS", "in", clockDetail(nowMs - epochMs), scores = stepScores(nowMs - start))
            Kind.TRANSITION -> when {
                nowMs < start -> status(e, "STATUS_SCHEDULED", "pre", "Fixture · tips off in 2 min", scores = null)
                nowMs < start + TRANSITION_LIVE_MS ->
                    status(e, "STATUS_IN_PROGRESS", "in", clockDetail(nowMs - start), scores = stepScores(nowMs - start))
                else -> status(e, "STATUS_FINAL", "post", "Final", scores = stepScores(TRANSITION_LIVE_MS))
            }
        }
        return e
    }

    private fun mirror(d: SportsEvent, nowMs: Long): JSONObject = event(
        id = "fxmirror" + d.id.takeLast(10),
        startMs = d.startTimeMs,
        home = d.home!!, away = d.away!!,
        abbreviationsOnly = false,
    ).also { status(it, "STATUS_IN_PROGRESS", "in", "Fixture overlay " + clockDetail(nowMs - epochMs), stepScores(nowMs - epochMs)) }

    private fun ambiguous(d: SportsEvent): JSONObject? {
        if (d.home?.abbreviation.isNullOrBlank() || d.away?.abbreviation.isNullOrBlank()) return null
        return event("fxambig" + d.id.takeLast(10), d.startTimeMs, d.home!!, d.away!!, abbreviationsOnly = true)
            .also { status(it, "STATUS_SCHEDULED", "pre", "Fixture · ambiguous", scores = null) }
    }

    private fun event(id: String, startMs: Long, home: SportsTeam, away: SportsTeam, abbreviationsOnly: Boolean): JSONObject {
        fun competitor(t: SportsTeam, side: String, n: Int) = JSONObject()
            .put("type", "team").put("homeAway", side).put("score", "0")
            .put("team", JSONObject().put("id", "fx$n")
                .put("displayName", if (abbreviationsOnly) t.abbreviation else t.name)
                .put("shortDisplayName", if (abbreviationsOnly) t.abbreviation else (t.shortName ?: t.name))
                .put("abbreviation", t.abbreviation ?: ""))
        val c = JSONObject().put("competitors", JSONArray().put(competitor(home, "home", 1)).put(competitor(away, "away", 2)))
        return JSONObject().put("id", id).put("competitions", JSONArray().put(c)).also { setDate(it, startMs) }
    }

    private fun setDate(e: JSONObject, ms: Long) {
        val iso = Instant.ofEpochMilli(ms).truncatedTo(ChronoUnit.MINUTES).toString().removeSuffix(":00Z") + "Z"
        e.put("date", iso)
        e.optJSONArray("competitions")?.optJSONObject(0)?.put("date", iso)
    }

    private fun status(e: JSONObject, name: String, state: String, detail: String, scores: Pair<Int, Int>?) {
        val type = JSONObject().put("name", name).put("state", state).put("completed", state == "post")
            .put("description", detail).put("detail", detail).put("shortDetail", detail)
        e.put("status", JSONObject().put("type", type))
        val c = e.optJSONArray("competitions")?.optJSONObject(0) ?: return
        c.put("status", JSONObject().put("type", JSONObject(type.toString())))
        if (scores != null) for (o in competitors(e)) o.put("score", (if (o.optString("homeAway") == "home") scores.first else scores.second).toString())
    }

    private fun competitors(e: JSONObject): List<JSONObject> {
        val arr = e.optJSONArray("competitions")?.optJSONObject(0)?.optJSONArray("competitors") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    companion object {
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
        const val STEP_MS = 20_000L
        const val TRANSITION_LIVE_MS = 6 * MINUTE
        private const val EMPTY = "{\"events\":[]}"

        val PLANS = listOf(
            Plan("ncaab", "401817516", 2 * MINUTE, Kind.TRANSITION, Scenario.MATCHED),
            Plan("ncaab", "401827032", -30 * MINUTE, Kind.LIVE, Scenario.NO_CHANNELS),
            Plan("ncaab", "401818422", 3 * HOUR, Kind.UPCOMING, Scenario.UNRESOLVABLE),
            Plan("ncaab", "401828693", 1 * HOUR, Kind.AS_SAVED, Scenario.STORED_MISMATCH),
            Plan("nfl", "401872964", 5 * HOUR, Kind.UPCOMING, Scenario.UNAVAILABLE),
            Plan("nfl", "401872965", -15 * MINUTE, Kind.DELAYED, Scenario.MATCHED),
            Plan("mlb", "401907972", -4 * HOUR, Kind.FINAL, Scenario.NO_CHANNELS),
        )

        /** GoatTV league id of an ESPN scoreboard URL (from [EspnScoreboard.url]). */
        fun leagueOf(url: String): String? = EspnScoreboard.supportedLeagueIds.firstOrNull { id ->
            EspnScoreboard.pathFor(id)?.let { url.contains("/" + it.sportPath + "/scoreboard") } == true
        }

        /** Deterministic score after [elapsedMs] of play (one step every [STEP_MS]); [freeze] holds the first step. */
        fun stepScores(elapsedMs: Long, freeze: Boolean = false): Pair<Int, Int> {
            val step = if (freeze) 1 else (elapsedMs.coerceAtLeast(0) / STEP_MS).toInt()
            return (step * 2 + step % 3) to (step * 2 + (step + 1) % 2)
        }

        fun clockDetail(elapsedMs: Long): String {
            val left = (20 * MINUTE - elapsedMs.coerceAtLeast(0) % (20 * MINUTE)) / 1000
            val half = if ((elapsedMs.coerceAtLeast(0) / (20 * MINUTE)) % 2 == 0L) "1st" else "2nd"
            return "%d:%02d - %s".format(left / 60, left % 60, half)
        }
    }
}
