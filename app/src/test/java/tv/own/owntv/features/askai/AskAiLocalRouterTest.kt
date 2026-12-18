package tv.own.owntv.features.askai

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskAiLocalRouterTest {
    @Test
    fun subscriptionQuestionsAreRecognisedOnTheDevice() {
        val cases = mapOf(
            "When does my subscription expire?" to SubscriptionTopic.EXPIRY,
            "when will my account end" to SubscriptionTopic.EXPIRY,
            "what is my subscription expiry date" to SubscriptionTopic.EXPIRY,
            "How many days are left on my subscription" to SubscriptionTopic.DAYS_LEFT,
            "how many days do I have left" to SubscriptionTopic.DAYS_LEFT,
            "how do I renew my subscription" to SubscriptionTopic.RENEW,
            "How many screens can I use on my account?" to SubscriptionTopic.CONNECTIONS,
        )
        for ((q, topic) in cases) assertEquals(q, topic, AskAiLocalRouter.subscriptionTopic(q))
    }

    @Test
    fun otherQuestionsStillGoToTheAssistant() {
        for (q in listOf("something funny for tonight", "Expiry Date (movie)", "the renewal", "play ESPN", "how many days of summer", "my")) {
            assertNull(q, AskAiLocalRouter.subscriptionTopic(q))
        }
    }

    @Test
    fun theSessionAnswersThemWithoutAnyAssistantCall() = runTest {
        val engine = FakeEngine()
        val sub = FakeSubscription()
        val scope = AskAiScope(1, isKids = false, hasMovies = true, hasSeries = true, hasLive = true)
        val a = AskAiSession(engine, FakeCatalog(library = emptyList()), sub, now = { 0L }).ask("when does my subscription expire", scope, online = true)
        assertTrue(a is AskAiAnswer.Subscription)
        assertEquals(SubscriptionTopic.EXPIRY, (a as AskAiAnswer.Subscription).topic)
        assertTrue("no AI question used", engine.interpreted.isEmpty())
    }
}
