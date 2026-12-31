package tv.own.owntv.core.skip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-A: TheIntroDB answers to playable parts (ported from upstream OwnTV_Core 283e783b), plus the settings choices. */
class SkipSegmentsTest {

    // Real TheIntroDB answer shapes, trimmed to what the parser reads.
    private val breakingBadS5E14 = """
        {"tvdb_id":81189,"type":"tv","season":5,"episode":14,
         "intro":[{"start_ms":290858,"end_ms":311363}],
         "recap":[{"start_ms":0,"end_ms":0}],
         "credits":[{"start_ms":291000,"end_ms":307000},{"start_ms":2786722,"end_ms":null}]}
    """.trimIndent()
    private val gotS1E1 = """
        {"tvdb_id":121361,"type":"tv","season":1,"episode":1,"group_duration_ms":3696273,
         "intro":[{"start_ms":435985,"end_ms":535607,"confidence":0.7,"submission_count":12}],
         "credits":[{"start_ms":3629912,"end_ms":null,"confidence":0.7,"submission_count":13}]}
    """.trimIndent()
    private val fightClub = """
        {"tvdb_id":247,"type":"movie","intro":[{"start_ms":null,"end_ms":119000}],
         "credits":[{"start_ms":8177000,"end_ms":8348000}]}
    """.trimIndent()

    @Test fun `missing ends become the start and the end of the file`() {
        val parts = SkipSegments.normalize(SkipSegments.parse(gotS1E1), 3_696_273)
        assertEquals(
            listOf(SkipSegment(SkipKind.INTRO, 435_985, 535_607), SkipSegment(SkipKind.CREDITS, 3_629_912, 3_696_273)),
            parts,
        )
        val film = SkipSegments.normalize(SkipSegments.parse(fightClub), 8_350_000)
        assertEquals(SkipSegment(SkipKind.INTRO, 0, 119_000), film.first())
    }

    @Test fun `a zero-length recap is dropped and opening credits fold into the intro`() {
        val parts = SkipSegments.normalize(SkipSegments.parse(breakingBadS5E14), 2_846_000)
        assertEquals(
            listOf(SkipSegment(SkipKind.INTRO, 290_858, 311_363), SkipSegment(SkipKind.CREDITS, 2_786_722, 2_846_000)),
            parts,
        )
    }

    @Test fun `parts shorter than three seconds are dropped and ends are clamped to the file`() {
        val raw = listOf(RawSkipSegment(SkipKind.PREVIEW, 10_000, 12_000), RawSkipSegment(SkipKind.PREVIEW, 2_950_000, 3_100_000))
        assertEquals(listOf(SkipSegment(SkipKind.PREVIEW, 2_950_000, 3_000_000)), SkipSegments.normalize(raw, 3_000_000))
    }

    // --- P2-A hardening, against answer shapes read from the live v4 API on 21 Dec 2026 (details=true) ---

    private val gotDetails = """
        {"tvdb_id":121361,"type":"tv","season":1,"episode":1,"group_duration_ms":3695000,
         "intro":[{"start_ms":445668,"end_ms":544640,"confidence":0.08753535332686721,"submission_count":28}],
         "credits":[{"start_ms":3630366,"end_ms":null,"confidence":0.5031611136944133,"submission_count":24}]}
    """.trimIndent()
    private val fightClubDetails = """
        {"tvdb_id":247,"type":"movie","group_duration_ms":8342000,
         "intro":[{"start_ms":null,"end_ms":119000,"confidence":0.6,"submission_count":1}],
         "credits":[{"start_ms":8146833,"end_ms":null,"confidence":0.9359999999999999,"submission_count":3}]}
    """.trimIndent()

    @Test fun `the whole answer is read - type, numbers, reference length and each part's support`() {
        val a = SkipSegments.parseAnswer(gotDetails)
        assertEquals("tv", a.type)
        assertEquals(1, a.season)
        assertEquals(1, a.episode)
        assertEquals(3_695_000L, a.referenceDurationMs)
        assertEquals(28, a.segments.first().submissions)
        assertEquals(0.0875, a.segments.first().confidence!!, 0.001)
        val film = SkipSegments.parseAnswer(fightClubDetails)
        assertEquals("movie", film.type)
        assertNull(film.season)
    }

    @Test fun `another cut of the same title gets no times at all`() {
        val a = SkipSegments.parseAnswer(fightClubDetails)
        // Extended / other cut: 9.5 million ms against the 8.342 million the times were measured on.
        assertTrue(SkipSegments.normalize(a, 9_500_000).isEmpty())
        // PAL speed-up (4 % shorter) is another cut too.
        assertTrue(SkipSegments.normalize(a, 8_342_000L * 96 / 100).isEmpty())
        // The same cut, a second or two apart, keeps them.
        assertEquals(2, SkipSegments.normalize(a, 8_343_500).size)
        assertTrue(SkipSegments.durationMatches(3_695_000, 3_696_273))
        assertTrue(SkipSegments.durationMatches(600_000, 619_000))
        assertFalse(SkipSegments.durationMatches(600_000, 621_000))
    }

    @Test fun `only well supported parts measured on this cut may be skipped automatically`() {
        val got = SkipSegments.normalize(SkipSegments.parseAnswer(gotDetails), 3_696_273)
        assertTrue("28 submissions", got.first { it.kind == SkipKind.INTRO }.trusted)
        val film = SkipSegments.normalize(SkipSegments.parseAnswer(fightClubDetails), 8_342_000)
        assertFalse("one submission at 0.6", film.first { it.kind == SkipKind.INTRO }.trusted)
        assertTrue("3 submissions", film.first { it.kind == SkipKind.CREDITS }.trusted)
        // No reference length in the answer: the button only.
        val noRef = SkipSegments.parseAnswer(gotDetails.replace("\"group_duration_ms\":3695000,", ""))
        assertNull(noRef.referenceDurationMs)
        assertTrue(SkipSegments.normalize(noRef, 3_696_273).none { it.trusted })
        // Longer than eight minutes: the button only, however well supported.
        val long = SkipAnswer(listOf(RawSkipSegment(SkipKind.RECAP, 0, 9 * 60_000L, submissions = 50)), referenceDurationMs = 3_600_000)
        assertFalse(SkipSegments.normalize(long, 3_600_000).single().trusted)
    }

    @Test fun `mistimed parts are dropped - a late intro, a giant recap, a long preview`() {
        val d = 3_000_000L
        val answer = SkipAnswer(
            listOf(
                RawSkipSegment(SkipKind.INTRO, 2_000_000, 2_060_000, submissions = 10),
                RawSkipSegment(SkipKind.RECAP, 0, 1_000_000, submissions = 10),
                RawSkipSegment(SkipKind.PREVIEW, 2_500_000, 2_900_000, submissions = 10),
                RawSkipSegment(SkipKind.CREDITS, 1_000_000, null, submissions = 10),
                RawSkipSegment(SkipKind.INTRO, 60_000, 120_000, submissions = 10),
            ),
            referenceDurationMs = d,
        )
        assertEquals(listOf(SkipSegment(SkipKind.INTRO, 60_000, 120_000, trusted = true)), SkipSegments.normalize(answer, d))
    }

    @Test fun `folding or merging an untrusted entry makes the whole part untrusted`() {
        val answer = SkipAnswer(
            listOf(
                RawSkipSegment(SkipKind.INTRO, 30_000, 90_000, submissions = 10),
                RawSkipSegment(SkipKind.INTRO, 80_000, 125_000, submissions = 1),
            ),
            referenceDurationMs = 3_000_000,
        )
        assertEquals(listOf(SkipSegment(SkipKind.INTRO, 30_000, 125_000, trusted = false)), SkipSegments.normalize(answer, 3_000_000))
    }

    @Test fun `overlapping entries of one kind become one part`() {
        val raw = listOf(
            RawSkipSegment(SkipKind.INTRO, 30_000, 90_000),
            RawSkipSegment(SkipKind.INTRO, 120_000, 150_000),
            RawSkipSegment(SkipKind.INTRO, 80_000, 125_000),
        )
        assertEquals(listOf(SkipSegment(SkipKind.INTRO, 30_000, 150_000)), SkipSegments.normalize(raw, 3_000_000))
    }

    @Test fun `credits are end credits only when they run to the end of the file`() {
        val duration = 3_000_000L
        val middle = SkipSegment(SkipKind.CREDITS, 2_700_000, 2_900_000)
        val ending = SkipSegment(SkipKind.CREDITS, 2_920_000, 2_995_000)
        assertNull(SkipSegments.endCredits(listOf(middle), duration))
        assertEquals(ending, SkipSegments.endCredits(listOf(middle, ending), duration))
    }

    @Test fun `an unknown length or a body that is not JSON gives nothing to act on`() {
        assertTrue(SkipSegments.normalize(SkipSegments.parse(gotS1E1), 0).isEmpty())
        assertTrue(SkipSegments.parse("<html>busy</html>").isEmpty())
        assertTrue(SkipSegments.parse("""{"intro":"nope","credits":[1,2]}""").isEmpty())
    }

    @Test fun `settings - unknown names fall back to the defaults and the chips cycle`() {
        assertEquals(SkipMode.BUTTON, SkipMode.fromName(null))
        assertEquals(SkipMode.BUTTON, SkipMode.fromName("SOMETHING"))
        assertEquals(SkipMode.AUTO, SkipMode.fromName("AUTO"))
        assertEquals(listOf(SkipMode.BUTTON, SkipMode.AUTO, SkipMode.OFF), SkipMode.entries.map { it.next() })
        assertEquals(SkipButtonShow.START, SkipButtonShow.fromName("x"))
        assertEquals(SkipButtonShow.START_30, SkipButtonShow.START.next())
        assertEquals(SkipButtonShow.START, SkipButtonShow.WHOLE.next())
    }

    @Test fun `settings - the button window and all off`() {
        assertTrue(SkipButtonShow.START.showsAt(9_999))
        assertFalse(SkipButtonShow.START.showsAt(10_000))
        assertTrue(SkipButtonShow.START_30.showsAt(29_000))
        assertTrue(SkipButtonShow.WHOLE.showsAt(3_600_000))
        assertFalse(SkipChoices().allOff)
        assertTrue(SkipChoices(SkipMode.OFF, SkipMode.OFF, SkipMode.OFF, SkipMode.OFF).allOff)
        assertFalse(SkipChoices(SkipMode.OFF, SkipMode.OFF, SkipMode.AUTO, SkipMode.OFF).allOff)
        assertEquals(SkipMode.AUTO, SkipChoices(credits = SkipMode.AUTO).modeOf(SkipKind.CREDITS))
    }
}
