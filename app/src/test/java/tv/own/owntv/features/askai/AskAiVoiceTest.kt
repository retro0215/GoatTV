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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/** Ask AI 2.0 Phase 2: what is spoken, in which language, and when (once per reply, only when allowed and on). */
@OptIn(ExperimentalCoroutinesApi::class)
class AskAiVoiceTest {
    private val dispatcher = StandardTestDispatcher()
    private val profile = MutableStateFlow(1L)

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    // ------------------------------------------------------------ spoken text

    @Test
    fun theSummaryIsSpokenWithTheFirstTwoTitles_theRestStayOnScreen() {
        val text = AskAiSpeech.spokenText("Here are 4 picks from your library.", listOf("Groundhog Day", "Scrooged", "Stripes", "Ghostbusters"))
        assertEquals("Here are 4 picks from your library. Groundhog Day, Scrooged.", text)
    }

    @Test
    fun aSpokenReplyFitsThePremiumLimit() {
        // Short and conversational, and never refused by Premium AI Voice as too long (service default 160).
        assertEquals(160, AskAiSpeech.MAX_CHARS)
        val text = AskAiSpeech.spokenText("These are great picks for a cosy night in with the family. ".repeat(4), listOf("A very long film title indeed", "Another long title"))
        assertTrue(text.length <= AskAiSpeech.MAX_CHARS)
    }

    // ------------------------------------------------------------ three voice modes

    @Test
    fun turningVoiceOnPicksStandard_premiumIsHeardAsStandardWhenTheBrandDoesNotOfferIt() {
        val store = InMemoryAskAiVoiceStore()
        assertEquals(AskAiVoiceMode.TEXT, store.settings.value.mode) // Text Only until the customer turns voice on
        val vm = vm(setOf("voice"), store)
        vm.setVoiceEnabled(true)
        assertEquals(AskAiVoiceMode.STANDARD, store.settings.value.mode)
        vm.setVoiceMode(AskAiVoiceMode.PREMIUM)
        val noPremium = AskAiVoiceUi(allowed = true, settings = store.settings.value, premiumAllowed = false)
        assertEquals(AskAiVoiceMode.STANDARD, noPremium.effective.mode)
        val premium = noPremium.copy(premiumAllowed = true)
        assertEquals(AskAiVoiceMode.PREMIUM, premium.effective.mode)
        assertTrue(premium.active)
    }

    @Test
    fun webAddressesListMarkersAndSymbolsAreNotRead() {
        val text = AskAiSpeech.spokenText(
            "Try these steps",
            details = "1. Restart the app\n- Check **Wi-Fi** at https://example.com/help\n• Call us",
        )
        assertEquals("Try these steps Restart the app Check Wi-Fi at Call us", text)
    }

    @Test
    fun aLongReplyIsCutAtASentenceEnd() {
        val sentence = "This sentence is about forty characters. "
        val text = AskAiSpeech.spokenText(sentence.repeat(20))
        assertTrue(text.length <= AskAiSpeech.MAX_CHARS)
        assertTrue(text.endsWith("."))
    }

    @Test
    fun aLongReplyWithoutSentencesIsCutAtAWord() {
        val text = AskAiSpeech.spokenText("word ".repeat(200))
        assertTrue(text.length <= AskAiSpeech.MAX_CHARS + 1)
        assertTrue(text.endsWith("…"))
    }

    // ------------------------------------------------------------ language

    @Test
    fun aSpanishReplyIsSpokenInSpanishInAnEnglishApp() {
        assertEquals("es", AskAiSpeech.localeFor("Aquí tienes tres comedias para esta noche con una gran historia", Locale.US).language)
    }

    @Test
    fun aFrenchReplyIsSpokenInFrench() {
        assertEquals("fr", AskAiSpeech.localeFor("Voici trois comédies pour ce soir avec une belle histoire", Locale.US).language)
    }

    @Test
    fun anEnglishReplyKeepsTheAppsOwnRegion() {
        assertEquals(Locale.UK, AskAiSpeech.localeFor("Here are 3 picks from your library for tonight", Locale.UK))
    }

    @Test
    fun shortOrUnclearTextUsesTheAppLanguage() {
        assertEquals(Locale.FRENCH, AskAiSpeech.localeFor("Done.", Locale.FRENCH))
        assertEquals(Locale.US, AskAiSpeech.localeFor("Groundhog Day, Scrooged, Stripes", Locale.US))
    }

    @Test
    fun ratesRoundTripAndUnknownIsNormal() {
        AskAiVoiceRate.entries.forEach { assertEquals(it, AskAiVoiceRate.of(it.wire)) }
        assertEquals(AskAiVoiceRate.NORMAL, AskAiVoiceRate.of(null))
        assertEquals(AskAiVoiceRate.NORMAL, AskAiVoiceRate.of("ludicrous"))
    }

    @Test
    fun nothingStartsWhenMutedOffOrNotAllowed() {
        val on = AskAiVoiceSettings(mode = AskAiVoiceMode.STANDARD)
        assertTrue(AskAiSpeech.mayStart(AskAiVoiceUi(allowed = true, settings = on), muted = false))
        assertFalse(AskAiSpeech.mayStart(AskAiVoiceUi(allowed = true, settings = on), muted = true))
        assertFalse(AskAiSpeech.mayStart(AskAiVoiceUi(allowed = false, settings = on), muted = false))
        assertFalse(AskAiSpeech.mayStart(AskAiVoiceUi(allowed = true, settings = AskAiVoiceSettings()), muted = false))
    }

    // ------------------------------------------------------------ view model

    private fun vm(caps: Set<String>, store: AskAiVoiceStore = InMemoryAskAiVoiceStore()): AskAiViewModel {
        val engine = FakeEngine(intent = AskAiIntent.Support(SupportArea.OTHER))
        val catalog = FakeCatalog(library = listOf(movie("The Dark Knight", 1)))
        return AskAiViewModel(AskAiSession(engine, catalog, FakeSubscription()), catalog, { true }, profile, voiceStore = store, capabilities = { caps })
    }

    @Test
    fun voiceIsOffByDefault_evenWhenTheBrandAllowsIt() = runTest(dispatcher) {
        val vm = vm(setOf("voice"))
        vm.onOpened(); advanceUntilIdle()
        assertTrue(vm.state.value.voice.allowed)
        assertFalse(vm.state.value.voice.active)
        vm.ask("my app keeps freezing"); advanceUntilIdle()
        assertFalse(vm.takeSpeakable(vm.state.value.answerSeq))
    }

    @Test
    fun aReplyIsSpokenOnce_notAgainWhenComingBack() = runTest(dispatcher) {
        val vm = vm(setOf("voice"), InMemoryAskAiVoiceStore(AskAiVoiceSettings(mode = AskAiVoiceMode.STANDARD)))
        vm.onOpened(); advanceUntilIdle()
        vm.ask("my app keeps freezing"); advanceUntilIdle()
        val seq = vm.state.value.answerSeq
        assertEquals(1L, seq)
        assertTrue(vm.takeSpeakable(seq))
        assertFalse(vm.takeSpeakable(seq))
        vm.ask("still freezing"); advanceUntilIdle()
        assertTrue(vm.takeSpeakable(vm.state.value.answerSeq))
    }

    @Test
    fun theBrandSwitchOffMeansSilence_evenIfTheCustomerTurnedVoiceOn() = runTest(dispatcher) {
        val vm = vm(setOf("appControl"), InMemoryAskAiVoiceStore(AskAiVoiceSettings(mode = AskAiVoiceMode.STANDARD)))
        vm.onOpened(); advanceUntilIdle()
        assertFalse(vm.state.value.voice.allowed)
        vm.ask("my app keeps freezing"); advanceUntilIdle()
        assertFalse(vm.takeSpeakable(vm.state.value.answerSeq))
    }

    @Test
    fun aReplyThatArrivedWithVoiceOffIsNeverSpokenLater() = runTest(dispatcher) {
        val store = InMemoryAskAiVoiceStore()
        val vm = vm(setOf("voice"), store)
        vm.onOpened(); advanceUntilIdle()
        vm.ask("my app keeps freezing"); advanceUntilIdle()
        val seq = vm.state.value.answerSeq
        assertFalse(vm.takeSpeakable(seq))
        vm.setVoiceEnabled(true); advanceUntilIdle()
        assertFalse(vm.takeSpeakable(seq))
    }

    @Test
    fun choicesAreSavedAndSurviveAProfileChange() = runTest(dispatcher) {
        val store = InMemoryAskAiVoiceStore()
        val vm = vm(setOf("voice"), store)
        vm.onOpened(); advanceUntilIdle()
        vm.setVoiceEnabled(true)
        vm.setVoiceRate(AskAiVoiceRate.FASTER)
        vm.setVoice("es", "es-es-x-eed-local")
        advanceUntilIdle()
        profile.value = 2L; advanceUntilIdle()
        val v = vm.state.value.voice
        assertTrue(v.active)
        assertEquals(AskAiVoiceRate.FASTER, v.settings.rate)
        assertEquals(mapOf("es" to "es-es-x-eed-local"), store.settings.value.voices)
        vm.setVoice("es", null); advanceUntilIdle()
        assertTrue(store.settings.value.voices.isEmpty())
    }

    @Test
    fun aFailureIsSpokenToo() = runTest(dispatcher) {
        val engine = FakeEngine(failure = AskAiEngineException(AskAiProblem.BUSY, retryable = true))
        val catalog = FakeCatalog(library = listOf(movie("The Dark Knight", 1)))
        val vm = AskAiViewModel(
            AskAiSession(engine, catalog, FakeSubscription()), catalog, { true }, profile,
            voiceStore = InMemoryAskAiVoiceStore(AskAiVoiceSettings(mode = AskAiVoiceMode.STANDARD)), capabilities = { setOf("voice") },
        )
        vm.onOpened(); advanceUntilIdle()
        vm.ask("what should i watch"); advanceUntilIdle()
        assertTrue(vm.state.value.status is AskAiStatus.Failed)
        assertTrue(vm.takeSpeakable(vm.state.value.answerSeq))
    }
}
