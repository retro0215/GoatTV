package tv.own.owntv.features.askai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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
import tv.own.owntv.core.diagnostics.DeviceCheckRules
import tv.own.owntv.core.diagnostics.DeviceCheckRunner
import tv.own.owntv.core.diagnostics.DeviceFix
import tv.own.owntv.core.diagnostics.DeviceFixActions
import tv.own.owntv.core.diagnostics.DeviceFixRules
import tv.own.owntv.core.diagnostics.FixLog
import tv.own.owntv.core.diagnostics.FixPlayer
import tv.own.owntv.core.diagnostics.FixReport
import tv.own.owntv.core.diagnostics.FixStart
import tv.own.owntv.core.diagnostics.FixVerdict
import tv.own.owntv.core.diagnostics.SafeLog
import tv.own.owntv.core.diagnostics.orNull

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
    /** One-click troubleshooting: runs a step of the closed list. Null: this build offers none. */
    private val fixes: DeviceFixActions? = null,
    private val fixLog: FixLog = FixLog(),
    /** What plays at this moment, for judging a step later. */
    private val playbackNow: () -> tv.own.owntv.player.PlaybackFact? = { tv.own.owntv.player.PlaybackHealth.instance?.snapshot() },
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Brand announcements kept on this TV; null: this build has none. */
    private val announcements: AskAiAnnouncementStore? = null,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val hourOfDay: () -> Int = { java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) },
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
        // "Read my latest announcement" asks to hear it, also with spoken replies off; the brand's voice switch still counts.
        val asked = (_state.value.status as? AskAiStatus.Answered)?.answer is AskAiAnswer.Announcement
        return _state.value.voice.active || (asked && _state.value.voice.allowed)
    }

    // ------------------------------------------------------------ brand announcements

    val announcementItems: kotlinx.coroutines.flow.StateFlow<List<AskAiAnnouncement>>? get() = announcements?.items
    private val announcementTries = HashMap<String, Int>()

    /** Answered on the device: works offline, asks no assistant and costs nothing. */
    private fun runReadAnnouncement() = run(needsService = false, timeoutMs = questionTimeoutMs) { scope ->
        val store = announcements
        val profile = catalog.profile()
        when {
            scope == null || scope.isKids -> AskAiAnswer.Action(AskAiAction(AskAiActionKind.READ_ANNOUNCEMENT), AskAiActionOutcome.NOT_ALLOWED)
            store == null || profile == null -> AskAiAnswer.Announcement(null)
            else -> AskAiAnswer.Announcement(AskAiAnnouncementRules.latest(store.items.value, wallClock())?.also { store.markHeard(profile, it.heardKey) })
        }
    }

    /**
     * The announcement to read now without being asked, or null. Everything is read again each time: the profile (never
     * Kids), its own switch and quiet hours, what it already heard, and the brand's voice switch.
     */
    suspend fun nextAnnouncement(): AskAiAnnouncement? = try {
        val store = announcements
        val profile = if (store == null || store.items.value.isEmpty()) null else catalog.profile()
        val prefs = profile?.let { catalog.preferences() }
        val a = if (store == null || profile == null || prefs == null || catalog.scope()?.isKids != false) null
        else AskAiAnnouncementRules.automatic(store.items.value, store.heard(profile), prefs, wallClock(), hourOfDay())
        a?.takeIf { (announcementTries[it.heardKey] ?: 0) < MAX_ANNOUNCEMENT_TRIES && AskAiSpeech.CAPABILITY in capabilities() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** It is being heard: never read by itself again for this profile. */
    suspend fun announcementHeard(a: AskAiAnnouncement) {
        catalog.profile()?.let { announcements?.markHeard(it, a.heardKey) }
        SafeLog.i(TAG, "announcement read")
    }

    /** The voice did not start: tried again later, a few times. */
    fun announcementFailed(a: AskAiAnnouncement) {
        announcementTries[a.heardKey] = (announcementTries[a.heardKey] ?: 0) + 1
        SafeLog.w(TAG, "announcement voice did not start")
    }

    fun setAnnouncements(on: Boolean) = changePrefs { it.copy(announcements = on) }

    fun setQuietHours(q: AskAiQuietHours) = changePrefs { it.copy(quietHours = q) }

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
        when (AskAiCommandRouter.parse(q)?.kind) {
            AskAiActionKind.CHECK_DEVICE -> runDeviceCheck()
            AskAiActionKind.READ_ANNOUNCEMENT -> runReadAnnouncement()
            else -> run { scope -> session.ask(q, scope, isOnline(), context, where) }
        }
    }

    /**
     * Checks this device and shows what was measured. Answered entirely on the device: no assistant, no service, and it
     * works offline and without a playlist, which is when it is needed most. Changes nothing.
     */
    fun checkDevice() {
        _state.value = _state.value.copy(lastQuestion = null, lastSeed = null)
        runDeviceCheck()
    }

    private fun runDeviceCheck() = run(needsService = false, timeoutMs = DeviceCheckRunner.TOTAL_LIMIT_MS + MAY_ACT_LIMIT_MS + 1_000) { scope ->
        val check = deviceCheck
        when {
            // Kids, or a profile whose rules cannot be read
            scope?.isKids == true || fixes?.allowed() == false -> AskAiAnswer.Action(AskAiAction(AskAiActionKind.CHECK_DEVICE), AskAiActionOutcome.NOT_ALLOWED)
            check == null -> AskAiAnswer.Action(AskAiAction(AskAiActionKind.CHECK_DEVICE), AskAiActionOutcome.UNAVAILABLE)
            else -> measured(check())
        }
    }

    /** The video Ask AI is open over, if any: the steps that need it are offered only then. */
    var fixPlayer: FixPlayer? = null

    /** The answer for a check: findings, what may be offered now, and the verdict on a step that was still open. */
    private suspend fun measured(check: tv.own.owntv.core.diagnostics.DeviceCheck, done: FixReport? = null): AskAiAnswer.DeviceCheckResult {
        val report = done ?: fixLog.pending()?.let { FixReport(it.fix, it.finding, DeviceFixRules.verdict(it.fix, it.finding, check, it.sinceMs, it.before)) }
        if (report != null && report.verdict != FixVerdict.NOT_DONE) fixLog.judged(report)
        val fixesOn = fixes != null && mayActSoon()
        val findings = DeviceCheckRules.findings(check)
        val player = fixPlayer
        val plan = DeviceFixRules.plan(findings, check, fixLog, fixesOn, player != null, player?.audioTrackCount ?: 0, screen = !place.playing)
        return AskAiAnswer.DeviceCheckResult(check, findings, plan.offers, plan.contactSupport, report = report)
    }

    /** The brand's switch may need the service. A slow one costs the steps, never the readings: it goes on by itself. */
    private suspend fun mayActSoon(): Boolean {
        val asked = viewModelScope.async { try { session.mayAct() } catch (e: CancellationException) { throw e } catch (e: Exception) { false } }
        return kotlinx.coroutines.withTimeoutOrNull(MAY_ACT_LIMIT_MS) { asked.await() } ?: false
    }

    private var confirmingSince = 0L

    private val checkShown: AskAiAnswer.DeviceCheckResult? get() = (_state.value.status as? AskAiStatus.Answered)?.answer as? AskAiAnswer.DeviceCheckResult

    private fun showCheck(from: AskAiAnswer.DeviceCheckResult, to: AskAiAnswer.DeviceCheckResult, newReply: Boolean = false) {
        val turns = _state.value.conversation.map { if (it.answer === from) it.copy(answer = to) else it }
        val seq = _state.value.answerSeq + if (newReply) 1 else 0
        _state.value = _state.value.copy(conversation = turns, status = AskAiStatus.Answered(to), answerSeq = seq)
    }

    /** The customer pressed a step. Only one that is offered now; one that interrupts or changes something asks first. */
    fun startFix(fix: DeviceFix) {
        val a = checkShown ?: return
        if (a.running != null || fix !in a.offers || fix.opensSettings) return // Settings pages are opened by the screen
        if (fix.confirm) { confirmingSince = elapsedMs(); showCheck(a, a.copy(confirming = fix)) } else runFix(a, fix)
    }

    fun confirmFix(yes: Boolean) {
        val a = checkShown ?: return
        val fix = a.confirming ?: return
        // The second press of a double click is no answer to a question nobody has read yet.
        if (yes && elapsedMs() - confirmingSince < CONFIRM_MIN_MS) return
        if (yes) runFix(a.copy(confirming = null).also { showCheck(a, it) }, fix) else showCheck(a, a.copy(confirming = null))
    }

    private fun runFix(from: AskAiAnswer.DeviceCheckResult, fix: DeviceFix) {
        val check = deviceCheck ?: return
        val finding = DeviceFixRules.findingFor(fix, from.findings, from.check.playback.orNull?.live, fixLog) ?: return
        // The playback the problem was seen on, counted up to now: what it did before the step is no proof for the step.
        val seen = from.check.playback.orNull
        val before = playbackNow()?.takeIf { it.item == seen?.item } ?: seen
        val shown = from.copy(running = fix, report = null)
        showCheck(from, shown)
        job?.cancel()
        job = viewModelScope.launch {
            val next = try {
                // The profile is read again: a step never runs on a Kids profile or one that cannot be read, whatever was on screen.
                val start = if (catalog.scope()?.isKids == true || fixes?.allowed() != true) FixStart.NOT_ALLOWED else {
                    fixLog.started(fix, finding, before)
                    apply(fix)
                }
                SafeLog.i(TAG, "ask ai fix=$fix for=$finding start=$start")
                if (start == FixStart.NOT_ALLOWED || start == FixStart.NOTHING_TO_DO) {
                    fixLog.notDone(fix, finding)
                    shown.copy(running = null, report = FixReport(fix, finding, FixVerdict.NOT_DONE))
                } else {
                    val began = System.nanoTime()
                    settle(fix)
                    val after = withTimeout(DeviceCheckRunner.TOTAL_LIMIT_MS) { check() }
                    measured(after, FixReport(fix, finding, DeviceFixRules.verdict(fix, finding, after, (System.nanoTime() - began) / 1_000_000, before)))
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                shown.copy(running = null, report = FixReport(fix, finding, FixVerdict.CANNOT_TELL))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLog.w(TAG, "ask ai fix failed", e)
                shown.copy(running = null, report = FixReport(fix, finding, FixVerdict.CANNOT_TELL))
            }
            SafeLog.i(TAG, "ask ai fix=$fix verdict=${next.report?.verdict}")
            if (checkShown === shown) showCheck(shown, next, newReply = true)
        }
    }

    private suspend fun apply(fix: DeviceFix): FixStart = when (fix) {
        DeviceFix.RETRY_PLAYBACK -> if (fixPlayer?.retryPlayback() == true) FixStart.STARTED else FixStart.NOTHING_TO_DO
        DeviceFix.OTHER_AUDIO_TRACK -> if (fixPlayer?.otherAudioTrack() == true) FixStart.STARTED else FixStart.NOTHING_TO_DO
        else -> fixes?.apply(fix) ?: FixStart.NOTHING_TO_DO
    }

    /** Gives the step time to show its effect: the player to start (or fail) again, a refresh to end. Then it is measured. */
    private suspend fun settle(fix: DeviceFix) {
        val limit = if (fix.needsPlayer) FIX_PLAYER_LIMIT_MS else FIX_REFRESH_LIMIT_MS
        val ended: suspend () -> Boolean = if (fix.needsPlayer) ({ fixPlayer?.settled() ?: true }) else ({ fixes?.ended(fix) ?: true })
        if (!fix.needsPlayer && fix != DeviceFix.REFRESH_PLAYLIST && fix != DeviceFix.REFRESH_GUIDE) return
        kotlinx.coroutines.delay(if (fix.needsPlayer) FIX_PLAYER_MIN_MS else FIX_POLL_MS)
        kotlinx.coroutines.withTimeoutOrNull(limit) {
            do {
                while (!ended()) kotlinx.coroutines.delay(FIX_POLL_MS)
                // A start that fails again does so within seconds, and after a failure the other player may take over.
                if (fix.needsPlayer) kotlinx.coroutines.delay(FIX_PLAYER_MIN_MS)
            } while (!ended())
        }
    }

    /** The troubleshooting did not solve it: the authorized support contact (or the neutral message). */
    fun contactSupport() {
        _state.value = _state.value.copy(lastQuestion = null, lastSeed = null)
        run(needsService = false, timeoutMs = questionTimeoutMs) { session.supportContact(isOnline()) }
    }

    /** The customer answered "Do it?" for an action that asks first. */
    fun confirmAction(yes: Boolean) {
        if (yes && elapsedMs() - confirmingSince < CONFIRM_MIN_MS) return // as in confirmFix
        setActionOutcome(if (yes) AskAiActionOutcome.READY else AskAiActionOutcome.CANCELLED)
    }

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
        when (AskAiCommandRouter.parse(q)?.kind) {
            AskAiActionKind.CHECK_DEVICE -> return runDeviceCheck()
            AskAiActionKind.READ_ANNOUNCEMENT -> return runReadAnnouncement()
            else -> Unit
        }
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
        // A step already started goes on by itself (a refresh belongs to the app); the next check tells how it went.
        checkShown?.let { if (it.running != null || it.confirming != null) showCheck(it, it.copy(running = null, confirming = null)) }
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
            if (((status as? AskAiStatus.Answered)?.answer as? AskAiAnswer.Action)?.outcome == AskAiActionOutcome.CONFIRM) confirmingSince = elapsedMs()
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
        const val MAX_ANNOUNCEMENT_TRIES = 3
        const val FIX_POLL_MS = 2_000L
        const val MAY_ACT_LIMIT_MS = 3_000L
        const val CONFIRM_MIN_MS = 700L
        const val FIX_PLAYER_MIN_MS = 4_000L
        const val FIX_PLAYER_LIMIT_MS = 25_000L
        const val FIX_REFRESH_LIMIT_MS = 3 * 60_000L

        /** Problems that make Ask AI unusable until something outside it changes (no Try again). */
        val UNAVAILABLE = setOf(AskAiProblem.SERVICE_UNAVAILABLE, AskAiProblem.NO_PLAYLIST, AskAiProblem.SUBSCRIPTION_INACTIVE)
    }
}
