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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.features.shell.MainSection

@OptIn(ExperimentalCoroutinesApi::class)
class AskAiViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val profile = MutableStateFlow(1L)
    private var online = true

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm(engine: FakeEngine, catalog: FakeCatalog = FakeCatalog(library = listOf(movie("The Dark Knight", 1)))) =
        AskAiViewModel(AskAiSession(engine, catalog, FakeSubscription()), catalog, { online }, profile)

    @Test
    fun aQuestionGoesThinkingThenAnswered_withCardsOnTheRight() = runTest(dispatcher) {
        val engine = FakeEngine(intent = AskAiIntent.Discover(listOf(SuggestedTitle("The Dark Knight"))))
        val vm = vm(engine)
        vm.ask("find me an action movie with a great story")
        assertEquals(AskAiStatus.Thinking, vm.state.value.status)
        advanceUntilIdle()
        val s = vm.state.value
        assertTrue(s.status is AskAiStatus.Answered)
        assertEquals(listOf("The Dark Knight"), s.cards.map { it.title })
        assertEquals(listOf(AskAiRole.USER, AskAiRole.ASSISTANT), s.conversation.map { it.role })
    }

    @Test
    fun offlineIsUnavailable_andNothingIsAsked() = runTest(dispatcher) {
        online = false
        val engine = FakeEngine()
        val vm = vm(engine)
        vm.onOpened(); advanceUntilIdle()
        assertEquals(AskAiStatus.Unavailable(AskAiProblem.OFFLINE), vm.state.value.status)
        vm.ask("hello there friend"); advanceUntilIdle()
        assertEquals(AskAiStatus.Unavailable(AskAiProblem.OFFLINE), vm.state.value.status)
        assertTrue(engine.interpreted.isEmpty())
    }

    @Test
    fun noPlaylistIsUnavailable() = runTest(dispatcher) {
        val vm = vm(FakeEngine(), FakeCatalog(scope = AskAiScope(1, false, false, false, false)))
        vm.onOpened(); advanceUntilIdle()
        assertEquals(AskAiStatus.Unavailable(AskAiProblem.NO_PLAYLIST), vm.state.value.status)
    }

    @Test
    fun aBusyServiceFails_retryAsksAgainWithoutRepeatingTheQuestion() = runTest(dispatcher) {
        val engine = FakeEngine(failure = AskAiEngineException(AskAiProblem.BUSY, retryable = true))
        val vm = vm(engine)
        vm.ask("what should i watch tonight"); advanceUntilIdle()
        assertEquals(AskAiStatus.Failed(AskAiProblem.BUSY, retryable = true), vm.state.value.status)
        engine.failure = null
        engine.intent = AskAiIntent.Support(SupportArea.OTHER)
        vm.retry(); advanceUntilIdle()
        assertEquals(AskAiStatus.Answered(AskAiAnswer.Support(SupportArea.OTHER)), vm.state.value.status)
        assertEquals(1, vm.state.value.conversation.count { it.role == AskAiRole.USER })
        assertEquals("only Try again repeats the failed request", listOf(false, true), engine.repeats)
        // Asking the same words again is a new question.
        vm.ask("what should i watch tonight"); advanceUntilIdle()
        assertEquals(listOf(false, true, false), engine.repeats)
    }

    private val missing = tv.own.owntv.core.diagnostics.Measured.Unavailable(tv.own.owntv.core.diagnostics.WhyNot.NOT_REPORTED)
    private val offlineCheck = tv.own.owntv.core.diagnostics.DeviceCheck(
        tv.own.owntv.core.diagnostics.DiagnosticTestFacts.healthy.app, missing, missing, missing,
        tv.own.owntv.core.diagnostics.Measured.Value(tv.own.owntv.core.diagnostics.InternetFact(false, tv.own.owntv.core.diagnostics.NetworkTransport.WIFI)),
        missing, missing, missing, missing, missing, missing, missing, missing, missing,
    )

    @Test
    fun theDeviceCheckNeedsNoServiceNoInternetAndNoPlaylist_andNothingIsSent() = runTest(dispatcher) {
        online = false
        val engine = FakeEngine()
        val catalog = FakeCatalog(scope = AskAiScope(1, false, false, false, false))
        val vm = AskAiViewModel(AskAiSession(engine, catalog, FakeSubscription()), catalog, { online }, profile, deviceCheck = { offlineCheck })
        vm.ask("check my device"); advanceUntilIdle()
        val a = (vm.state.value.status as AskAiStatus.Answered).answer as AskAiAnswer.DeviceCheckResult
        assertEquals(listOf(tv.own.owntv.core.diagnostics.CheckFinding.NO_INTERNET), a.findings)
        vm.checkDevice(); advanceUntilIdle()
        assertTrue((vm.state.value.status as AskAiStatus.Answered).answer is AskAiAnswer.DeviceCheckResult)
        assertTrue(engine.interpreted.isEmpty() && engine.contacted.isEmpty())
    }

    @Test
    fun theDeviceCheckIsNotForKids() = runTest(dispatcher) {
        var checks = 0
        val catalog = FakeCatalog(scope = AskAiScope(1, isKids = true, hasMovies = true, hasSeries = true, hasLive = true))
        val vm = AskAiViewModel(AskAiSession(FakeEngine(), catalog, FakeSubscription()), catalog, { online }, profile, deviceCheck = { checks++; offlineCheck })
        vm.checkDevice(); advanceUntilIdle()
        assertEquals(AskAiActionOutcome.NOT_ALLOWED, ((vm.state.value.status as AskAiStatus.Answered).answer as AskAiAnswer.Action).outcome)
        assertEquals(0, checks)
    }

    // --- one-click troubleshooting

    private class Fixes(var start: tv.own.owntv.core.diagnostics.FixStart = tv.own.owntv.core.diagnostics.FixStart.DONE) : tv.own.owntv.core.diagnostics.DeviceFixActions {
        val applied = mutableListOf<tv.own.owntv.core.diagnostics.DeviceFix>()
        var endedAfter = 0
        var allowed = true
        override suspend fun allowed() = allowed
        override suspend fun apply(fix: tv.own.owntv.core.diagnostics.DeviceFix) = start.also { applied += fix }
        override suspend fun ended(fix: tv.own.owntv.core.diagnostics.DeviceFix) = endedAfter-- <= 0
    }

    private val facts = tv.own.owntv.core.diagnostics.DiagnosticTestFacts.healthy
    private fun guide(old: Boolean) = offlineCheck.copy(
        internet = missing, playlist = tv.own.owntv.core.diagnostics.Measured.Value(facts.playlist!!),
        guide = tv.own.owntv.core.diagnostics.Measured.Value(facts.epg!!.copy(programmes = if (old) 0 else 500)),
    )
    private val checkAnswer get() = (fixVm.state.value.status as AskAiStatus.Answered).answer as AskAiAnswer.DeviceCheckResult
    private lateinit var fixVm: AskAiViewModel
    private var pressedAt = 0L
    private var measured = offlineCheck
    private val adult = AskAiScope(1, isKids = false, hasMovies = true, hasSeries = true, hasLive = true)

    private fun fixing(fixes: Fixes, caps: Set<String> = setOf("appControl"), catalog: FakeCatalog = FakeCatalog(scope = adult), log: tv.own.owntv.core.diagnostics.FixLog = tv.own.owntv.core.diagnostics.FixLog { 0L }) {
        fixVm = AskAiViewModel(AskAiSession(FakeEngine(caps = caps), catalog, FakeSubscription()), catalog, { online }, profile, deviceCheck = { measured }, fixes = fixes, fixLog = log, playbackNow = { null }, elapsedMs = { pressedAt })
    }

    @Test
    fun aStepRunsThenTheDeviceIsMeasuredAgain() = runTest(dispatcher) {
        val fixes = Fixes(tv.own.owntv.core.diagnostics.FixStart.STARTED).also { it.endedAfter = 3 }
        fixing(fixes); measured = guide(old = true)
        fixVm.checkDevice(); advanceUntilIdle()
        assertEquals(listOf(tv.own.owntv.core.diagnostics.DeviceFix.REFRESH_GUIDE), checkAnswer.offers)
        val seq = fixVm.state.value.answerSeq
        fixVm.startFix(tv.own.owntv.core.diagnostics.DeviceFix.REFRESH_GUIDE)
        assertEquals(tv.own.owntv.core.diagnostics.DeviceFix.REFRESH_GUIDE, checkAnswer.running)
        fixVm.startFix(tv.own.owntv.core.diagnostics.DeviceFix.REFRESH_GUIDE) // a second press while it runs
        measured = guide(old = false)
        advanceUntilIdle()
        assertEquals(1, fixes.applied.size)
        assertEquals(tv.own.owntv.core.diagnostics.FixVerdict.FIXED, checkAnswer.report?.verdict)
        assertEquals(null, checkAnswer.running)
        assertEquals("the result is a new reply", seq + 1, fixVm.state.value.answerSeq)
    }

    @Test
    fun aStepThatDidNotHelpIsSaidSo_andSupportComesNext() = runTest(dispatcher) {
        fixing(Fixes(tv.own.owntv.core.diagnostics.FixStart.STARTED)); measured = guide(old = true)
        fixVm.checkDevice(); advanceUntilIdle()
        fixVm.startFix(tv.own.owntv.core.diagnostics.DeviceFix.REFRESH_GUIDE); advanceUntilIdle()
        assertEquals(tv.own.owntv.core.diagnostics.FixVerdict.NOT_FIXED, checkAnswer.report?.verdict)
        assertEquals(emptyList<tv.own.owntv.core.diagnostics.DeviceFix>(), checkAnswer.offers)
        assertTrue(checkAnswer.contactSupport)
        fixVm.contactSupport(); advanceUntilIdle()
        assertTrue((fixVm.state.value.status as AskAiStatus.Answered).answer is AskAiAnswer.ContactInfo)
    }

    @Test
    fun whatInterruptsPlaybackAsksFirst_andNoLeavesItAlone() = runTest(dispatcher) {
        var retries = 0
        fixing(Fixes()); fixVm.place = AskAiPlace.PLAYER
        fixVm.fixPlayer = object : tv.own.owntv.core.diagnostics.FixPlayer {
            override val audioTrackCount = 1
            override fun retryPlayback(): Boolean { retries++; return true }
            override fun otherAudioTrack() = false
            override fun settled() = true
        }
        val failed = tv.own.owntv.player.PlaybackFact(
            live = true, endedAgoMs = null, playing = false, buffering = false, playedMs = 0, recentRebuffers = 0, totalRebuffers = 0,
            recentReconnects = 0, totalReconnects = 0, droppedFrames = null, failure = null, failed = true, readout = null,
        )
        val broken = offlineCheck.copy(internet = missing, playback = tv.own.owntv.core.diagnostics.Measured.Value(failed))
        measured = broken
        fixVm.checkDevice(); advanceUntilIdle()
        val retry = tv.own.owntv.core.diagnostics.DeviceFix.RETRY_PLAYBACK
        assertEquals(listOf(retry), checkAnswer.offers)
        fixVm.startFix(retry); advanceUntilIdle()
        assertEquals(retry, checkAnswer.confirming)
        assertEquals(0, retries)
        fixVm.confirmFix(false); advanceUntilIdle()
        assertEquals(null, checkAnswer.confirming)
        assertEquals(0, retries)
        fixVm.startFix(retry); fixVm.confirmFix(true); advanceUntilIdle()
        assertEquals("the second press of a double click", 0, retries)
        assertEquals(retry, checkAnswer.confirming)
        pressedAt += 700; fixVm.confirmFix(true)
        measured = broken.copy(playback = tv.own.owntv.core.diagnostics.Measured.Value(failed.copy(failed = false, playing = true)))
        advanceUntilIdle()
        assertEquals(1, retries)
        assertEquals(tv.own.owntv.core.diagnostics.FixVerdict.FIXED, checkAnswer.report?.verdict)
    }

    @Test
    fun aProfileThatCannotBeReadChangesNothing_alsoNotThePlayer() = runTest(dispatcher) {
        var retries = 0
        val fixes = Fixes()
        fixing(fixes); fixVm.place = AskAiPlace.PLAYER
        fixVm.fixPlayer = object : tv.own.owntv.core.diagnostics.FixPlayer {
            override val audioTrackCount = 1
            override fun retryPlayback(): Boolean { retries++; return true }
            override fun otherAudioTrack() = false
            override fun settled() = true
        }
        measured = offlineCheck.copy(internet = missing, playback = tv.own.owntv.core.diagnostics.Measured.Value(tv.own.owntv.player.PlaybackFact(
            live = true, endedAgoMs = null, playing = false, buffering = false, playedMs = 0, recentRebuffers = 0, totalRebuffers = 0,
            recentReconnects = 0, totalReconnects = 0, droppedFrames = null, failure = null, failed = true, readout = null,
        )))
        fixVm.checkDevice(); advanceUntilIdle()
        fixes.allowed = false
        fixVm.startFix(tv.own.owntv.core.diagnostics.DeviceFix.RETRY_PLAYBACK); pressedAt += 5_000; fixVm.confirmFix(true); advanceUntilIdle()
        assertEquals(0, retries)
        assertEquals(tv.own.owntv.core.diagnostics.FixVerdict.NOT_DONE, checkAnswer.report?.verdict)
        fixVm.checkDevice(); advanceUntilIdle()
        assertTrue("nor is it checked", (fixVm.state.value.status as AskAiStatus.Answered).answer is AskAiAnswer.Action)
    }

    @Test
    fun aSlowServiceCostsTheSteps_neverTheReadings() = runTest(dispatcher) {
        val catalog = FakeCatalog(scope = adult)
        val slow = object : AskAiEngine by FakeEngine() {
            override suspend fun capabilities(): Set<String> { kotlinx.coroutines.delay(30_000); return setOf("appControl") }
        }
        fixVm = AskAiViewModel(AskAiSession(slow, catalog, FakeSubscription()), catalog, { online }, profile,
            deviceCheck = { kotlinx.coroutines.delay(tv.own.owntv.core.diagnostics.DeviceCheckRunner.TOTAL_LIMIT_MS - 1); guide(old = true) }, fixes = Fixes())
        fixVm.checkDevice(); advanceUntilIdle()
        assertEquals(listOf(tv.own.owntv.core.diagnostics.CheckFinding.GUIDE_EMPTY), checkAnswer.findings)
        assertTrue(checkAnswer.offers.isEmpty())
    }

    @Test
    fun onlyOfferedStepsRun_neverForKids_andNoneWithAppControlOff() = runTest(dispatcher) {
        val fixes = Fixes()
        val catalog = FakeCatalog(scope = adult)
        fixing(fixes, catalog = catalog); measured = guide(old = true)
        fixVm.checkDevice(); advanceUntilIdle()
        fixVm.startFix(tv.own.owntv.core.diagnostics.DeviceFix.CLEAR_IMAGES); advanceUntilIdle()
        assertTrue("not offered", fixes.applied.isEmpty())
        catalog.scope = adult.copy(isKids = true) // the profile changed behind the answer
        fixVm.startFix(tv.own.owntv.core.diagnostics.DeviceFix.REFRESH_GUIDE); advanceUntilIdle()
        assertTrue(fixes.applied.isEmpty())
        assertEquals(tv.own.owntv.core.diagnostics.FixVerdict.NOT_DONE, checkAnswer.report?.verdict)
        fixing(fixes, caps = emptySet())
        fixVm.checkDevice(); advanceUntilIdle()
        assertTrue(checkAnswer.offers.isEmpty())
    }

    @Test
    fun aDailyLimitIsNotRetryable() = runTest(dispatcher) {
        val vm = vm(FakeEngine(failure = AskAiEngineException(AskAiProblem.DAILY_LIMIT, retryable = false)))
        vm.ask("one more question please"); advanceUntilIdle()
        assertEquals(AskAiStatus.Failed(AskAiProblem.DAILY_LIMIT, retryable = false), vm.state.value.status)
    }

    @Test
    fun aSwitchedOffServiceIsUnavailable() = runTest(dispatcher) {
        val vm = vm(FakeEngine(failure = AskAiEngineException(AskAiProblem.SERVICE_UNAVAILABLE, retryable = false)))
        vm.ask("anything good tonight"); advanceUntilIdle()
        assertEquals(AskAiStatus.Unavailable(AskAiProblem.SERVICE_UNAVAILABLE), vm.state.value.status)
    }

    @Test
    fun aProfileChangeForgetsTheConversation() = runTest(dispatcher) {
        val engine = FakeEngine(intent = AskAiIntent.Support(SupportArea.OTHER))
        val vm = vm(engine)
        advanceUntilIdle()
        vm.ask("help me please now"); advanceUntilIdle()
        assertTrue(vm.state.value.conversation.isNotEmpty())
        profile.value = 2L; advanceUntilIdle()
        // The conversation is gone; only the reply counter carries on (so the next reply is still spoken once).
        assertEquals(AskAiUiState(answerSeq = 1), vm.state.value)
    }

    @Test
    fun reopeningOverThePlayerStartsAtReady_butKeepsTheConversation() = runTest(dispatcher) {
        val vm = vm(FakeEngine(intent = AskAiIntent.Support(SupportArea.OTHER)))
        advanceUntilIdle()
        vm.ask("help me please now"); advanceUntilIdle()
        assertTrue(vm.state.value.status is AskAiStatus.Answered)
        val turns = vm.state.value.conversation
        vm.onOverlayOpened(); advanceUntilIdle()
        // An earlier answer (e.g. an action already Done) must not act again or close the new opening.
        assertEquals(AskAiStatus.Ready, vm.state.value.status)
        assertEquals(turns, vm.state.value.conversation)
    }

    @Test
    fun theConversationIsBounded() = runTest(dispatcher) {
        val vm = vm(FakeEngine(intent = AskAiIntent.Support(SupportArea.OTHER)))
        repeat(20) { vm.ask("question number $it here"); advanceUntilIdle() }
        assertEquals(12, vm.state.value.conversation.size)
    }

    @Test
    fun moreLikeThisShowsTheRequest_andTryAgainRepeatsIt() = runTest(dispatcher) {
        val seed = movie("Step Brothers", 5)
        val engine = FakeEngine(failure = AskAiEngineException(AskAiProblem.BUSY, retryable = true))
        val vm = vm(engine)
        vm.moreLikeThis(seed); advanceUntilIdle()
        assertEquals(AskAiTurn(AskAiRole.USER, moreLike = "Step Brothers"), vm.state.value.conversation.last())
        engine.failure = null
        engine.intent = AskAiIntent.Discover(listOf(SuggestedTitle("The Dark Knight")))
        vm.retry(); advanceUntilIdle()
        assertEquals(listOf("more like Step Brothers", "more like Step Brothers"), engine.interpreted)
        assertEquals(1, vm.state.value.conversation.count { it.role == AskAiRole.USER })
    }

    @Test
    fun theOpenedCardIsRemembered() = runTest(dispatcher) {
        val vm = vm(FakeEngine())
        vm.onCardOpened(movie("The Hangover", 2))
        assertEquals("movie:1:2", vm.state.value.openedKey)
    }

    @Test
    fun askAiIsNeverARailItem() {
        assertTrue(!MainSection.ASK_AI.isBrowse)
        assertTrue(MainSection.ASK_AI !in MainSection.browseOrderFor(true))
        assertTrue(MainSection.ASK_AI !in MainSection.dynamicVisible(hasLive = true, hasMovies = true, hasSeries = true, favoritesEnabled = true))
    }
    // ------------------------------------------------------------ Ask AI 2.0 Phase 1: app actions

    /** As the in-player Ask AI will: every action can run (so the Yes/No step is exercised). */
    private fun vmAll(engine: FakeEngine, catalog: FakeCatalog = FakeCatalog()) =
        AskAiViewModel(AskAiSession(engine, catalog, FakeSubscription(), runnable = AskAiActionKind.entries.toSet()), catalog, { online }, profile, elapsedMs = { pressedAt })

    private fun lastAction(vm: AskAiViewModel) = (vm.state.value.status as AskAiStatus.Answered).answer as AskAiAnswer.Action

    @Test
    fun anActionThatAsksFirstRunsOnlyAfterYes() = runTest(dispatcher) {
        val vm = vmAll(FakeEngine(caps = setOf("appControl")))
        vm.ask("set a sleep timer for 45 minutes"); advanceUntilIdle()
        assertEquals(AskAiActionOutcome.CONFIRM, lastAction(vm).outcome)
        vm.confirmAction(true)
        assertEquals("the second press of a double click", AskAiActionOutcome.CONFIRM, lastAction(vm).outcome)
        pressedAt += 700
        vm.confirmAction(true)
        assertEquals(AskAiActionOutcome.READY, lastAction(vm).outcome)
        vm.actionRan(true)
        assertEquals(AskAiActionOutcome.DONE, lastAction(vm).outcome)
        // The conversation keeps the final outcome, so coming back never runs it again.
        assertEquals(AskAiActionOutcome.DONE, (vm.state.value.conversation.last().answer as AskAiAnswer.Action).outcome)
    }

    @Test
    fun noCancelsAndAnActionTheAppCannotRunSaysSo() = runTest(dispatcher) {
        val vm = vmAll(FakeEngine(caps = setOf("appControl")))
        vm.ask("cancel the sleep timer"); advanceUntilIdle()
        assertEquals(AskAiActionOutcome.READY, lastAction(vm).outcome)
        vm.actionRan(false)
        assertEquals(AskAiActionOutcome.UNAVAILABLE, lastAction(vm).outcome)
        vm.ask("clear multiscreen"); advanceUntilIdle()
        vm.ask("set a sleep timer for 30 minutes"); advanceUntilIdle()
        vm.confirmAction(false)
        assertEquals(AskAiActionOutcome.CANCELLED, lastAction(vm).outcome)
        // On the Ask AI screen today the sleep timer cannot run: it says so at once and never asks first.
        val screen = vm(FakeEngine(caps = setOf("appControl")))
        screen.ask("set a sleep timer for 30 minutes"); advanceUntilIdle()
        assertEquals(AskAiActionOutcome.UNAVAILABLE, lastAction(screen).outcome)
    }

    @Test
    fun followUpsSendTheEarlierTurns() = runTest(dispatcher) {
        val engine = FakeEngine(intent = AskAiIntent.Discover(listOf(SuggestedTitle("The Dark Knight"))))
        val vm = vm(engine)
        vm.ask("find me an action movie with a great story"); advanceUntilIdle()
        vm.ask("something older than that please"); advanceUntilIdle()
        assertEquals(emptyList<AskAiContextTurn>(), engine.contexts.first())
        val ctx = engine.contexts.last()
        assertEquals(listOf(true, false), ctx.map { it.user })
        assertEquals("find me an action movie with a great story", ctx.first().text)
        assertEquals("showed: The Dark Knight", ctx.last().text)
    }
}
