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
    fun spanishAndFrenchSubscriptionQuestionsAreRecognisedToo() {
        val cases = mapOf(
            "¿Cuándo vence mi suscripción?" to SubscriptionTopic.EXPIRY,
            "¿Cuántos días me quedan?" to SubscriptionTopic.DAYS_LEFT,
            "¿Cómo renuevo mi cuenta?" to SubscriptionTopic.RENEW,
            "¿Cuántas pantallas puedo usar?" to SubscriptionTopic.CONNECTIONS,
            "¿Cuántos dispositivos puedo usar con mi cuenta?" to SubscriptionTopic.CONNECTIONS,
            "Quiero agregar otra pantalla a mi plan" to SubscriptionTopic.UPGRADE,
            "¿A quién contacto para soporte?" to SubscriptionTopic.CONTACT,
            "¿Quién me puede ayudar con mi cuenta?" to SubscriptionTopic.CONTACT,
            "Quand expire mon abonnement ?" to SubscriptionTopic.EXPIRY,
            "Combien de jours me reste-t-il ?" to SubscriptionTopic.DAYS_LEFT,
            "Comment renouveler mon abonnement ?" to SubscriptionTopic.RENEW,
            "Combien d’écrans puis-je utiliser ?" to SubscriptionTopic.CONNECTIONS,
            "Je veux ajouter un écran à mon forfait" to SubscriptionTopic.UPGRADE,
            "Qui dois-je contacter pour le support ?" to SubscriptionTopic.CONTACT,
            "Qui peut m’aider avec mon compte ?" to SubscriptionTopic.CONTACT,
        )
        for ((q, topic) in cases) assertEquals(q, topic, AskAiLocalRouter.subscriptionTopic(q))
        // problems and entertainment still go to the assistant
        for (q in listOf(
            "No puedo iniciar sesión, ¿quién me puede ayudar?", "Mi canal se congela, ¿a quién contacto?", "una película de terror",
            "Je n’arrive pas à me connecter, qui peut m’aider ?", "un film d’action pour ce soir", "Mot de passe oublié, qui dois-je contacter ?",
        )) {
            assertNull(q, AskAiLocalRouter.subscriptionTopic(q))
        }
    }

    @Test
    fun otherQuestionsStillGoToTheAssistant() {
        // review finding 6: titles and catalogue help are not account questions
        for (q in listOf("I want to watch Upgrade", "who can help me find a movie", "movies about customer service", "upgrade movie 2018", "quiero ver una pelicula, ¿quién me puede ayudar?")) {
            assertNull(q, AskAiLocalRouter.subscriptionTopic(q))
        }
        // ...but screen-limit questions that mention watching are still answered on the device (no paid request)
        for (q in listOf("how many devices can I watch on", "¿cuántas pantallas puedo ver?", "combien d’écrans pour regarder sur mon compte")) {
            assertEquals(q, SubscriptionTopic.CONNECTIONS, AskAiLocalRouter.subscriptionTopic(q))
        }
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
