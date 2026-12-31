package tv.own.owntv.features.askai

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SimulatedAskAiEngineTest {
    private fun interpret(q: String, kids: Boolean = false) =
        SimulatedAskAiEngine.interpretText(SimulatedAskAiEngine.normalize(q), kids)

    @Test
    fun theDesignQuestionProposesWellKnownActionTitles() {
        val i = interpret("Find me an action movie with a great story.")
        assertTrue(i is AskAiIntent.Discover)
        i as AskAiIntent.Discover
        assertEquals(listOf("Action"), i.genres)
        assertEquals(setOf(AskAiMediaType.MOVIE), i.mediaTypes)
        assertEquals("The Dark Knight", i.suggestedTitles.first().title)
    }

    @Test
    fun eachPlannedCapabilityIsRecognised() {
        assertEquals(AskAiIntent.RecentlyAdded(RecentWindow.WEEK, emptySet()), interpret("What's new this week?"))
        assertEquals(AskAiIntent.RecentlyAdded(RecentWindow.TODAY, setOf(AskAiMediaType.MOVIE)), interpret("new movies added today"))
        assertEquals(AskAiIntent.RecentlyAdded(RecentWindow.MONTH, setOf(AskAiMediaType.SERIES)), interpret("latest series this month"))
        assertEquals(AskAiIntent.Subscription(SubscriptionTopic.EXPIRY), interpret("When does my subscription expire?"))
        assertEquals(AskAiIntent.Subscription(SubscriptionTopic.DAYS_LEFT), interpret("how many days left on my subscription"))
        assertEquals(AskAiIntent.Subscription(SubscriptionTopic.RENEW), interpret("How do I renew?"))
        assertEquals(AskAiIntent.Support(SupportArea.BUFFERING), interpret("my channels keep buffering"))
        assertEquals(AskAiIntent.Support(SupportArea.AUDIO), interpret("there is no sound"))
        assertEquals(AskAiIntent.Support(SupportArea.APP_UPDATE), interpret("how do I update the app"))
        assertTrue(interpret("Lakers game tonight") is AskAiIntent.Sports)
        assertEquals(AskAiIntent.LiveNow(null), interpret("what's on now"))
        assertEquals(AskAiIntent.TitleLookup("espn", emptySet()), interpret("Play ESPN"))
        assertEquals(AskAiIntent.Unsupported(UnsupportedReason.OFF_TOPIC), interpret("what's the weather tomorrow"))
    }

    @Test
    fun aKidsProfileOnlyGetsFamilyProposals() {
        val i = interpret("something scary", kids = true) as AskAiIntent.Discover
        assertEquals(listOf("Family"), i.genres)
        assertTrue(i.suggestedTitles.none { it.title == "The Conjuring" })
    }

    @Test
    fun moreLikeThisUsesTheSeedsList() {
        val i = interpret("more like John Wick") as AskAiIntent.Discover
        assertEquals(listOf("Action"), i.genres)
    }

    @Test
    fun simulatedFailuresMapToTheServiceErrors() = runTest {
        val engine = SimulatedAskAiEngine(interpretDelayMs = 0, rankDelayMs = 0)
        val expected = mapOf(
            "simulate busy" to AskAiProblem.BUSY, "simulate limit" to AskAiProblem.DAILY_LIMIT,
            "simulate timeout" to AskAiProblem.TIMEOUT, "simulate error" to AskAiProblem.FAILED,
            "simulate unavailable" to AskAiProblem.SERVICE_UNAVAILABLE, "simulate offline" to AskAiProblem.OFFLINE,
        )
        for ((q, problem) in expected) {
            try {
                engine.interpret(q, kidsProfile = false)
                fail("$q should fail")
            } catch (e: AskAiEngineException) {
                assertEquals(problem, e.problem)
            }
        }
        assertEquals(false, runCatching { engine.interpret("simulate limit", false) }.exceptionOrNull().let { (it as AskAiEngineException).retryable })
    }

    @Test
    fun rankReturnsAtMostSixRefsAndOnlyRefsItWasSent() = runTest {
        val engine = SimulatedAskAiEngine(interpretDelayMs = 0, rankDelayMs = 0)
        val candidates = AskAiCandidates((1..10).map { movie("Title $it", id = it.toLong()) })
        val r = engine.rank(AskAiIntent.Discover(emptyList()), candidates, kidsProfile = false)
        assertEquals(6, r.picks.size)
        assertTrue(r.picks.all { it.ref in candidates.byRef.keys })
    }
}
