package tv.own.owntv.features.askai

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The session with on-device picks: one assistant call, follow-ups without any, and memory per profile. */
class AskAiPersonalPicksTest {
    private val now = 1_800_000_000_000L
    private val p1 = AskAiScope(1, isKids = false, hasMovies = true, hasSeries = true, hasLive = true)
    private val p2 = AskAiScope(2, isKids = false, hasMovies = true, hasSeries = true, hasLive = true)

    /** A catalog of comedies (2000-2025) whose memory is kept per profile, as the device's store keeps it. */
    private class PersonalCatalog(private val base: FakeCatalog, val store: AskAiProfileStore = InMemoryAskAiProfileStore()) : AskAiCatalog by base {
        var profile = 1L
        private val ref get() = AskAiProfileRef(profile, 0)
        // Distinct names (no shared franchise prefix), years spread over 2000-2025.
        val comedies = WORDS.split(' ').mapIndexed { i, w -> movie("$w Laughs", id = 1000L + i, year = 2000 + (i * 7) % 26) }

        override suspend fun recommendationPool(wish: AskAiWish, suggested: List<AskAiCard>, nowMs: Long, seed: Long): AskAiPool =
            AskAiPool(
                suggested.mapIndexed { i, c -> AskAiCandidate(c, c.pickSignature, setOf("comedy"), null, AskAiPickSource.SUGGESTED, i) } +
                    comedies.map { AskAiCandidate(it, it.pickSignature, setOf("comedy"), null, AskAiPickSource.GENRE_SAMPLE) },
                AskAiTaste(), store.learned(ref), store.settings(ref).personalized,
            )

        override suspend fun rememberShown(cards: List<AskAiCard>, nowMs: Long) =
            store.updateLearned(ref) { l -> l.copy(shown = cards.map { AskAiShownPick(it.pickSignature, nowMs) } + l.shown) }

        override suspend fun feedback(card: AskAiCard, kind: AskAiFeedback) =
            store.updateLearned(ref) { l -> if (kind == AskAiFeedback.SEEN) l.copy(seen = l.seen + card.pickSignature) else l.copy(disliked = l.disliked + card.pickSignature) }
    }

    private companion object {
        const val WORDS = "Apple Banjo Cactus Dolphin Ember Falcon Garnet Harbor Igloo Jasper Kettle Lantern Meadow Nectar Orchid Pepper " +
            "Quartz Ribbon Saddle Thistle Umber Velvet Walnut Yonder Zephyr Anchor Bramble Cobalt Drizzle Fennel Gossamer Hazel " +
            "Indigo Juniper Kestrel Lilac Marble Nimbus Opal Puddle"
    }

    private val famous = listOf("Superbad", "Step Brothers", "Anchorman", "Bridesmaids", "The Hangover", "Game Night")
    private fun setup(): Triple<FakeEngine, PersonalCatalog, AskAiSession> {
        val engine = FakeEngine(intent = AskAiIntent.Discover(famous.map { SuggestedTitle(it) }, genres = listOf("comedy")))
        val catalog = PersonalCatalog(FakeCatalog(library = famous.mapIndexed { i, t -> movie(t, id = i + 1L, year = 2005 + i) }))
        return Triple(engine, catalog, AskAiSession(engine, catalog, FakeSubscription(), now = { now }))
    }

    @Test
    fun picksAreMadeOnTheDevice_withNoSecondAssistantCall() = runTest {
        val (engine, _, session) = setup()
        val a = session.ask("find me something funny to watch tonight", p1, online = true)
        assertTrue(a is AskAiAnswer.Picks)
        assertEquals(6, a.cards.size)
        assertTrue(a.cards.all { it.why != null })
        assertEquals(1, engine.interpreted.size)
        assertTrue("no rank call", engine.ranked.isEmpty())
    }

    @Test
    fun askingAgainOnAnotherVisitGivesOtherTitles_untilTheyHaveRested() = runTest {
        val (_, catalog, session) = setup()
        val first = session.ask("something funny", p1, online = true).cards.map { it.title }
        session.forgetConversation() // a later visit
        val second = session.ask("something funny", p1, online = true).cards.map { it.title }
        assertTrue("repeated: ${first.intersect(second.toSet())}", first.intersect(second.toSet()).isEmpty())
        assertEquals(12, catalog.store.learned(AskAiProfileRef(1, 0)).shown.size)
    }

    @Test
    fun followUpsAreAnsweredOnTheDevice() = runTest {
        val (engine, _, session) = setup()
        val first = session.ask("something funny", p1, online = true)
        val newer = session.ask("Something newer", p1, online = true)
        assertTrue(newer is AskAiAnswer.Picks)
        val middle = first.cards.mapNotNull { it.year }.sorted()[first.cards.size / 2]
        assertTrue(newer.cards.all { (it.year ?: 0) > middle })
        val more = session.ask("show me more", p1, online = true)
        val shown = (first.cards + newer.cards).map { it.key }.toSet()
        assertTrue(more.cards.none { it.key in shown })
        assertEquals("one assistant call for three answers", 1, engine.interpreted.size)
    }

    @Test
    fun alreadySeenIsRemembered_andNeverOfferedAgain() = runTest {
        val (_, catalog, session) = setup()
        val first = session.ask("something funny", p1, online = true).cards
        session.ask("I've already seen that", p1, online = true)
        assertTrue(first.first().pickSignature in catalog.store.learned(AskAiProfileRef(1, 0)).seen)
    }

    @Test
    fun eachProfileHasItsOwnMemory() = runTest {
        val (_, catalog, session) = setup()
        val one = session.ask("something funny", p1, online = true).cards
        catalog.profile = 2
        session.forgetConversation()
        val two = session.ask("something funny", p2, online = true).cards
        // Profile 2 was never shown anything, so the best-known titles are still offered to it.
        assertTrue(two.map { it.title }.intersect(one.map { it.title }.toSet()).isNotEmpty())
        assertTrue(catalog.store.learned(AskAiProfileRef(2, 0)).shown.map { it.signature }.toSet() == two.map { it.pickSignature }.toSet())
        // A follow-up never crosses profiles: for profile 1 it is a new question for the assistant.
        val (engine2, catalog2, session2) = setup()
        session2.ask("something funny", p2, online = true)
        catalog2.profile = 1
        session2.ask("show me more", p1, online = true)
        assertEquals(2, engine2.interpreted.size)
    }

    @Test
    fun withoutOnDevicePicksTheAssistantRanksAsBefore() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.Discover(famous.map { SuggestedTitle(it) }))
        val session = AskAiSession(engine, FakeCatalog(library = famous.mapIndexed { i, t -> movie(t, id = i + 1L) }), FakeSubscription(), now = { now })
        session.ask("something funny", p1, online = true)
        assertEquals(1, engine.ranked.size)
    }
}
