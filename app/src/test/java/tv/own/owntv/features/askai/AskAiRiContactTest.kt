package tv.own.owntv.features.askai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Reseller Intelligence stage 5 on the device: the owner's six customer questions, the authorized contact card from the
 * service (never invented, never remembered), the neutral message, and a playlist change starting over.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AskAiRiContactTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = AskAiScope(1, isKids = false, hasMovies = true, hasSeries = true, hasLive = true)
    private val alpha = SupportContact(label = "Alpha Streams", whatsapp = "+1 555 020 0003", renewal = "Message Alpha Streams on WhatsApp to renew.")
    private val verified = SubscriptionStatus.Verified("Alpha", expiryMs = 1_790_000_000_000L, maxConnections = 2, checkedAtMs = 1L)

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun theOwnersSixQuestionsAreRoutedOnTheDeviceOrToSupportHelp() {
        val cases = mapOf(
            "Who do I contact for support?" to SubscriptionTopic.CONTACT,
            "How do I renew my subscription?" to SubscriptionTopic.RENEW,
            "When does my subscription expire?" to SubscriptionTopic.EXPIRY,
            "How many devices can I use?" to SubscriptionTopic.CONNECTIONS,
            "How do I upgrade my subscription?" to SubscriptionTopic.UPGRADE,
            "who can help me with my account" to SubscriptionTopic.CONTACT,
            "can I add another device to my plan" to SubscriptionTopic.UPGRADE,
            "what's the customer service number" to SubscriptionTopic.CONTACT,
        )
        for ((q, topic) in cases) assertEquals(q, topic, AskAiLocalRouter.subscriptionTopic(q))
        // A described problem goes to the assistant: help steps first, with the verified contact when needed.
        for (q in listOf("I'm having trouble logging in. Who can help me?", "my stream keeps buffering, who do I contact", "I can't upgrade the app")) {
            assertNull(q, AskAiLocalRouter.subscriptionTopic(q))
        }
        assertTrue(SubscriptionTopic.RENEW.needsContact && SubscriptionTopic.UPGRADE.needsContact && SubscriptionTopic.CONTACT.needsContact)
        assertTrue(!SubscriptionTopic.EXPIRY.needsContact && !SubscriptionTopic.CONNECTIONS.needsContact && !SubscriptionTopic.DAYS_LEFT.needsContact)
    }

    @Test
    fun contactRenewAndUpgradeShowTheVerifiedContactWithoutAnyAssistantQuestion() = runTest {
        val engine = FakeEngine(contactReply = AskAiContactReply(alpha))
        val sub = FakeSubscription(verified)
        val session = AskAiSession(engine, FakeCatalog(library = emptyList()), sub, now = { 0L })
        val renew = session.ask("How do I renew my subscription?", scope, online = true) as AskAiAnswer.ContactInfo
        assertEquals(alpha, renew.contact)
        assertEquals("a renewal answer also shows the provider-checked subscription", verified, renew.status)
        val upgrade = session.ask("How do I upgrade my subscription?", scope, online = true) as AskAiAnswer.ContactInfo
        assertEquals(SubscriptionTopic.UPGRADE, upgrade.topic)
        assertNull(upgrade.status)
        val who = session.ask("Who do I contact for support?", scope, online = true) as AskAiAnswer.ContactInfo
        assertEquals(alpha, who.contact)
        assertEquals(listOf(SubscriptionTopic.RENEW, SubscriptionTopic.UPGRADE, SubscriptionTopic.CONTACT), engine.contacted)
        assertTrue("no AI question used", engine.interpreted.isEmpty())
    }

    @Test
    fun expiryAndDevicesComeFromTheProviderAndNeverAskForAContact() = runTest {
        val engine = FakeEngine(contactReply = AskAiContactReply(alpha))
        val session = AskAiSession(engine, FakeCatalog(library = emptyList()), FakeSubscription(verified), now = { 0L })
        val expiry = session.ask("When does my subscription expire?", scope, online = true) as AskAiAnswer.Subscription
        assertEquals(verified, expiry.status)
        val devices = session.ask("How many devices can I use?", scope, online = true) as AskAiAnswer.Subscription
        assertEquals(2, (devices.status as SubscriptionStatus.Verified).maxConnections)
        assertTrue("no contact look-up, no panel request", engine.contacted.isEmpty())
        assertTrue(engine.interpreted.isEmpty())
    }

    @Test
    fun anUnverifiedOrFailedLookUpIsTheNeutralMessageNeverAGuess() = runTest {
        val engine = FakeEngine(contactReply = AskAiContactReply(null))
        val session = AskAiSession(engine, FakeCatalog(library = emptyList()), FakeSubscription(verified), now = { 0L })
        assertNull((session.ask("Who do I contact for support?", scope, online = true) as AskAiAnswer.ContactInfo).contact)
        engine.contactFailure = AskAiEngineException(AskAiProblem.BUSY, retryable = true)
        val failed = session.ask("How do I renew my subscription?", scope, online = true) as AskAiAnswer.ContactInfo
        assertNull(failed.contact)
        assertEquals(verified, failed.status)
        engine.contactFailure = java.io.IOException("offline")
        assertNull((session.ask("How do I upgrade my subscription?", scope, online = true) as AskAiAnswer.ContactInfo).contact)
    }

    @Test
    fun aRenewalTheAssistantRecognisedAlsoGetsTheContactCard() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.Subscription(SubscriptionTopic.RENEW), contactReply = AskAiContactReply(alpha))
        val session = AskAiSession(engine, FakeCatalog(library = emptyList()), FakeSubscription(verified), now = { 0L })
        val a = session.ask("necesito pagar otro mes", scope, online = true) as AskAiAnswer.ContactInfo
        assertEquals(alpha, a.contact)
    }

    @Test
    fun supportAnswersKeepTheVerifiedContactAndTheNeutralFlag() = runTest {
        val engine = FakeEngine(
            intent = AskAiIntent.Support(SupportArea.LOGIN),
            supportReply = AskAiSupportReply("1. Check your username.", null, neutralContact = true),
        )
        val session = AskAiSession(engine, FakeCatalog(library = emptyList()), FakeSubscription(verified), now = { 0L })
        val a = session.ask("I'm having trouble logging in. Who can help me?", scope, online = true) as AskAiAnswer.Support
        assertEquals("1. Check your username.", a.steps)
        assertNull(a.contact)
        assertTrue(a.neutralContact)
        engine.supportReply = AskAiSupportReply(null, alpha)
        val b = session.ask("I'm having trouble logging in. Who can help me?", scope, online = true) as AskAiAnswer.Support
        assertEquals(alpha, b.contact)
    }

    @Test
    fun aPlaylistChangeStartsTheConversationOver() = runTest(dispatcher) {
        val engine = FakeEngine(contactReply = AskAiContactReply(alpha))
        val catalog = FakeCatalog(library = emptyList())
        val source = MutableStateFlow(7L)
        val vm = AskAiViewModel(AskAiSession(engine, catalog, FakeSubscription(verified)), catalog, { true }, MutableStateFlow(1L), activeSource = source)
        advanceUntilIdle()
        vm.ask("Who do I contact for support?"); advanceUntilIdle()
        assertTrue(vm.state.value.conversation.isNotEmpty())
        source.value = 8L; advanceUntilIdle()
        assertEquals("nothing of the previous subscription stays on screen", AskAiUiState(answerSeq = 1), vm.state.value)
        assertEquals("the service session of the previous subscription is dropped too", 1, engine.forgotSubscription)
    }

    @Test
    fun aProfileChangeDropsTheServiceSessionToo() = runTest(dispatcher) {
        val engine = FakeEngine(contactReply = AskAiContactReply(alpha))
        val catalog = FakeCatalog(library = emptyList())
        val profile = MutableStateFlow(1L)
        val vm = AskAiViewModel(AskAiSession(engine, catalog, FakeSubscription(verified)), catalog, { true }, profile, activeSource = MutableStateFlow(7L))
        advanceUntilIdle()
        vm.ask("Who do I contact for support?"); advanceUntilIdle()
        assertTrue(vm.state.value.conversation.isNotEmpty())
        profile.value = 2L; advanceUntilIdle()
        assertTrue("nothing of the previous profile's conversation stays on screen", vm.state.value.conversation.isEmpty())
        assertEquals("the next profile starts a new service session", 1, engine.forgotSubscription)
    }

    @Test
    fun howManyDevicesLeadsWithTheScreenLimitNotTheEndDate() {
        assertEquals(SubscriptionHeadline.Screens(2), SubscriptionHeadline.of(SubscriptionTopic.CONNECTIONS, verified))
        assertEquals(SubscriptionHeadline.EndDate, SubscriptionHeadline.of(SubscriptionTopic.EXPIRY, verified))
        assertEquals(SubscriptionHeadline.EndDate, SubscriptionHeadline.of(SubscriptionTopic.DAYS_LEFT, verified))
        assertEquals(SubscriptionHeadline.ScreensUnknown, SubscriptionHeadline.of(SubscriptionTopic.CONNECTIONS, verified.copy(maxConnections = 0)))
        val stale = SubscriptionStatus.NotRefreshed("Alpha", 1L, null, SubscriptionStatus.NotRefreshed.Reason.OFFLINE)
        assertEquals("an unconfirmed limit is never stated", SubscriptionHeadline.ScreensUnknown, SubscriptionHeadline.of(SubscriptionTopic.CONNECTIONS, stale))
        assertEquals(SubscriptionHeadline.EndDate, SubscriptionHeadline.of(SubscriptionTopic.CONNECTIONS, SubscriptionStatus.NoPlaylist))
    }
}
