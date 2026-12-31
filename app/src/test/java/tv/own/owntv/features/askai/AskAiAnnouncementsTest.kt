package tv.own.owntv.features.askai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class AskAiAnnouncementsTest {
    private val hour = 3_600_000L
    private val now = 1_798_000_000_000L
    private fun data(scope: String = "brand", brand: String = "goat", id: String = "n1", more: String = "") =
        """{"announcement":{"scope":"$scope","brand":"$brand","id":"$id"${if ("expires" in more) "" else DAY}$more}}"""
    private val DAY get() = ",\"expires\":\"${java.time.Instant.ofEpochMilli(now + 24 * hour)}\""
    private fun parse(custom: String?, title: String? = "Maintenance", body: String? = "Tonight at 2.") =
        AskAiAnnouncementRules.parse(custom, title, body, "goat", now)

    // ------------------------------------------------------------ what may be kept

    @Test
    fun onlyAMarkedMessageOfThisBrandIsKept_wordForWord() {
        val a = parse(data(more = ""","important":true,"lang":"es""""), "Aviso *importante*", "Visita https://goattv.example – 5 % más.")!!
        assertEquals("Aviso *importante*\nVisita https://goattv.example – 5 % más.", a.text)
        assertTrue(a.important)
        assertEquals("es", a.language)
        assertEquals(now + 24 * hour, a.expiresAt)
        for (no in listOf(null, "", "not json", "{}", """{"link":"x"}""", """{"announcement":"brand"}""", data(scope = "customer"), data(scope = "reseller"),
            data(brand = "supreme"), data(id = ""), data(id = "a b"), """{"announcement":{"brand":"goat","id":"n"}}""", """{"announcement":{"scope":"brand","id":"n"}}""")) {
            assertNull(no.toString(), parse(no))
        }
    }

    @Test
    fun badTextAndDatesAreRefused_neverCut() {
        assertNull(parse(data(), body = " "))
        assertNull(parse(data(), body = "x".repeat(601)))
        assertNull(parse(data(), title = "x".repeat(121)))
        assertNotNull(parse(data(), title = null))
        assertNull("no end: it may be days old already", parse("""{"announcement":{"scope":"brand","brand":"goat","id":"n1","important":true}}"""))
        assertNull("too big to be ours", parse(data(more = ""","x":"${"x".repeat(2_048)}"""")))
        assertNull("deep nesting is not even read", parse("{\"announcement\":" + "[".repeat(100_000)))
        assertNull("expired", parse(data(more = ""","expires":"2020-01-01T00:00:00Z"""")))
        assertNull("malformed", parse(data(more = ""","expires":"tomorrow"""")))
        assertNull("malformed", parse(data(more = ""","expires":5""")))
        assertEquals("never longer than a week", now + 7 * 24 * hour, parse(data(more = ""","expires":"2099-01-01T00:00:00Z""""))!!.expiresAt)
        assertFalse("important is only the word true", parse(data(more = ""","important":"true""""))!!.important)
    }

    private fun item(id: String, at: Long = now, important: Boolean = true, life: Long = 24 * hour) = AskAiAnnouncement(id, "T$id", "B$id", null, important, at, at + life)

    @Test
    fun aSecondDeliveryIsTheSameAnnouncement_andTheListStaysShort() {
        val s = InMemoryAskAiAnnouncementStore()
        s.add(item("a")); s.add(item("a", at = now + hour))
        assertEquals(listOf(now), s.items.value.map { it.receivedAt })
        (1..6).forEach { s.add(item("x$it", at = now + it)) }
        assertEquals(AskAiAnnouncementRules.MAX_KEPT, s.items.value.size)
        s.add(item("late", at = now + 48 * hour))
        assertEquals("expired ones go", listOf("late"), s.items.value.map { it.id })
    }

    @Test
    fun anIdUsedAgainWithANewText_orAfterItEnded_isANewAnnouncement() {
        val s = InMemoryAskAiAnnouncementStore()
        val a = item("a"); val corrected = a.copy(body = "Tomorrow at 3.")
        s.add(a); s.add(corrected)
        assertEquals("the corrected text takes its place", listOf(corrected), s.items.value)
        assertEquals("and is read, although the first was heard", "a", auto(s.items.value, heard = setOf(a.heardKey)))
        val again = corrected.copy(receivedAt = now + 48 * hour, expiresAt = now + 72 * hour)
        s.add(again)
        assertEquals(listOf(again), s.items.value)
    }

    private class Voice(val starts: Boolean = true) : AskAiSpeaker {
        override val speaking = MutableStateFlow(false)
        var stops = 0
        override fun speak(text: String, locale: Locale, settings: AskAiVoiceSettings): Boolean { if (starts) speaking.value = true; return true }
        override fun stop() { stops++; speaking.value = false }
        override suspend fun voices(language: String): List<AskAiVoiceOption> = emptyList()
        override fun release() = Unit
    }

    @Test
    fun aKeyEndsIt_alsoBeforeTheFirstWord() = runTest(dispatcher) {
        for (starts in listOf(true, false)) {
            val vm = vm(); val a = item("k$starts"); store.add(a)
            val voice = Voice(starts); val now = AskAiAnnouncing(); val ducks = mutableListOf<Boolean>()
            val reading = launch { announce(a, vm, voice, Locale.US, now) { ducks += it } }
            advanceTimeBy(1_000)
            assertTrue(now.active.value)
            now.keyPressed(voice); advanceUntilIdle()
            assertTrue(reading.isCompleted && !now.active.value && !voice.speaking.value)
            assertEquals("the sound is back", false, ducks.last())
            assertEquals("used up only once something was heard", starts, a.heardKey in store.heard(catalog.profile!!))
            val stops = voice.stops
            now.keyPressed(voice)
            assertEquals("a key at any other time stops nothing", stops, voice.stops)
        }
    }

    // ------------------------------------------------------------ by itself

    private val on = AskAiProfileSettings(announcements = true, quietHours = AskAiQuietHours.LATE)
    private fun auto(items: List<AskAiAnnouncement>, heard: Set<String> = emptySet(), prefs: AskAiProfileSettings = on, at: Long = now, hour: Int = 15) =
        AskAiAnnouncementRules.automatic(items, heard, prefs, at, hour)?.id

    @Test
    fun byItselfOnlyWhenTurnedOn_important_unheard_valid_andNotInQuietHours() {
        val a = item("a")
        assertFalse("off until the customer turns it on", AskAiProfileSettings().announcements)
        assertNull(auto(listOf(a), prefs = AskAiProfileSettings()))
        assertEquals("a", auto(listOf(a)))
        assertNull(auto(listOf(a), heard = setOf(a.heardKey)))
        assertNull(auto(listOf(item("a", important = false))))
        assertNull(auto(listOf(a), at = a.expiresAt))
        assertNull("a clock set back", auto(listOf(a), at = now - hour))
        for (h in listOf(22, 23, 0, 7)) assertNull("$h", auto(listOf(a), hour = h))
        for (h in listOf(8, 21)) assertEquals("$h", "a", auto(listOf(a), hour = h))
        assertEquals("a", auto(listOf(a), hour = 3, prefs = on.copy(quietHours = AskAiQuietHours.OFF)))
        assertEquals("oldest first, one at a time", "a", auto(listOf(item("b", at = now + 5), a), at = now + 10))
    }

    // ------------------------------------------------------------ in the view model

    private val dispatcher = StandardTestDispatcher()
    @Before fun before() = Dispatchers.setMain(dispatcher)
    @After fun after() = Dispatchers.resetMain()

    private val store = InMemoryAskAiAnnouncementStore()
    private val catalog = FakeCatalog().also { it.profile = AskAiProfileRef(1, 10); it.settings = on }
    private val engine = FakeEngine(caps = setOf("voice"))
    private var online = true
    private fun vm(e: FakeEngine = engine, store: AskAiAnnouncementStore? = this.store) = AskAiViewModel(
        AskAiSession(e, catalog, FakeSubscription()), catalog, { online }, MutableStateFlow(1L), capabilities = { e.capabilities() },
        announcements = store, wallClock = { now }, hourOfDay = { 15 },
    )

    @Test
    fun askedFor_itIsAnsweredOnTheDevice_spokenEvenWithRepliesOff_andCountsAsHeard() = runTest(dispatcher) {
        val vm = vm()
        store.add(item("old", at = now - hour)); store.add(item("new", at = now - 5, important = false))
        online = false
        vm.onOpened(); advanceUntilIdle()
        vm.ask("Read my latest announcement"); advanceUntilIdle()
        val answer = (vm.state.value.status as AskAiStatus.Answered).answer
        assertEquals("new", (answer as AskAiAnswer.Announcement).item?.id)
        assertTrue(engine.interpreted.isEmpty())
        assertFalse(vm.state.value.voice.active)
        assertTrue(vm.takeSpeakable(vm.state.value.answerSeq))
        assertEquals(setOf((answer as AskAiAnswer.Announcement).item!!.heardKey), store.heard(catalog.profile!!))
        assertFalse("its words never reach the assistant", AskAiContext.summary(answer).orEmpty().contains("new", ignoreCase = true))
    }

    @Test
    fun kidsNeverHearOne_andWithoutOneItSaysSo() = runTest(dispatcher) {
        val vm = vm()
        vm.ask("lee el último anuncio"); advanceUntilIdle()
        assertEquals(AskAiAnswer.Announcement(null), (vm.state.value.status as AskAiStatus.Answered).answer)
        store.add(item("a"))
        catalog.scope = catalog.scope!!.copy(isKids = true)
        vm.ask("read the announcement"); advanceUntilIdle()
        assertEquals(AskAiActionOutcome.NOT_ALLOWED, ((vm.state.value.status as AskAiStatus.Answered).answer as AskAiAnswer.Action).outcome)
        assertNull(vm.nextAnnouncement())
        catalog.scope = null
        assertNull("profile unknown", vm.nextAnnouncement())
    }

    @Test
    fun oncePerProfile_andNotWithTheBrandsVoiceOff() = runTest(dispatcher) {
        val vm = vm()
        store.add(item("a"))
        val a = vm.nextAnnouncement()!!
        vm.announcementHeard(a)
        assertNull(vm.nextAnnouncement())
        catalog.profile = AskAiProfileRef(2, 20)
        assertEquals("another profile has not heard it", "a", vm.nextAnnouncement()?.id)
        repeat(3) { vm.announcementFailed(a) }
        assertNull("a voice that never starts is not tried for ever", vm.nextAnnouncement())
        assertNull(vm(FakeEngine(caps = setOf("discover"))).nextAnnouncement())
    }

    @Test
    fun itIsReadWithTheTvsOwnInstalledVoiceOnly() {
        val v = announcementVoice(AskAiVoiceSettings(mode = AskAiVoiceMode.PREMIUM))
        assertEquals(AskAiVoiceMode.STANDARD, v.mode)
        assertTrue(v.localOnly)
        assertFalse(AskAiVoiceSettings().localOnly)
        assertEquals("fr", announcementLocale(item("a").copy(language = "fr"), Locale.US).language)
        assertEquals(Locale.US, announcementLocale(item("a").copy(language = "en"), Locale.US))
    }

    @Test
    fun commandsForTitlesStayTitles() {
        for (q in listOf("read my notifications", "what's the latest announcement", "¿Cuál es el último aviso?", "lis la dernière annonce", "is there any new announcement"))
            assertEquals(q, AskAiActionKind.READ_ANNOUNCEMENT, AskAiCommandRouter.parse(q)?.kind)
        for (q in listOf("the announcement movie", "play the notebook", "read the book thief", "show me the news", "find a murder is announced"))
            assertFalse(q, AskAiCommandRouter.parse(q)?.kind == AskAiActionKind.READ_ANNOUNCEMENT)
    }

    @Test
    fun aKeyBeforeTheFirstWordDoesNotUseTheAnnouncementUp() = runTest(dispatcher) {
        val a = item("a"); store.add(a)
        val vm = vm(); val voice = Voice(starts = false); val now = AskAiAnnouncing()
        val reading = launch { announce(a, vm, voice, Locale.US, now) { } }
        advanceTimeBy(100); now.keyPressed(voice); advanceUntilIdle()
        assertTrue(reading.isCompleted)
        assertFalse(a.heardKey in store.heard(catalog.profile!!))
        assertEquals("offered again", "a", vm.nextAnnouncement()?.id)
        repeat(2) { vm.announcementFailed(a) }
        assertNull("three times at most", vm.nextAnnouncement())
    }

    @Test
    fun aLateCopyNeverReplacesACorrection_andANewEndCounts() {
        val s = InMemoryAskAiAnnouncementStore(); val a = item("a"); val fixed = a.copy(body = "Corrected.", revision = 1)
        s.add(a); s.add(fixed); s.add(a)
        assertEquals(listOf("Corrected."), s.items.value.map { it.body })
        s.add(fixed.copy(expiresAt = fixed.expiresAt + hour, revision = 2, receivedAt = now + 5))
        assertEquals(fixed.expiresAt + hour, s.items.value.single().expiresAt)
        assertEquals("the first arrival stays", now, s.items.value.single().receivedAt)
        assertEquals(3, parse(data(more = ""","revision":3"""))!!.revision)
        for (bad in listOf("-1", "\"2\"", "1.5")) assertNull(bad, parse(data(more = ""","revision":$bad""")))
    }
}
