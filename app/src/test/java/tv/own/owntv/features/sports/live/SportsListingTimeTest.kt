package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * R1 (owner, 14 Dec 2026): a provider listing time is shown as a listing ("TV listing 5:30 PM"), never as the start.
 * Backend fields (sports-service `presentCatalogGame`): `timeSource: "provider_listing"` on every catalog game,
 * `timeUncertain: true` + `listedStarts` only when the listings disagree. Offline fixtures only.
 */
class SportsListingTimeTest {

    private fun ms(iso: String) = SportsApiParser.parseIsoUtcMs(iso)!!
    private val newYork = TimeZone.getTimeZone("America/New_York")

    private fun catalogJson(uncertain: Boolean = false) = SportsFixtures.event(
        "evt_cat0123456789abcdef0123", league = "nhl", status = "SCHEDULED", start = "2026-12-13T22:30:00Z",
        home = SportsFixtures.team("nhl.nyr", "New York Rangers", "Rangers", "NYR"),
        away = SportsFixtures.team("nhl.cbj", "Columbus Blue Jackets", "Blue Jackets", "CBJ"),
        broadcasts = emptyList(),
    ).put("source", "catalog").put("sourceNote", "Schedule from TV listings").put("timeSource", "provider_listing").apply {
        if (uncertain) put("timeUncertain", true).put("listedStarts", JSONArray(listOf("2026-12-13T23:00:00Z", "2026-12-13T22:30:00Z", "not a time")))
    }

    @Test fun parserReadsTheListingFields() {
        val e = SportsFixtures.parsed(catalogJson(uncertain = true))
        assertEquals(SportsEvent.TIME_SOURCE_LISTING, e.timeSource)
        assertTrue(e.timeUncertain)
        assertEquals(listOf(ms("2026-12-13T22:30:00Z"), ms("2026-12-13T23:00:00Z")), e.listedStartsMs) // sorted, bad entry dropped
        assertTrue(e.startIsListing)
        // An ingested game: no listing fields, an official start.
        val official = SportsFixtures.parsed(SportsFixtures.event("evt_0123456789abcdef0123", status = "SCHEDULED"))
        assertNull(official.timeSource); assertFalse(official.timeUncertain); assertTrue(official.listedStartsMs.isEmpty())
        assertFalse(official.startIsListing)
        assertNull(SportsEventPresentation.listingTimes(official))
        // Only a real JSON true is uncertain.
        assertFalse(SportsFixtures.parsed(catalogJson().put("timeUncertain", "true")).timeUncertain)
    }

    @Test fun listingTimes_singleAndUncertain() {
        val single = SportsFixtures.parsed(catalogJson())
        assertEquals(ms("2026-12-13T22:30:00Z")..ms("2026-12-13T22:30:00Z"), SportsEventPresentation.listingTimes(single))
        val uncertain = SportsFixtures.parsed(catalogJson(uncertain = true))
        assertEquals(ms("2026-12-13T22:30:00Z")..ms("2026-12-13T23:00:00Z"), SportsEventPresentation.listingTimes(uncertain))
        // A catalog game without timeSource (older backend) is still a listing time.
        assertTrue(SportsFixtures.parsed(catalogJson().apply { remove("timeSource") }).startIsListing)
    }

    /** 4.6.6: a verified soccer kick-off is shown as the start; a broadcast time keeps the listing label. */
    @Test fun verifiedKickoffIsTheStart() {
        val kickoff = SportsFixtures.parsed(catalogJson().put("startTimeKind", "kickoff"))
        assertTrue(kickoff.kickoffVerified)
        assertFalse(kickoff.startIsListing)
        assertNull(SportsEventPresentation.listingTimes(kickoff))
        assertTrue(kickoff.isListingOnly) // still no score, never LIVE
        assertTrue(SportsEventPresentation.fromTvListings(kickoff)) // still "Schedule from TV listings"
        for (other in listOf("broadcast", "KICKOFF", "", "kick-off")) {
            val e = SportsFixtures.parsed(catalogJson().put("startTimeKind", other))
            assertFalse(other, e.kickoffVerified); assertTrue(other, e.startIsListing)
        }
        assertFalse(SportsFixtures.parsed(catalogJson()).kickoffVerified) // 4.6.5 backend: field absent
        // A contradiction (kickoff + uncertain) is treated as a listing.
        val both = SportsFixtures.parsed(catalogJson(uncertain = true).put("startTimeKind", "kickoff"))
        assertFalse(both.kickoffVerified); assertTrue(both.startIsListing)
    }

    /** Once the device feed confirms the game (R3), ESPN's start is shown normally: no listing label. */
    @Test fun confirmedListingGameShowsTheOfficialStart() {
        val e = SportsFixtures.parsed(catalogJson(uncertain = true))
        val m = NativeSportsMatch(
            "401803300", "nhl", ms("2026-12-13T23:00:00Z"), NativeMatchState.PRE, null,
            NativeCompetitor("New York Rangers", "Rangers", "NYR", null), NativeCompetitor("Columbus Blue Jackets", "Blue Jackets", "CBJ", null),
            updatedAtMs = 1L,
        )
        val confirmed = SportsStatusOverlay.overlay(listOf(e), listOf(m)).single()
        assertFalse(confirmed.startIsListing)
        assertNull(SportsEventPresentation.listingTimes(confirmed))
        assertEquals(ms("2026-12-13T23:00:00Z"), confirmed.startTimeMs)
        assertFalse(SportsEventPresentation.fromTvListings(confirmed))
    }

    private fun fmt(pattern: String, zone: TimeZone): (Long) -> String {
        val f = SimpleDateFormat(pattern, Locale.US).apply { timeZone = zone }
        return { f.format(Date(it)) }
    }

    private fun listing(range: LongRange, now: Long, zone: TimeZone = newYork) = SportsTimeLabels.listingLabel(
        range, now, zone, fmt("h:mm a", zone), fmt("EEE, MMM d", zone), "Today", "Tomorrow", "%1\$s %2\$s",
        "TV listing %1\$s", "TV listing %1\$s – %2\$s",
    )

    @Test fun listingLabelText() {
        val now = ms("2026-12-13T18:00:00Z") // 1 PM ET, Sun Dec 13
        val start = ms("2026-12-13T22:30:00Z")
        assertEquals("TV listing Today 5:30 PM", listing(start..start, now))
        assertEquals("TV listing Today 5:30 PM – 6:00 PM", listing(start..ms("2026-12-13T23:00:00Z"), now))
        // Listings on different local days: the latest listed time.
        assertEquals("TV listing Tomorrow 12:30 AM", listing(start..ms("2026-12-14T05:30:00Z"), now))
        // Same listing in Los Angeles.
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        assertEquals("TV listing Today 2:30 PM", listing(start..start, now, la))
    }
}
