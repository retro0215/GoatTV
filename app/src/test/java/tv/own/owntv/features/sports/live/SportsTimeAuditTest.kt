package tv.own.owntv.features.sports.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Owner item 3 (14 Dec 2026), app side: UTC conversion, device zone, Eastern Time, DST (US 2026-03-08 and 2026-11-01),
 * midnight rollover ("Today" / "Tomorrow"), evening games that must not appear the next morning, scheduled → live →
 * final, expiry and stale (offline) statuses, across every supported league. Offline fixtures only.
 */
class SportsTimeAuditTest {

    private fun ms(iso: String) = SportsApiParser.parseIsoUtcMs(iso)!!
    private val minute = 60_000L
    private val hour = 3_600_000L
    private val newYork = TimeZone.getTimeZone("America/New_York")
    private val losAngeles = TimeZone.getTimeZone("America/Los_Angeles")
    private val utc = TimeZone.getTimeZone("UTC")

    private fun fmt(pattern: String, zone: TimeZone): (Long) -> String {
        val f = SimpleDateFormat(pattern, Locale.US).apply { timeZone = zone }
        return { f.format(Date(it)) }
    }

    /** The card's label exactly as the app builds it, with formatters in [zone] (the device zone). */
    private fun label(start: Long, now: Long, zone: TimeZone) = SportsTimeLabels.startLabel(
        start, now, zone, fmt("h:mm a", zone), fmt("EEE, MMM d", zone), "Today", "Tomorrow", "%1\$s %2\$s",
    )

    // ---- UTC conversion ---------------------------------------------------------------------------------------------

    @Test fun isoInstantsAreParsedAsInstants_offsetsIncluded_neverAsLocalTime() {
        val snf = ms("2026-12-14T01:20:00Z")
        assertEquals(snf, ms("2026-12-14T01:20Z"))
        assertEquals(snf, ms("2026-12-14T01:20:00.000Z"))
        assertEquals(snf, ms("2026-12-13T20:20:00-05:00")) // 8:20 PM EST
        assertEquals(snf, ms("2026-12-13T17:20:00-0800")) // 5:20 PM PST
        assertEquals(snf, ms("2026-12-14T01:20:00+00:00"))
        // A time without a zone is refused (never read as device-local time).
        assertNull(SportsApiParser.parseIsoUtcMs("2026-12-13T20:20:00"))
        assertEquals(java.time.Instant.parse("2026-12-14T01:20:00Z").toEpochMilli(), snf)
    }

    // ---- evening games, Today / Tomorrow, midnight ------------------------------------------------------------------

    /** 8:20 PM ET = 01:20Z on the NEXT UTC day: "Today 8:20 PM" in New York, "Today 5:20 PM" in Los Angeles. */
    @Test fun eveningGameIsTodayInTheDeviceZone_notTheNextMorning() {
        val snf = ms("2026-12-14T01:20:00Z")
        val sundayAfternoon = ms("2026-12-13T18:00:00Z") // 1 PM ET / 10 AM PT, Sun Dec 13
        assertEquals("Today 8:20 PM", label(snf, sundayAfternoon, newYork))
        assertEquals("Today 5:20 PM", label(snf, sundayAfternoon, losAngeles))
        // Only a device really set to UTC sees the next day.
        assertEquals("Tomorrow 1:20 AM", label(snf, sundayAfternoon, utc))
        // Saturday: tomorrow evening.
        assertEquals("Tomorrow 8:20 PM", label(snf, ms("2026-12-12T18:00:00Z"), newYork))
        // Later on Sunday evening in New York (already 00:30Z Monday in UTC): still today.
        assertEquals("Today 8:20 PM", label(snf, ms("2026-12-14T00:30:00Z"), newYork))
    }

    @Test fun midnightRollover() {
        val snf = ms("2026-12-14T01:20:00Z")
        val beforeMidnightEt = ms("2026-12-14T04:59:59Z") // 11:59:59 PM ET Sun
        assertEquals("Today 8:20 PM", label(snf, beforeMidnightEt, newYork))
        assertEquals(1_000L, SportsTimeLabels.millisUntilNextDay(beforeMidnightEt, newYork))
        // After midnight ET the game is yesterday's: a dated label, never "Today" / "Tomorrow".
        assertEquals("Sun, Dec 13 8:20 PM", label(snf, beforeMidnightEt + 1_000L, newYork))
        // A 12:30 AM game is "Tomorrow" the evening before and "Today" after midnight.
        val late = ms("2026-12-15T05:30:00Z") // 12:30 AM ET Tue Dec 15
        assertEquals("Tomorrow 12:30 AM", label(late, ms("2026-12-15T02:00:00Z"), newYork))
        assertEquals("Today 12:30 AM", label(late, ms("2026-12-15T05:10:00Z"), newYork))
    }

    // ---- DST ----------------------------------------------------------------------------------------------------------

    /** Spring forward, Sun 2026-03-08 2:00 AM EST → 3:00 AM EDT: a 23-hour day. */
    @Test fun springForward_20260308() {
        val earlyMorning = ms("2026-03-08T06:30:00Z") // 1:30 AM EST
        assertEquals("Today 1:00 PM", label(ms("2026-03-08T17:00:00Z"), earlyMorning, newYork)) // 1 PM EDT = 17:00Z
        assertEquals("Today 8:20 PM", label(ms("2026-03-09T00:20:00Z"), earlyMorning, newYork)) // 8:20 PM EDT = 00:20Z
        assertEquals("Tomorrow 7:00 PM", label(ms("2026-03-09T23:00:00Z"), earlyMorning, newYork))
        val midnight = ms("2026-03-08T05:00:00Z") // 12:00 AM EST
        assertEquals(23 * hour, SportsTimeLabels.millisUntilNextDay(midnight, newYork))
        assertEquals(1, SportsTimeLabels.dayOffset(ms("2026-03-09T04:30:00Z"), earlyMorning, newYork)) // 12:30 AM EDT Mon
        assertEquals(0, SportsTimeLabels.dayOffset(ms("2026-03-09T03:30:00Z"), earlyMorning, newYork)) // 11:30 PM EDT Sun
        // Los Angeles is still on Saturday evening (10:30 PM PST) and switches at its own 2 AM: tomorrow, at the PDT time.
        assertEquals("Tomorrow 5:20 PM", label(ms("2026-03-09T00:20:00Z"), earlyMorning, losAngeles))
    }

    /** Fall back, Sun 2026-11-01 2:00 AM EDT → 1:00 AM EST: a 25-hour day. */
    @Test fun fallBack_20261101() {
        val morning = ms("2026-11-01T14:00:00Z") // 9 AM EST
        assertEquals("Today 1:00 PM", label(ms("2026-11-01T18:00:00Z"), morning, newYork)) // 1 PM EST = 18:00Z
        assertEquals("Today 8:20 PM", label(ms("2026-11-02T01:20:00Z"), morning, newYork)) // SNF 8:20 PM EST
        assertEquals("Today 5:20 PM", label(ms("2026-11-02T01:20:00Z"), morning, losAngeles))
        val midnight = ms("2026-11-01T04:00:00Z") // 12:00 AM EDT
        assertEquals(25 * hour, SportsTimeLabels.millisUntilNextDay(midnight, newYork))
        // Saturday evening before the change: Sunday's games are "Tomorrow" at their EST time.
        assertEquals("Tomorrow 1:00 PM", label(ms("2026-11-01T18:00:00Z"), ms("2026-10-31T22:00:00Z"), newYork))
    }

    /** The device asks ESPN for US/Eastern days: an 8:20 PM ET game (01:20Z) belongs to the Eastern day it is played on. */
    @Test fun espnDaysAreEasternAndDstAware() {
        assertEquals(LocalDate.of(2026, 12, 13), EspnScoreboard.espnDay(ms("2026-12-14T01:20:00Z")))
        assertEquals(LocalDate.of(2026, 12, 14), EspnScoreboard.espnDay(ms("2026-12-14T05:00:00Z"))) // midnight EST
        assertEquals(LocalDate.of(2026, 3, 8), EspnScoreboard.espnDay(ms("2026-03-09T03:59:00Z"))) // 11:59 PM EDT
        assertEquals(LocalDate.of(2026, 11, 1), EspnScoreboard.espnDay(ms("2026-11-02T04:59:00Z"))) // 11:59 PM EST
        // A Los Angeles evening (10:30 PM PT = 1:30 AM ET next day) still asks for the day before (late games).
        val laEvening = ms("2026-12-14T06:30:00Z")
        assertEquals(listOf(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 13), LocalDate.of(2026, 12, 15)),
            EspnScoreboard.daysFor(laEvening - 24 * hour, laEvening + 24 * hour, laEvening))
    }

    // ---- scheduled → live → final, every device league ----------------------------------------------------------------

    private val deviceLeagues = mapOf(
        "nfl" to "nfl", "ncaaf" to "college-football", "nba" to "nba", "ncaab" to "mens-college-basketball",
        "wnba" to "wnba", "nhl" to "nhl", "mlb" to "mlb",
    )

    private fun event(league: String, start: Long, status: SportsEventStatus, updated: Long, id: String = "evt_${league}000000000001") = SportsEvent(
        id = id, leagueId = league, title = null,
        away = SportsTeam("$league.a", "Away Team", "Away", "AWY", null, null), home = SportsTeam("$league.h", "Home Team", "Home", "HOM", null, null),
        startTimeMs = start, status = status, statusDetail = null, venueName = null, priority = 50, broadcasts = emptyList(), updatedAtMs = updated,
    )

    private fun match(slug: String, start: Long, state: NativeMatchState, updated: Long, home: String? = "3", away: String? = "1") =
        NativeSportsMatch("401", slug, start, state, if (state == NativeMatchState.PRE) null else "Live", NativeCompetitor("Home Team", "Home", "HOM", home),
            NativeCompetitor("Away Team", "Away", "AWY", away), updated)

    @Test fun scheduledToLiveToFinal_inEveryDeviceLeague_neverBackwards() {
        val start = ms("2026-12-14T01:20:00Z")
        for ((league, slug) in deviceLeagues) {
            val scheduled = event(league, start, SportsEventStatus.SCHEDULED, start - 6 * hour)
            val live = SportsStatusOverlay.overlay(listOf(scheduled), listOf(match(slug, start, NativeMatchState.IN, start + 30 * minute))).single()
            assertEquals(league, SportsEventStatus.LIVE, live.status)
            assertTrue(league, live.showsScores)
            val final = SportsStatusOverlay.overlay(listOf(scheduled), listOf(match(slug, start, NativeMatchState.POST, start + 3 * hour, "5", "2"))).single()
            assertEquals(league, SportsEventStatus.FINAL, final.status)
            assertEquals(league, "5", final.home!!.score)
            // A backend card already FINAL is never made live again, and a live card never goes back to scheduled.
            val apiFinal = event(league, start, SportsEventStatus.FINAL, start + 4 * hour)
            assertNull(league, SportsStatusOverlay.apply(apiFinal, match(slug, start, NativeMatchState.IN, start + 5 * hour)))
            val apiLive = event(league, start, SportsEventStatus.LIVE, start + hour)
            assertNull(league, SportsStatusOverlay.apply(apiLive, match(slug, start, NativeMatchState.PRE, start + 2 * hour)))
        }
    }

    // ---- expiry and stale statuses, every sport -----------------------------------------------------------------------

    /** League id → sport → maximum game length (SportsGameExpiry, mirrors the backend's MAX_GAME_HOURS). */
    private val leagues = listOf(
        SportsLeague("nfl", "NFL", "NFL", 1, "football", "team"),
        SportsLeague("ncaaf", "NCAAF", "NCAAF", 2, "football", "team"),
        SportsLeague("nba", "NBA", "NBA", 3, "basketball", "team"),
        SportsLeague("ncaab", "NCAAB", "NCAAB", 4, "basketball", "team"),
        SportsLeague("wnba", "WNBA", "WNBA", 5, "basketball", "team"),
        SportsLeague("ncaaw", "NCAAW", "NCAAW", 6, "basketball", "team"),
        SportsLeague("nhl", "NHL", "NHL", 7, "hockey", "team"),
        SportsLeague("mlb", "MLB", "MLB", 8, "baseball", "team"),
        SportsLeague("epl", "EPL", "EPL", 9, "soccer", "team"),
        SportsLeague("ufc", "UFC", "UFC", 10, "mma", "athlete"),
    )
    private val maxHours = mapOf(
        "nfl" to 4.5, "ncaaf" to 4.5, "nba" to 3.5, "ncaab" to 3.5, "wnba" to 3.5, "ncaaw" to 3.5,
        "nhl" to 4.0, "mlb" to 5.0, "epl" to 2.75, "ufc" to 7.0,
    )

    private fun slate(events: List<SportsEvent>, lastSuccess: Long) =
        SportsSlate(leagues, emptyList(), events.associateBy { it.id }, "c", lastSuccess, lastSuccess)

    private fun visibleLive(s: SportsSlate, now: Long) =
        SportsSlateLogic.sections(s, "", "Popular", nowMs = now).flatMap { it.events }.filter { it.status == SportsEventStatus.LIVE }.map { it.leagueId }.toSet()

    /**
     * Online (fresh data): a LIVE game with no change for 30 min leaves at start + max length + 2 h (backend parity), not
     * before. Offline (last successful refresh > 30 min ago, so nothing can confirm overtime): it leaves at start + max
     * length. A game still changing (updated within 30 min) stays either way; a FINAL never expires.
     */
    @Test fun liveGameExpiry_onlineAndOffline_everySport() {
        val start = ms("2026-12-13T20:00:00Z")
        for (l in leagues) {
            val max = (maxHours.getValue(l.id) * hour).toLong()
            val stuck = event(l.id, start, SportsEventStatus.LIVE, updated = start + hour)
            val end = start + max

            // online: data refreshed a minute ago
            assertEquals(l.id, setOf(l.id), visibleLive(slate(listOf(stuck), end + hour), end + hour + minute))
            assertEquals(l.id, setOf(l.id), visibleLive(slate(listOf(stuck), end + 2 * hour), end + 2 * hour))
            assertTrue(l.id, visibleLive(slate(listOf(stuck), end + 2 * hour), end + 2 * hour + 1).isEmpty())

            // offline: the last good answer is from just after the stuck update; the slate is frozen
            val frozen = slate(listOf(stuck), start + hour)
            assertEquals(l.id, setOf(l.id), visibleLive(frozen, end))
            assertTrue("${l.id}: a stale LIVE past its maximum length must not keep showing LIVE", visibleLive(frozen, end + 1).isEmpty())

            // still changing: stays
            val moving = event(l.id, start, SportsEventStatus.LIVE, updated = end + 50 * minute)
            assertEquals(l.id, setOf(l.id), visibleLive(slate(listOf(moving), start + hour), end + hour))
            // final: never expires (pruned only by the home window)
            assertFalse(SportsGameExpiry.isExpired(event(l.id, start, SportsEventStatus.FINAL, start), leagues, end + 10 * hour, start))
        }
    }

    /**
     * WAS: the screen recomputed its rows only when the slate object changed, so a frozen (offline) slate kept a finished
     * game LIVE indefinitely. The screen now re-checks at [SportsSlateLogic.nextExpiryCheckDelayMs].
     */
    @Test fun frozenSlateSchedulesTheNextExpiryCheck() {
        val start = ms("2026-12-13T20:00:00Z")
        val nba = event("nba", start, SportsEventStatus.LIVE, updated = start + hour)
        val frozen = slate(listOf(nba), lastSuccess = start + hour)
        val end = start + (3.5 * hour).toLong()
        assertEquals(SportsSlateLogic.MAX_EXPIRY_CHECK_MS, SportsSlateLogic.nextExpiryCheckDelayMs(frozen, start + 2 * hour))
        assertEquals(10_001L, SportsSlateLogic.nextExpiryCheckDelayMs(frozen, end - 10_000L))
        assertEquals(SportsSlateLogic.MIN_EXPIRY_CHECK_MS, SportsSlateLogic.nextExpiryCheckDelayMs(frozen, end))
        // Nothing unfinished: the longest interval.
        val done = slate(listOf(event("nba", start, SportsEventStatus.FINAL, start)), start)
        assertEquals(SportsSlateLogic.MAX_EXPIRY_CHECK_MS, SportsSlateLogic.nextExpiryCheckDelayMs(done, start))
        // The check time agrees with isExpired, online and offline.
        for (asOf in listOf(start + hour, end + 3 * hour)) {
            val at = SportsGameExpiry.expiresAtMs(nba, "basketball", asOf)!!
            assertFalse(SportsGameExpiry.isExpired(nba, "basketball", at - 1, asOf))
            assertTrue(SportsGameExpiry.isExpired(nba, "basketball", at, asOf))
        }
    }

    /** A TV-listings game whose listings disagree expires from its LATEST listed start (backend catalogGameVisible). */
    @Test fun uncertainListingExpiresFromTheLatestListedStart() {
        val early = ms("2026-12-13T22:30:00Z"); val late = ms("2026-12-13T23:30:00Z")
        val listing = event("nhl", early, SportsEventStatus.UNKNOWN, updated = early - hour).copy(
            source = SportsEvent.SOURCE_CATALOG, timeSource = SportsEvent.TIME_SOURCE_LISTING, timeUncertain = true, listedStartsMs = listOf(early, late),
        )
        val bound = late + 4 * hour + SportsGameExpiry.EXPIRY_MARGIN_MS
        assertFalse(SportsGameExpiry.isExpired(listing, "hockey", bound))
        assertTrue(SportsGameExpiry.isExpired(listing, "hockey", bound + 1))
    }

    /** Device feed games use the same lengths for every device league (stuck "in progress" games are never discovered). */
    @Test fun stuckDeviceGamesExpireInEveryDeviceLeague() {
        val start = ms("2026-12-13T20:00:00Z")
        for ((league, slug) in deviceLeagues) {
            val sport = leagues.first { it.id == league }.sport
            val max = SportsGameExpiry.maxGameMs(sport, delayed = false)
            val m = match(slug, start, NativeMatchState.IN, start + hour)
            assertFalse(league, SportsGameExpiry.isExpired(m, league, start + max + SportsGameExpiry.EXPIRY_MARGIN_MS))
            assertTrue(league, SportsGameExpiry.isExpired(m, league, start + max + SportsGameExpiry.EXPIRY_MARGIN_MS + 1))
        }
    }
}
