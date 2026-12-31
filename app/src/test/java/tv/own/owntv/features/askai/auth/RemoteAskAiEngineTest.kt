package tv.own.owntv.features.askai.auth

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tv.own.owntv.features.askai.AskAiCandidates
import tv.own.owntv.features.askai.AskAiCard
import tv.own.owntv.features.askai.AskAiDeviceFacts
import tv.own.owntv.features.askai.AskAiEngineException
import tv.own.owntv.features.askai.AskAiIntent
import tv.own.owntv.features.askai.AskAiMediaType
import tv.own.owntv.features.askai.AskAiProblem
import tv.own.owntv.features.askai.AskAiSupportReply
import tv.own.owntv.features.askai.RecentWindow
import tv.own.owntv.features.askai.SubscriptionTopic
import tv.own.owntv.features.askai.SuggestedTitle
import tv.own.owntv.features.askai.SupportArea
import tv.own.owntv.features.askai.SupportContact
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class RemoteAskAiEngineTest {
    private class Key : AskAiSessionKey {
        private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        override val chain: List<ByteArray> = emptyList()
        override val publicKeySpki: ByteArray = pair.public.encoded
        override fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(data); sign() }
    }

    private val bodies = mutableMapOf<String, MutableList<JSONObject>>()
    private var interpretReply: (JSONObject) -> AskAiHttpResponse = { AskAiHttpResponse(200, "{}") }
    private var rankReply: (JSONObject) -> AskAiHttpResponse = { AskAiHttpResponse(200, "{}") }
    private var supportReply: (JSONObject) -> AskAiHttpResponse = { AskAiHttpResponse(200, "{}") }
    private var grantReply: () -> AskAiHttpResponse = { AskAiHttpResponse(200, "{}") }
    private var contactReply: (JSONObject) -> AskAiHttpResponse = { AskAiHttpResponse(200, "{}") }
    private var now = 1_000_000L

    private val transport = AskAiTransport { _, path, body, _ ->
        val o = body?.let { JSONObject(String(it)) } ?: JSONObject()
        bodies.getOrPut(path) { mutableListOf() } += o
        when (path) {
            AskAiAuthClient.PATH_CHALLENGE -> AskAiHttpResponse(200, JSONObject().put("challenge", Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))).toString())
            AskAiAuthClient.PATH_SESSION -> AskAiHttpResponse(200, """{"token":"t","sessionId":"s","tier":"verified","expiresAt":"2099-01-01T00:00:00Z"}""")
            RemoteAskAiEngine.PATH_INTERPRET -> interpretReply(o)
            RemoteAskAiEngine.PATH_RANK -> rankReply(o)
            RemoteAskAiEngine.PATH_SUPPORT -> supportReply(o)
            RemoteAskAiEngine.PATH_GRANT -> grantReply()
            RemoteAskAiEngine.PATH_CONTACT -> contactReply(o)
            else -> AskAiHttpResponse(404, "{}")
        }
    }

    private val claim = SubscriptionClaim(SubscriptionClaim.Kind.XTREAM, SubscriptionClaim.State.ACTIVE, null, System.currentTimeMillis(), 1, "a".repeat(64), null)
    private val engine = RemoteAskAiEngine(
        AskAiAuthClient(transport, { Key() }, { AskAiIdentity("goat", "tv.own.owntv", "installid0123456789") }, { claim }),
        locale = { "en-US" },
        clock = { now },
    )

    private fun ok(o: JSONObject) = AskAiHttpResponse(200, o.toString())

    @Test
    fun riContactLookUpSendsTheTopicAndAFreshSubscription_andReadsTheRenewalInstructions() = runTest {
        contactReply = {
            ok(JSONObject().put("requestId", it.getString("requestId")).put("topic", it.getString("topic")).put(
                "contact", JSONObject().put("label", "Alpha Streams").put("whatsapp", "+1 555 020 0003").put("renewal", "Message us on WhatsApp to renew."),
            ).put("contactText", "For help with your subscription or renewal, contact Alpha Streams."))
        }
        val r = engine.supportContact(SubscriptionTopic.RENEW)
        assertEquals(SupportContact(label = "Alpha Streams", whatsapp = "+1 555 020 0003", renewal = "Message us on WhatsApp to renew."), r.contact)
        val sent = bodies.getValue(RemoteAskAiEngine.PATH_CONTACT).single()
        assertEquals("renew", sent.getString("topic"))
        assertEquals("a".repeat(64), sent.getJSONObject("subscription").getString("subscriberRef"))
        assertEquals(SubscriptionTopic.UPGRADE.let { engine.supportContact(it); bodies.getValue(RemoteAskAiEngine.PATH_CONTACT).last().getString("topic") }, "upgrade")
        assertEquals(SubscriptionTopic.CONTACT.let { engine.supportContact(it); bodies.getValue(RemoteAskAiEngine.PATH_CONTACT).last().getString("topic") }, "contact")
        assertTrue("no AI call for a contact look-up", bodies[RemoteAskAiEngine.PATH_INTERPRET].isNullOrEmpty())
    }

    @Test
    fun riAnyFailedOrNeutralLookUpIsNoContact() = runTest {
        contactReply = { AskAiHttpResponse(429, """{"error":{"code":"RATE_LIMITED","retryAfterSec":60}}""") }
        assertEquals(null, engine.supportContact(SubscriptionTopic.CONTACT).contact)
        contactReply = { AskAiHttpResponse(200, """{"contact":null,"contactText":"For help with your subscription or renewal, please contact the provider you purchased your subscription from."}""") }
        assertEquals(null, engine.supportContact(SubscriptionTopic.CONTACT).contact)
        contactReply = { AskAiHttpResponse(200, "not json") }
        assertEquals(null, engine.supportContact(SubscriptionTopic.CONTACT).contact)
    }

    @Test
    fun riSupportQuestionsCarryAFreshSubscription_andANeutralAnswerIsFlagged() = runTest {
        supportReply = { ok(JSONObject().put("answer", "1. Check your username.").put("escalate", false).put("contact", JSONObject.NULL)
            .put("contactText", "For help with your subscription or renewal, please contact the provider you purchased your subscription from.")) }
        val r = engine.support("I can't log in, who can help", SupportArea.LOGIN, AskAiDeviceFacts(appVersion = "4.6.7", androidSdk = 24))
        assertEquals("1. Check your username.", r.steps)
        assertEquals(null, r.contact)
        assertTrue(r.neutralContact)
        assertEquals("a".repeat(64), bodies.getValue(RemoteAskAiEngine.PATH_SUPPORT).first().getJSONObject("subscription").getString("subscriberRef"))
        assertTrue("an older service does not say: technical", r.technicalContact)
        for ((topic, technical) in listOf("technical" to true, "subscription" to false)) {
            supportReply = { ok(JSONObject().put("answer", "1. Restart.").put("escalate", false).put("contact", JSONObject.NULL).put("contactText", "x").put("contactTopic", topic)) }
            assertEquals(topic, technical, engine.support("x", SupportArea.OTHER, AskAiDeviceFacts("", 0)).technicalContact)
        }
        supportReply = { ok(JSONObject().put("answer", "Fixed.").put("escalate", false).put("contact", JSONObject.NULL).put("contactText", JSONObject.NULL)) }
        assertFalse("no contact needed is not the neutral message", engine.support("x", SupportArea.FREEZING, AskAiDeviceFacts("", 0)).neutralContact)
    }

    @Test
    fun riAContactOnAnInterpretAnswerIsNeverReused_theLookUpAlwaysAsksAgainWithAFreshCheck() = runTest {
        interpretReply = {
            ok(JSONObject().put("requestId", it.getString("requestId")).put("available", true)
                .put("intent", JSONObject().put("kind", "subscription").put("topic", "renew"))
                .put("supportContact", JSONObject().put("contact", JSONObject().put("label", "Old Seller").put("telegram", "@old_seller")).put("text", "x")))
        }
        contactReply = { ok(JSONObject().put("contact", JSONObject().put("label", "Bravo TV").put("telegram", "@bravo_tv"))) }
        assertEquals(AskAiIntent.Subscription(SubscriptionTopic.RENEW), engine.interpret("pagar otro mes", kidsProfile = false))
        assertEquals(SupportContact(label = "Bravo TV", telegram = "@bravo_tv"), engine.supportContact(SubscriptionTopic.RENEW).contact)
        assertTrue(bodies.getValue(RemoteAskAiEngine.PATH_CONTACT).single().has("subscription"))
    }

    @Test
    fun riAPlaylistChangeEndsTheSession() = runTest {
        engine.supportContact(SubscriptionTopic.CONTACT)
        engine.forgetSubscription()
        engine.supportContact(SubscriptionTopic.CONTACT)
        assertEquals("a new session for the new playlist", 2, bodies.getValue(AskAiAuthClient.PATH_SESSION).size)
    }

    @Test
    fun aFullLengthSpokenReplyFitsWhatTheTransportReads_textRepliesStaySmall() {
        // Seen on the onn: the 64 KB cap cut every premium reply off, so all fell back to the standard voice.
        val twelveSecondsWav = 44 + 12 * 24_000 * 2
        val base64 = (twelveSecondsWav + 2) / 3 * 4
        assertTrue(OkHttpAskAiTransport.maxBodyBytes(RemoteAskAiEngine.PATH_SPEAK) > base64 + 1_000)
        assertEquals(64L * 1024, OkHttpAskAiTransport.maxBodyBytes(RemoteAskAiEngine.PATH_INTERPRET))
        assertEquals(64L * 1024, OkHttpAskAiTransport.maxBodyBytes(RemoteAskAiEngine.PATH_GRANT + "?x=1"))
    }

    @Test
    fun localCommandsKeepTheLastGrantWhenARefreshFailsForAPassingReason_butAnExplicitOffWins() = runTest {
        val granted = """{"enabled":true,"features":{"appControl":true,"voice":true,"support":false}}"""
        grantReply = { AskAiHttpResponse(200, granted) }
        assertEquals(setOf("appControl", "voice"), engine.capabilities())
        // Seen on the onn: the session could not be renewed (staging session limit), so "unmute" was refused.
        for (passing in listOf(
            AskAiHttpResponse(429, """{"error":{"code":"RATE_LIMITED"}}"""),
            AskAiHttpResponse(503, "{}"),
        )) {
            now += RemoteAskAiEngine.CAPABILITY_TTL_MS + 1
            grantReply = { passing }
            assertEquals("kept after ${passing.status}", setOf("appControl", "voice"), engine.capabilities())
        }
        // Not forever.
        now += RemoteAskAiEngine.CAPABILITY_STALE_MS
        assertEquals(emptySet<String>(), engine.capabilities())
        // The service says Ask AI is off: closed at once, and nothing is kept for later.
        grantReply = { AskAiHttpResponse(200, granted) }
        now += RemoteAskAiEngine.CAPABILITY_TTL_MS + 1
        assertEquals(setOf("appControl", "voice"), engine.capabilities())
        now += RemoteAskAiEngine.CAPABILITY_TTL_MS + 1
        grantReply = { AskAiHttpResponse(403, """{"error":{"code":"DISABLED"}}""") }
        assertEquals(emptySet<String>(), engine.capabilities())
        now += RemoteAskAiEngine.CAPABILITY_TTL_MS + 1
        grantReply = { AskAiHttpResponse(503, "{}") }
        assertEquals("after an explicit off, a later outage does not bring the old grant back", emptySet<String>(), engine.capabilities())
        // An admin switch-off arrives as a normal grant without the feature.
        grantReply = { AskAiHttpResponse(200, """{"enabled":true,"features":{"appControl":false}}""") }
        now += RemoteAskAiEngine.CAPABILITY_TTL_MS + 1
        assertEquals(emptySet<String>(), engine.capabilities())
    }

    @Test
    fun interpretThenRankIsOneQuestionAndOnlyChosenFieldsLeaveTheDevice() = runTest {
        interpretReply = {
            ok(JSONObject().put("requestId", it.getString("requestId")).put("available", true).put("intent", JSONObject(
                """{"kind":"discover","mediaTypes":["movie"],"genres":["Action"],"people":[],"mood":null,"yearFrom":null,"yearTo":null,
                   "suggestedTitles":[{"title":"Heat","year":1995},{"title":"Ronin","year":null}]}""",
            )))
        }
        rankReply = { ok(JSONObject("""{"message":"Two picks.","picks":[{"ref":"c02","reason":"Tense."}]}""")) }
        val intent = engine.interpret("a tense heist movie", kidsProfile = false)
        assertEquals(AskAiIntent.Discover(listOf(SuggestedTitle("Heat", 1995), SuggestedTitle("Ronin")), setOf(AskAiMediaType.MOVIE), listOf("Action")), intent)
        val cards = AskAiCandidates(listOf(
            AskAiCard("movie:1:10", AskAiMediaType.MOVIE, 5, "Heat", 1995, 8.3, posterUrl = "http://img.example/p.jpg"),
            AskAiCard("movie:1:11", AskAiMediaType.MOVIE, 6, "Ronin", 1998),
        ))
        val ranking = engine.rank(intent, cards, kidsProfile = false)
        assertEquals("Two picks.", ranking.message)
        assertEquals(listOf("c02"), ranking.picks.map { it.ref })
        val i = bodies.getValue(RemoteAskAiEngine.PATH_INTERPRET).single()
        val r = bodies.getValue(RemoteAskAiEngine.PATH_RANK).single()
        assertEquals("the rank continues the same question", i.getString("requestId"), r.getString("requestId"))
        val sent = r.toString()
        for (secret in listOf("movie:1:10", "img.example", "\"id\"", "key")) assertFalse(secret, sent.contains(secret))
        assertEquals("c01", r.getJSONArray("candidates").getJSONObject(0).getString("ref"))
        // A second question gets a new requestId.
        engine.interpret("another one", kidsProfile = true)
        assertTrue(bodies.getValue(RemoteAskAiEngine.PATH_INTERPRET)[1].getJSONObject("profile").getBoolean("kids"))
        assertFalse(bodies.getValue(RemoteAskAiEngine.PATH_INTERPRET)[1].getString("requestId") == i.getString("requestId"))
    }

    private val discoverReply: (JSONObject) -> AskAiHttpResponse = {
        ok(JSONObject().put("requestId", it.getString("requestId")).put("available", true).put("intent", JSONObject(
            """{"kind":"discover","mediaTypes":["movie"],"genres":["Action"],"people":[],"mood":null,"yearFrom":null,"yearTo":null,"suggestedTitles":[]}""",
        )))
    }

    private fun interpretIds() = bodies.getValue(RemoteAskAiEngine.PATH_INTERPRET).map { it.getString("requestId") }

    private suspend fun failingInterpret(question: String = "a tense heist movie", kids: Boolean = false) {
        try {
            engine.interpret(question, kidsProfile = kids)
            fail("expected a failure")
        } catch (e: AskAiEngineException) {
            // expected
        }
    }

    @Test
    fun tryAgainAfterATimeoutRepeatsTheSameRequest_soTheServiceAnswersAndCountsItOnce() = runTest {
        // Seen on staging (window D): the answer arrived after the device gave up, and Try again was charged again.
        interpretReply = { throw java.io.IOException("timeout") }
        failingInterpret()
        interpretReply = discoverReply
        engine.repeatLastFailed()
        engine.interpret("a tense heist movie", kidsProfile = false)
        val ids = interpretIds()
        assertEquals(2, ids.size)
        assertEquals("Try again sends the same requestId", ids[0], ids[1])
        // The rank continues that same question.
        rankReply = { ok(JSONObject("""{"message":"Picks.","picks":[]}""")) }
        engine.rank(AskAiIntent.Discover(emptyList(), setOf(AskAiMediaType.MOVIE), listOf("Action")),
            AskAiCandidates(listOf(AskAiCard("movie:1:10", AskAiMediaType.MOVIE, 5, "Heat", 1995))), kidsProfile = false)
        assertEquals(ids[0], bodies.getValue(RemoteAskAiEngine.PATH_RANK).single().getString("requestId"))
    }

    @Test
    fun tryAgainMinutesLaterStillRepeatsTheSameRequest() = runTest {
        // The service keeps the answer and the one-question window for 10 minutes: a late Try again must not cost more.
        interpretReply = { throw java.io.IOException("timeout") }
        failingInterpret()
        now += 5 * 60_000L
        interpretReply = discoverReply
        engine.repeatLastFailed()
        engine.interpret("a tense heist movie", kidsProfile = false)
        assertEquals(interpretIds()[0], interpretIds()[1])
        assertTrue(RemoteAskAiEngine.RETRY_WINDOW_MS < 10 * 60_000L)
    }

    @Test
    fun aServerErrorAndAFailedRankAreRepeatedToo() = runTest {
        interpretReply = { AskAiHttpResponse(503, """{"error":{"code":"MODEL_UNAVAILABLE"}}""") }
        failingInterpret()
        interpretReply = discoverReply
        engine.repeatLastFailed()
        val intent = engine.interpret("a tense heist movie", kidsProfile = false)
        assertEquals(interpretIds()[0], interpretIds()[1])
        // The interpret answered, the rank failed: Try again repeats the whole question under the same requestId.
        rankReply = { throw java.io.IOException("reset") }
        val cards = AskAiCandidates(listOf(AskAiCard("movie:1:10", AskAiMediaType.MOVIE, 5, "Heat", 1995)))
        try { engine.rank(intent, cards, kidsProfile = false); fail() } catch (e: AskAiEngineException) { /* expected */ }
        engine.repeatLastFailed()
        engine.interpret("a tense heist movie", kidsProfile = false)
        assertEquals(1, interpretIds().toSet().size)
    }

    @Test
    fun askingAgainWithoutTryAgain_aDifferentQuestion_orTooLateIsANewQuestion() = runTest {
        interpretReply = { throw java.io.IOException("timeout") }
        failingInterpret()
        interpretReply = discoverReply
        // The same words asked again on purpose (typed or spoken), not Try again: a new question.
        engine.interpret("a tense heist movie", kidsProfile = false)
        // Try again after a success does not repeat it either.
        engine.repeatLastFailed()
        engine.interpret("a tense heist movie", kidsProfile = false)
        // Try again armed, but the content differs (another profile): a new question.
        interpretReply = { throw java.io.IOException("timeout") }
        failingInterpret()
        interpretReply = discoverReply
        engine.repeatLastFailed()
        engine.interpret("a tense heist movie", kidsProfile = true)
        // Try again after the service's window: a new question (the service would refuse the old id as reused).
        interpretReply = { throw java.io.IOException("timeout") }
        failingInterpret()
        now += RemoteAskAiEngine.RETRY_WINDOW_MS + 1
        interpretReply = discoverReply
        engine.repeatLastFailed()
        engine.interpret("a tense heist movie", kidsProfile = false)
        val ids = interpretIds()
        assertEquals("every one of the 7 requests has its own id", 7, ids.toSet().size)
    }

    @Test
    fun tryAgainIsUsedOnce_aSecondFailureCanBeRepeatedAgain() = runTest {
        interpretReply = { throw java.io.IOException("timeout") }
        failingInterpret()
        engine.repeatLastFailed()
        failingInterpret()
        engine.repeatLastFailed()
        interpretReply = discoverReply
        engine.interpret("a tense heist movie", kidsProfile = false)
        assertEquals("three attempts, one question", 1, interpretIds().toSet().size)
        // The arm was used: the next identical question is new.
        engine.interpret("a tense heist movie", kidsProfile = false)
        assertEquals(2, interpretIds().toSet().size)
    }

    @Test
    fun everyIntentKindMaps() {
        fun of(json: String) = AskAiWire.intentOf(JSONObject(json))
        assertEquals(AskAiIntent.RecentlyAdded(RecentWindow.TODAY, emptySet()), of("""{"kind":"recently_added","window":"today","mediaTypes":[],"genres":[]}"""))
        assertEquals(AskAiIntent.Subscription(SubscriptionTopic.DAYS_LEFT), of("""{"kind":"subscription","topic":"days_left"}"""))
        assertEquals(AskAiIntent.LiveNow(null), of("""{"kind":"live_now","query":null,"genres":[]}"""))
        assertEquals(AskAiIntent.Sports("Eagles", null), of("""{"kind":"sports","sport":null,"league":null,"team":"Eagles","when":null}"""))
        assertEquals(AskAiIntent.Channel("ESPN"), of("""{"kind":"channel","name":"ESPN"}"""))
        assertEquals(AskAiIntent.TitleLookup("Heat", setOf(AskAiMediaType.MOVIE)), of("""{"kind":"title_lookup","query":"Heat","mediaTypes":["movie"]}"""))
        assertTrue(of("""{"kind":"something_new"}""") is AskAiIntent.Unsupported)
    }

    @Test
    fun serviceRefusalsBecomeScreenStates() = runTest {
        interpretReply = { AskAiHttpResponse(429, """{"error":{"code":"QUOTA_EXCEEDED","retryAfterSec":600}}""") }
        try {
            engine.interpret("q", false)
            fail()
        } catch (e: AskAiEngineException) {
            assertEquals(AskAiProblem.DAILY_LIMIT, e.problem)
        }
        interpretReply = { AskAiHttpResponse(429, """{"error":{"code":"BUDGET_EXHAUSTED","retryAfterSec":600}}""") }
        try {
            engine.interpret("q", false)
            fail()
        } catch (e: AskAiEngineException) {
            assertEquals(AskAiProblem.BUSY, e.problem)
        }
        interpretReply = { ok(JSONObject().put("available", false).put("intent", JSONObject("""{"kind":"sports","team":null,"league":null}"""))) }
        try {
            engine.interpret("q", false)
            fail()
        } catch (e: AskAiEngineException) {
            assertEquals(AskAiProblem.SERVICE_UNAVAILABLE, e.problem)
        }
    }

    @Test
    fun transportIsHttpsOnlyExceptLoopback() {
        val c = okhttp3.OkHttpClient()
        OkHttpAskAiTransport("https://ask.example", c)
        OkHttpAskAiTransport("http://127.0.0.1:8787", c)
        for (bad in listOf("http://ask.example", "http://127.0.0.1.evil.example:80", "http://192.168.1.5:8787")) {
            try {
                OkHttpAskAiTransport(bad, c)
                fail(bad)
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun supportContinuesTheInterpretQuestionAndSendsOnlyCategoryFacts() = runTest {
        interpretReply = { ok(JSONObject().put("available", true).put("intent", JSONObject("""{"kind":"support","area":"buffering"}"""))) }
        supportReply = {
            ok(JSONObject("""{"answer":"1. Restart your router.","articleIds":["a"],"escalate":false,
               "contact":{"label":"GoatTV support","whatsapp":"+1 555"}}"""))
        }
        val intent = engine.interpret("it keeps buffering", kidsProfile = false)
        assertEquals(AskAiIntent.Support(SupportArea.BUFFERING), intent)
        val reply = engine.support("it keeps buffering", SupportArea.BUFFERING, AskAiDeviceFacts("4.6.7", 30, "wifi"))
        assertEquals(AskAiSupportReply("1. Restart your router.", SupportContact("GoatTV support", whatsapp = "+1 555")), reply)
        val sent = bodies.getValue(RemoteAskAiEngine.PATH_SUPPORT).single()
        assertEquals(bodies.getValue(RemoteAskAiEngine.PATH_INTERPRET).single().getString("requestId"), sent.getString("requestId"))
        assertEquals("buffering", sent.getString("area"))
        assertEquals(setOf("appVersion", "androidSdk", "network"), sent.getJSONObject("device").keys().asSequence().toSet())
        // Escalation: no steps, the contact only.
        supportReply = { ok(JSONObject("""{"answer":null,"articleIds":[],"escalate":true,"contact":null}""")) }
        assertEquals(AskAiSupportReply(null, null), engine.support("remote broken", SupportArea.OTHER, AskAiDeviceFacts("", 0)))
        // Support switched off for the brand: interpret still classifies the question, and support() reports the switch
        // without a network call (the session then shows the general help message, not "Ask AI isn't available").
        interpretReply = { ok(JSONObject().put("available", false).put("intent", JSONObject("""{"kind":"support","area":"login"}"""))) }
        assertEquals(AskAiIntent.Support(SupportArea.LOGIN), engine.interpret("cannot log in", kidsProfile = false))
        val supportCalls = bodies.getValue(RemoteAskAiEngine.PATH_SUPPORT).size
        val off = runCatching { engine.support("cannot log in", SupportArea.LOGIN, AskAiDeviceFacts("", 0)) }.exceptionOrNull() as AskAiEngineException
        assertEquals(AskAiProblem.SERVICE_UNAVAILABLE, off.problem)
        assertEquals(supportCalls, bodies.getValue(RemoteAskAiEngine.PATH_SUPPORT).size)
        // The server's own refusal is mapped the same way.
        supportReply = { AskAiHttpResponse(403, """{"error":{"code":"DISABLED"}}""") }
        val e = runCatching { engine.support("x", SupportArea.OTHER, AskAiDeviceFacts("", 0)) }.exceptionOrNull() as AskAiEngineException
        assertEquals(AskAiProblem.SERVICE_UNAVAILABLE, e.problem)
    }

    @Test
    fun `a support contact keeps only the methods the brand configured`() {
        val all = supportContact(JSONObject("""{"label":"Help desk","phone":"+1 555 010 0100","whatsapp":"+1 555 010 0200",
            "email":"help@example.com","telegram":"@help","website":"https://help.example.com"}"""))!!
        assertEquals(SupportContact.Method.entries.toList(), all.methods.map { it.first })
        val some = supportContact(JSONObject("""{"label":"Help desk","email":"help@example.com","phone":null,"telegram":"  "}"""))!!
        assertEquals(listOf(SupportContact.Method.EMAIL to "help@example.com"), some.methods)
        assertEquals(null, supportContact(JSONObject("""{"label":"Help desk"}""")))
        assertEquals(null, supportContact(JSONObject("""{"email":"help@example.com"}""")))
        assertEquals(null, supportContact(JSONObject("""{"label":"Help desk","website":"http://plain.example.com"}""")))
    }

    @Test
    fun aSpentRequestIsAskedAgainAsANewQuestion_onceOnly() = runTest {
        interpretReply = { ok(JSONObject("""{"available":true,"intent":{"kind":"channel","name":"ESPN"}}""")) }
        val good = interpretReply
        interpretReply = { AskAiHttpResponse(503, """{"error":{"code":"MODEL_UNAVAILABLE"}}""") }
        try { engine.interpret("espn", false); fail() } catch (e: AskAiEngineException) { assertTrue(e.retryable) }
        val first = bodies.getValue(RemoteAskAiEngine.PATH_INTERPRET).single().getString("requestId")
        engine.repeatLastFailed()
        interpretReply = { if (it.getString("requestId") == first) AskAiHttpResponse(409, """{"error":{"code":"REQUEST_SPENT"}}""") else good(it) }
        assertEquals(AskAiIntent.Channel("ESPN"), engine.interpret("espn", false))
        assertEquals(3, bodies.getValue(RemoteAskAiEngine.PATH_INTERPRET).size)
        // A service that says "spent" to every id is asked twice, never in a loop.
        interpretReply = { AskAiHttpResponse(409, """{"error":{"code":"REQUEST_SPENT"}}""") }
        try { engine.interpret("espn", false); fail() } catch (e: AskAiEngineException) { assertEquals(AskAiProblem.BUSY, e.problem) }
        assertEquals(5, bodies.getValue(RemoteAskAiEngine.PATH_INTERPRET).size)
    }

    @Test
    fun anAnswerStillOnItsWayWhenThePlaylistChangesIsNotKeptForTheNewOne() = runTest {
        grantReply = { engine.forgetSubscription(); ok(JSONObject("""{"enabled":true,"features":{"discover":true}}""")) }
        assertEquals(emptySet<String>(), engine.capabilities())
        grantReply = { ok(JSONObject("""{"enabled":true,"features":{"voice":true}}""")) }
        assertEquals(setOf("voice"), engine.capabilities())
    }

    @Test
    fun anotherSubscriptionNeverInheritsThePreviousOnesFeatures() = runTest {
        grantReply = { ok(JSONObject("""{"enabled":true,"features":{"discover":true}}""")) }
        assertEquals(setOf("discover"), engine.capabilities())
        engine.forgetSubscription()
        grantReply = { ok(JSONObject("""{"enabled":false,"features":{"discover":true}}""")) }
        assertEquals(emptySet<String>(), engine.capabilities())
    }

    @Test
    fun whileTheBrandIsOffOnlyTheBrandIsSent_noKeyNoAccountCheck() = runTest {
        var keys = 0; var claims = 0
        val sent = mutableListOf<Pair<String, String>>()
        val off = RemoteAskAiEngine(
            AskAiAuthClient(
                { _, path, body, headers -> sent += path to String(body!!); assertEquals(setOf("content-type"), headers.keys); AskAiHttpResponse(403, """{"error":{"code":"DISABLED"}}""") },
                { keys++; Key() }, { AskAiIdentity("goat", "tv.own.owntv", "installid0123456789") }, { claims++; claim }, hasPlaylist = { true },
            ),
        )
        assertEquals(emptySet<String>(), off.capabilities())
        assertEquals(listOf(AskAiAuthClient.PATH_CHALLENGE to """{"brand":"goat"}"""), sent)
        assertEquals(0, keys + claims)
    }

    @Test
    fun aSessionBeingOpenedForThePreviousSubscriptionIsNeverUsed() = runTest {
        var who = "a"; var change: (() -> Unit)? = null; val sessions = mutableListOf<String>()
        val watched = AskAiTransport { m, path, body, x ->
            if (path == AskAiAuthClient.PATH_SESSION) { sessions += who; change?.invoke(); change = null }
            transport.send(m, path, body, x)
        }
        val e = RemoteAskAiEngine(AskAiAuthClient(watched, { Key() }, { AskAiIdentity("goat", "tv.own.owntv", "installid0123456789") }, { claim.copy(subscriberRef = who.repeat(64)) }), locale = { "en-US" }, clock = { now })
        grantReply = { ok(JSONObject("""{"enabled":true,"features":{"discover":true}}""")) }
        change = { who = "b"; e.forgetSubscription() }
        assertEquals(emptySet<String>(), e.capabilities())
        assertEquals(setOf("discover"), e.capabilities())
        assertEquals("the second subscription gets a session of its own", listOf("a", "b"), sessions)
    }
}
