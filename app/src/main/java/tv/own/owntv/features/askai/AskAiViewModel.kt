package tv.own.owntv.features.askai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * The Ask AI screen's state. The conversation exists only here, in memory: it is never written to disk or logged,
 * and it ends when the profile changes or the app closes (D6). Logs carry outcomes only, never question text.
 */
class AskAiViewModel(
    private val session: AskAiSession,
    private val catalog: AskAiCatalog,
    private val isOnline: () -> Boolean,
    activeProfileId: Flow<Long>,
    private val questionTimeoutMs: Long = 20_000,
    /** Spoken-reply choices on this device (Ask AI 2.0 Phase 2). */
    private val voiceStore: AskAiVoiceStore = InMemoryAskAiVoiceStore(),
    /** The brand's switched-on 2.0 capabilities (service grant); voice needs "voice". */
    private val capabilities: suspend () -> Set<String> = { emptySet() },
    /** The playlist chosen in the top bar: a change starts the conversation over (RI stage 5, see init). */
    activeSource: Flow<Long> = kotlinx.coroutines.flow.emptyFlow(),
    /** Smart Device Diagnostics: measures this device, on the device. Null: this build has none. */
    private val deviceCheck: (suspend () -> tv.own.owntv.core.diagnostics.DeviceCheck)? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(AskAiUiState())
    val state: StateFlow<AskAiUiState> = _state.asStateFlow()

    private var job: Job? = null

    /** The last reply already handed to the speaker: a reply is spoken once, never again on coming back. */
    private var spokenSeq = 0L

    init {
        // A profile change starts over: one profile never sees another's questions or picks.
        activeProfileId.distinctUntilChanged().drop(1).onEach { reset(); session.forgetSubscription() }.launchIn(viewModelScope)
        // RI stage 5: another playlist is another subscription, possibly sold by someone else. The conversation starts
        // over so no answer or support contact of the previous subscription stays on screen.
        activeSource.distinctUntilChanged().drop(1).onEach { reset(); session.forgetSubscription() }.launchIn(viewModelScope)
        voiceStore.settings.onEach { v -> _state.value = _state.value.copy(voice = _state.value.voice.copy(settings = v)) }
            .launchIn(viewModelScope)
    }

    /** Whether the reply numbered [seq] should be spoken now; true once per reply. */
    fun takeSpeakable(seq: Long): Boolean {
        if (seq <= spokenSeq) return false
        spokenSeq = seq // a reply that arrived with voice off is never spoken later
        return _state.value.voice.active
    }

    /** Turning spoken replies on picks Standard Voice (free); Premium AI Voice is always the customer's own choice. */
    fun setVoiceEnabled(on: Boolean) = setVoiceMode(if (on) AskAiVoiceMode.STANDARD else AskAiVoiceMode.TEXT)

    fun setVoiceMode(mode: AskAiVoiceMode) {
        voiceStore.update { it.copy(mode = mode) }
        SafeLog.i(TAG, "ask ai voice mode=${mode.wire}")
    }

    fun setPremiumVoice(voice: AskAiPremiumVoice) = voiceStore.update { it.copy(premiumVoice = voice) }

    fun setHoldOkShortcut(on: Boolean) {
        voiceStore.update { it.copy(holdOkShortcut = on) }
        SafeLog.i(TAG, "ask ai shortcut hold_ok=$on")
    }

    private val _listenRequests = kotlinx.coroutines.flow.MutableStateFlow(0)
    private var listenPending = false
    /** Bumped when the remote's search / voice key asks Ask AI to start listening (the screen opens the microphone). */
    val listenRequests: kotlinx.coroutines.flow.StateFlow<Int> = _listenRequests

    fun requestListening() { listenPending = true; _listenRequests.value += 1 }

    /** True once per request: the screen opens the microphone for it. */
    fun takeListenRequest(): Boolean = listenPending.also { listenPending = false }

    /** Where Premium AI Voice comes from (the Ask AI service), or null. */
    val premiumVoiceSource: AskAiPremiumVoiceSource? get() = session.premiumVoice

    fun setVoiceRate(rate: AskAiVoiceRate) = voiceStore.update { it.copy(rate = rate) }

    /** [name] null: the device's default voice for [language]. */
    fun setVoice(language: String, name: String?) = voiceStore.update {
        it.copy(voices = if (name == null) it.voices - language else it.voices + (language to name))
    }

    private suspend fun refreshVoiceAllowed() {
        val caps = try {
            capabilities()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptySet()
        }
        val allowed = AskAiSpeech.CAPABILITY in caps
        val premium = allowed && AskAiSpeech.PREMIUM_CAPABILITY in caps
        _state.value = _state.value.copy(voice = _state.value.voice.copy(allowed = allowed, premiumAllowed = premium))
    }

    /** The screen opened: show Ready, or why Ask AI cannot be used right now. */
    fun onOpened() {
        if (_state.value.status is AskAiStatus.Thinking) return
        viewModelScope.launch { refreshVoiceAllowed() }
        viewModelScope.launch { refreshPrefs() }
        viewModelScope.launch {
            val problem = availabilityProblem()
            _state.value = _state.value.copy(
                status = when {
                    problem != null -> AskAiStatus.Unavailable(problem)
                    _state.value.status is AskAiStatus.Unavailable -> if (_state.value.conversation.isEmpty()) AskAiStatus.Ready else lastAnswerStatus()
                    else -> _state.value.status
                },
            )
        }
    }

    /**
     * Ask AI opened over the player: every opening starts at Ready (an earlier "Done" must not close it again or
     * run anything), while the conversation stays so a follow-up question still knows what came before.
     */
    fun onOverlayOpened() {
        job?.cancel()
        _state.value = _state.value.copy(status = AskAiStatus.Ready)
        onOpened()
    }

    /** Over the player (Phase 3) the in-player instance sets [AskAiPlace.PLAYER]; the Ask AI screen keeps SCREEN. */
    var place: AskAiPlace = AskAiPlace.SCREEN

    fun ask(question: String) {
        val q = question.trim().take(AskAiEngine.MAX_QUESTION_CHARS)
        if (q.isEmpty()) return
        val turns = (_state.value.conversation + AskAiTurn(AskAiRole.USER, text = q)).takeLast(MAX_TURNS)
        val context = AskAiContext.of(_state.value.conversation)
        _state.value = _state.value.copy(conversation = turns, lastQuestion = q, lastSeed = null)
        val where = place
        if (AskAiCommandRouter.parse(q)?.kind == AskAiActionKind.CHECK_DEVICE) runDeviceCheck()
        else run { scope -> session.ask(q, scope, isOnline(), context, where) }
    }

    /**
     * Checks this device and shows what was measured. Answered entirely on the device: no assistant, no service, and it
     * works offline and without a playlist, which is when it is needed most. Changes nothing.
     */
    fun checkDevice() {
        _state.value = _state.value.copy(lastQuestion = null, lastSeed = null)
        runDeviceCheck()
    }

    private fun runDeviceCheck() = run(needsService = false, timeoutMs = tv.own.owntv.core.diagnostics.DeviceCheckRunner.TOTAL_LIMIT_MS) { scope ->
        val check = deviceCheck
        when {
            scope?.isKids == true -> AskAiAnswer.Action(AskAiAction(AskAiActionKind.CHECK_DEVICE), AskAiActionOutcome.NOT_ALLOWED)
            check == null -> AskAiAnswer.Action(AskAiAction(AskAiActionKind.CHECK_DEVICE), AskAiActionOutcome.UNAVAILABLE)
            else -> check().let { AskAiAnswer.DeviceCheckResult(it, tv.own.owntv.core.diagnostics.DeviceCheckRules.findings(it)) }
        }
    }

    /** The customer answered "Do it?" for an action that asks first. */
    fun confirmAction(yes: Boolean) = setActionOutcome(if (yes) AskAiActionOutcome.READY else AskAiActionOutcome.CANCELLED)

    /** The screen handed a READY action to the app: [ran] false when the app cannot do it from here yet. */
    fun actionRan(ran: Boolean) = setActionOutcome(if (ran) AskAiActionOutcome.DONE else AskAiActionOutcome.UNAVAILABLE)

    /** The playing video has no track in the language asked for (said as such, not "I can't do that"). */
    fun actionNotOffered() = setActionOutcome(AskAiActionOutcome.NOT_OFFERED)

    private fun setActionOutcome(outcome: AskAiActionOutcome) {
        val current = (_state.value.status as? AskAiStatus.Answered)?.answer as? AskAiAnswer.Action ?: return
        val updated = current.copy(outcome = outcome)
        val turns = _state.value.conversation.map { if (it.answer === current) it.copy(answer = updated) else it }
        _state.value = _state.value.copy(conversation = turns, status = AskAiStatus.Answered(updated))
        SafeLog.i(TAG, "ask ai action=${updated.action.kind.wire} outcome=$outcome")
    }

    /** Try the last question again, without repeating it in the conversation. */
    fun retry() {
        session.repeatLastFailed()
        _state.value.lastSeed?.let { seed -> run { scope -> session.moreLikeThis(seed, scope) }; return }
        val q = _state.value.lastQuestion ?: return checkDevice()
        if (AskAiCommandRouter.parse(q)?.kind == AskAiActionKind.CHECK_DEVICE) { runDeviceCheck(); return }
        val context = AskAiContext.of(_state.value.conversation.dropLast(1))
        val where = place
        run { scope -> session.ask(q, scope, isOnline(), context, where) }
    }

    fun moreLikeThis(card: AskAiCard) {
        val turns = (_state.value.conversation + AskAiTurn(AskAiRole.USER, moreLike = card.title)).takeLast(MAX_TURNS)
        _state.value = _state.value.copy(conversation = turns, lastSeed = card)
        run { scope -> session.moreLikeThis(card, scope) }
    }

    /** A card was opened (played or its episodes shown); focus comes back to it. */
    fun onCardOpened(card: AskAiCard) {
        _state.value = _state.value.copy(openedKey = card.key)
    }

    /** Leaves the conversation but stops any question still thinking. */
    fun cancel() {
        job?.cancel()
        if (_state.value.status is AskAiStatus.Thinking) _state.value = _state.value.copy(status = lastAnswerStatus())
    }

    fun reset() {
        job?.cancel()
        session.forgetConversation()
        viewModelScope.launch { refreshPrefs() }
        // Voice choices and the brand switch are not part of the conversation: they survive a profile change.
        _state.value = AskAiUiState(voice = _state.value.voice, answerSeq = _state.value.answerSeq)
    }

    private fun run(block: suspend (AskAiScope) -> AskAiAnswer) =
        run(needsService = true, timeoutMs = questionTimeoutMs) { scope -> block(scope ?: throw AskAiEngineException(AskAiProblem.NO_PLAYLIST, retryable = false)) }

    private fun run(needsService: Boolean, timeoutMs: Long, block: suspend (AskAiScope?) -> AskAiAnswer) {
        job?.cancel()
        _state.value = _state.value.copy(status = AskAiStatus.Thinking)
        job = viewModelScope.launch {
            val started = System.nanoTime()
            val status = try {
                val problem = if (needsService) availabilityProblem() else null
                if (problem != null) {
                    AskAiStatus.Unavailable(problem)
                } else {
                    val scope = catalog.scope()
                    val answer = withTimeout(timeoutMs) { block(scope) }
                    val turns = (_state.value.conversation + AskAiTurn(AskAiRole.ASSISTANT, answer = answer)).takeLast(MAX_TURNS)
                    _state.value = _state.value.copy(conversation = turns, cards = answer.cards)
                    AskAiStatus.Answered(answer)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                AskAiStatus.Failed(AskAiProblem.TIMEOUT, retryable = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AskAiEngineException) {
                if (e.problem in UNAVAILABLE) AskAiStatus.Unavailable(e.problem)
                else AskAiStatus.Failed(e.problem, e.retryable)
            } catch (e: Exception) {
                SafeLog.w(TAG, "ask ai question failed", e)
                AskAiStatus.Failed(AskAiProblem.FAILED, retryable = true)
            }
            _state.value = _state.value.copy(status = status, answerSeq = _state.value.answerSeq + 1)
            SafeLog.i(TAG, "ask ai outcome=${outcomeOf(status)} ms=${(System.nanoTime() - started) / 1_000_000}")
            // On-device picks (no second assistant call): how many and why, never which titles.
            ((status as? AskAiStatus.Answered)?.answer as? AskAiAnswer.Picks)?.cards?.takeIf { c -> c.any { it.why != null } }?.let { c ->
                SafeLog.i(TAG, "ask ai picks local n=${c.size} why=${c.mapNotNull { it.why?.name?.lowercase(java.util.Locale.ROOT) }.joinToString(",")}")
            }
        }
    }

    private suspend fun availabilityProblem(): AskAiProblem? {
        if (!isOnline()) return AskAiProblem.OFFLINE
        val scope = catalog.scope()
        return if (scope == null || !scope.hasAny) AskAiProblem.NO_PLAYLIST else null
    }

    private suspend fun refreshPrefs() {
        val p = try { catalog.preferences() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        _state.value = _state.value.copy(prefs = p)
    }

    /** Ask AI settings of the active profile (Preferences panel). */
    fun setChannelRegion(region: String?) = changePrefs { it.copy(region = region) }

    fun setPersonalized(on: Boolean) = changePrefs { it.copy(personalized = on) }

    fun resetLearned() {
        viewModelScope.launch {
            catalog.resetLearned()
            SafeLog.i(TAG, "ask ai picks memory reset")
        }
    }

    private fun changePrefs(change: (AskAiProfileSettings) -> AskAiProfileSettings) {
        viewModelScope.launch {
            catalog.updatePreferences(change)
            refreshPrefs()
            SafeLog.i(TAG, "ask ai prefs region=${_state.value.prefs?.region ?: "any"} personal=${_state.value.prefs?.personalized}")
        }
    }

    /**
     * "Seen it" / "Not for me" on a pick: remembered for this profile (when personal picks are on), and the card
     * leaves the answer at once.
     */
    fun feedback(card: AskAiCard, kind: AskAiFeedback) {
        viewModelScope.launch { catalog.feedback(card, kind) }
        val answer = (_state.value.status as? AskAiStatus.Answered)?.answer as? AskAiAnswer.Picks ?: return
        val updated = answer.copy(cards = answer.cards.filter { it.key != card.key })
        val turns = _state.value.conversation.map { if (it.answer === answer) it.copy(answer = updated) else it }
        _state.value = _state.value.copy(conversation = turns, cards = updated.cards, status = AskAiStatus.Answered(updated))
        SafeLog.i(TAG, "ask ai pick feedback=${kind.name.lowercase(java.util.Locale.ROOT)} left=${updated.cards.size}")
    }

    private fun lastAnswerStatus(): AskAiStatus =
        _state.value.conversation.lastOrNull { it.answer != null }?.answer?.let { AskAiStatus.Answered(it) } ?: AskAiStatus.Ready

    private fun outcomeOf(s: AskAiStatus): String = when (s) {
        is AskAiStatus.Answered -> s.answer::class.simpleName ?: "answer"
        is AskAiStatus.Failed -> "failed_${s.problem}"
        is AskAiStatus.Unavailable -> "unavailable_${s.problem}"
        AskAiStatus.Ready -> "ready"
        AskAiStatus.Thinking -> "thinking"
    }

    private companion object {
        const val TAG = "AskAi"
        const val MAX_TURNS = 12

        /** Problems that make Ask AI unusable until something outside it changes (no Try again). */
        val UNAVAILABLE = setOf(AskAiProblem.SERVICE_UNAVAILABLE, AskAiProblem.NO_PLAYLIST, AskAiProblem.SUBSCRIPTION_INACTIVE)
    }
}
