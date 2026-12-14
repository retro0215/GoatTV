package tv.own.owntv.features.sports.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One team-identity rule across the score overlay, hybrid discovery and backend link (Option C `stored`) answers:
 * full name, or abbreviation AND short name; never an abbreviation alone. College abbreviation collisions below are
 * CONSTRUCTED to exercise the rule (the backend's team ids are not visible to the device).
 */
class SportsTeamIdentityTest {

    private fun id(a: Triple<String?, String?, String?>, b: Triple<String?, String?, String?>) =
        SportsStatusOverlay.teamIdentity(a.first, a.second, a.third, b.first, b.second, b.third)

    private val southern = Triple("Southern Jaguars", "Southern", "SOU")
    private val grambling = Triple("Grambling State Tigers", "Grambling", "SOU")

    @Test fun anAbbreviationAloneIsNeverAnIdentity() {
        assertEquals(TeamIdentity.AMBIGUOUS, id(southern, grambling))
        assertEquals(TeamIdentity.AMBIGUOUS, id(southern, Triple("Grambling State Tigers", null, "SOU"))) // no short name to confirm
        // Other college collisions: same abbreviation, different schools.
        assertEquals(TeamIdentity.AMBIGUOUS, id(Triple("Georgia Bulldogs", "Georgia", "UGA"), Triple("Georgia State Panthers", "Georgia St", "UGA")))
        assertEquals(TeamIdentity.AMBIGUOUS, id(Triple("Miami Hurricanes", "Miami", "MIA"), Triple("Miami (OH) RedHawks", "Miami (OH)", "MIA")))
        assertEquals(TeamIdentity.AMBIGUOUS, id(Triple("USC Trojans", "USC", "USC"), Triple("South Carolina Gamecocks", "South Carolina", "USC")))
        assertEquals(TeamIdentity.AMBIGUOUS, id(Triple("North Carolina Tar Heels", "North Carolina", "UNC"), Triple("Northern Colorado Bears", "N Colorado", "UNC")))
        // A shared short name alone is not one either ("Miami" for both Miami schools).
        assertEquals(TeamIdentity.AMBIGUOUS, id(Triple("Miami Hurricanes", "Miami", "MIA"), Triple("Miami (OH) RedHawks", "Miami", "M-OH")))
        assertEquals(TeamIdentity.DIFFERENT, id(southern, Triple("Alcorn State Braves", "Alcorn St", "ALCN")))
        assertEquals(TeamIdentity.DIFFERENT, id(Triple(null, null, null), Triple(null, null, null))) // empty never agrees
    }

    @Test fun legitimateMatchesStillWork() {
        assertEquals(TeamIdentity.SAME, id(southern, southern))
        // Full name (normalized: case, punctuation) even when the abbreviations differ between sources.
        assertEquals(TeamIdentity.SAME, id(Triple("Prairie View A&M Panthers", null, "PV"), Triple("prairie view a&m panthers", "Prairie View", "PVAM")))
        // Name variant, but abbreviation AND short name agree.
        assertEquals(TeamIdentity.SAME, id(Triple("St. Thomas Tommies", "St. Thomas", "STMN"), Triple("St. Thomas (MN) Tommies", "St Thomas", "STMN")))
    }

    // ---- the same rule in every layer -------------------------------------------------------------------

    private val t0 = 1_796_500_000_000L
    private fun team(name: String, short: String?, abbr: String?) = SportsTeam(null, name, short, abbr, null, null)
    private fun comp(name: String, short: String?, abbr: String?) = NativeCompetitor(name, short, abbr, "7")
    private val window = mapOf("ncaab" to (t0 - SportsSlateLogic.HOME_PAST_MS)..(t0 + SportsSlateLogic.HOME_FUTURE_MS))

    private fun event(id: String, home: SportsTeam, away: SportsTeam, start: Long = t0 + 3_600_000L) = SportsEvent(
        id = id, leagueId = "ncaab", title = null, away = away, home = home, startTimeMs = start, status = SportsEventStatus.SCHEDULED,
        statusDetail = null, venueName = null, priority = 50, broadcasts = emptyList(), updatedAtMs = t0 - 86_400_000L,
    )

    private fun match(home: NativeCompetitor, away: NativeCompetitor, id: String = "401") =
        NativeSportsMatch(id, "mens-college-basketball", t0 + 3_600_000L, NativeMatchState.IN, "1st 10:00", home, away, t0)

    private val pvComp = comp("Prairie View A&M Panthers", "Prairie View", "PV")
    private val pv = team("Prairie View A&M Panthers", "Prairie View", "PV")
    private val southernComp = comp("Southern Jaguars", "Southern", "SOU")
    private val southernTeam = team("Southern Jaguars", "Southern", "SOU")
    private val gramblingTeam = team("Grambling State Tigers", "Grambling", "SOU")

    @Test fun backendLinkAnswersNeedTheSameTeamsInExactlyOneOrientation() {
        val candidate = SportsHybridDiscovery.discover(emptyList(), listOf(match(pvComp, southernComp)), window).single().event
        val good = event("evt_0123456789abcdef0123", pv, southernTeam)
        assertTrue(SportsHybridDiscovery.acceptsLink(candidate, good))
        assertTrue(SportsHybridDiscovery.acceptsLink(candidate, good.copy(home = southernTeam, away = pv))) // flipped listing
        // The collision: Grambling State shares "SOU" with Southern. Refused.
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(away = gramblingTeam)))
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(away = team("Grambling State Tigers", null, "SOU"))))
        // Short name only ("Southern" for another Southern school) is not enough either.
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(away = team("Southern Miss Golden Eagles", "Southern", "USM"))))
        // Existing league / start-time checks unchanged.
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(leagueId = "ncaaf")))
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(startTimeMs = candidate.startTimeMs + 13 * 3_600_000L)))
        // Ambiguous orientation (both teams fit both sides) is refused.
        val twin = SportsHybridDiscovery.discover(emptyList(), listOf(match(comp("Twin A", "Twin", "TW"), comp("Twin B", "Twin", "TW"))), window).single().event
        assertFalse(SportsHybridDiscovery.acceptsLink(twin, event("evt_0123456789abcdef0124", team("Twin B", "Twin", "TW"), team("Twin A", "Twin", "TW")).copy(
            home = team("Other A", "Twin", "TW"), away = team("Other B", "Twin", "TW"))))
    }

    @Test fun scoreOverlayNeverPairsOnAnAbbreviationAlone() {
        val backend = event("evt_pvsouthern000000001", pv, southernTeam)
        val gramblingGame = match(pvComp, comp("Grambling State Tigers", "Grambling", "SOU"))
        assertTrue(SportsStatusOverlay.pair(listOf(backend), listOf(gramblingGame)).isEmpty())
        assertEquals(listOf(backend), SportsStatusOverlay.overlay(listOf(backend), listOf(gramblingGame)))
        // The real game pairs and gets its live state.
        val live = SportsStatusOverlay.overlay(listOf(backend), listOf(match(pvComp, southernComp))).single()
        assertEquals(SportsEventStatus.LIVE, live.status)
        assertEquals(backend.id, live.id)
        // WAS: swapped sides never paired. Owner 14 Dec 2026: SAME identities on swapped sides pair (strict evidence) and
        // the card takes ESPN's sides, so each score stays with its own team (no flipped scores).
        val swapped = SportsStatusOverlay.overlay(listOf(backend), listOf(match(southernComp, pvComp))).single()
        assertEquals("Southern Jaguars", swapped.home!!.name); assertEquals(southernComp.score, swapped.home!!.score)
        assertEquals("Prairie View A&M Panthers", swapped.away!!.name); assertEquals(pvComp.score, swapped.away!!.score)
        // ...but never on an abbreviation alone, swapped either.
        assertTrue(SportsStatusOverlay.pair(listOf(backend), listOf(match(comp("Grambling State Tigers", "Grambling", "SOU"), pvComp))).isEmpty())
    }

    @Test fun discoveryTreatsAnAmbiguousIdentityAsAlreadyListed() {
        // Backend lists PV vs Southern; the feed's PV vs "SOU"-Grambling at the same time could be the same game
        // under another name: an UPCOMING one is NOT added (no duplicate), and nothing is paired or linked to it either.
        val backend = event("evt_pvsouthern000000001", pv, southernTeam)
        val ambiguous = match(pvComp, comp("Grambling State Tigers", "Grambling", "SOU"))
        val upcoming = ambiguous.copy(state = NativeMatchState.PRE, detail = null)
        assertTrue(SportsHybridDiscovery.discover(listOf(backend), listOf(upcoming), window).isEmpty())
        assertTrue(SportsStatusOverlay.pair(listOf(backend), listOf(ambiguous)).isEmpty())
        // WAS: a LIVE ambiguous game was hidden too. R4 (owner, 14 Dec 2026): an ambiguous identity never hides a live or
        // final game: it is shown as a device game (unpaired; the backend card is left as it is).
        assertEquals(SportsEventStatus.LIVE, SportsHybridDiscovery.discover(listOf(backend), listOf(ambiguous), window).single().event.status)
        // A clearly different game is added.
        val other = match(comp("Alcorn State Braves", "Alcorn St", "ALCN"), comp("Jackson State Tigers", "Jackson St", "JKST"), id = "402")
        assertEquals(1, SportsHybridDiscovery.discover(listOf(backend), listOf(other), window).size)
    }
}
