package tv.own.owntv.features.askai

import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import tv.own.owntv.R
import tv.own.owntv.ui.components.FocusableSurface
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.leaveOnVerticalDpad
import tv.own.owntv.ui.theme.OwnTVTheme
import java.util.Date

/** What a card or answer may open. The shell owns playback and navigation; each path re-checks access itself. */
class AskAiActions(
    val onBack: () -> Unit,
    val onPlayMovie: (Long) -> Unit,
    val onOpenSeries: (Long) -> Unit,
    val onPlayChannel: (Long) -> Unit,
    val onOpenSports: () -> Unit,
    val onOpenGuide: () -> Unit,
    val onOpenSearch: (String) -> Unit,
    /**
     * The title's versions for the app's version picker (only those in this customer's playlists), or null when it
     * has one version: Watch now then plays (or opens) the card directly.
     */
    val movieVersions: suspend (Long) -> tv.own.owntv.features.versions.VersionsUi? = { null },
    val seriesVersions: suspend (Long) -> tv.own.owntv.features.versions.VersionsUi? = { null },
    /** The customer chose a film's version in the picker: play it the way the details page does. */
    val onPlayMovieVersion: (tv.own.owntv.features.versions.VersionsUi, tv.own.owntv.features.versions.VersionOption) -> Unit =
        { _, option -> onPlayMovie(option.itemId) },
    /**
     * Ask AI 2.0: run a checked action ([AskAiActionCheck.decide] said READY). False when the app cannot do it from
     * this screen yet; the answer then says so.
     */
    val onAction: (AskAiAction) -> Boolean = { false },
    /** Opens the Settings page a troubleshooting step names ([tv.own.owntv.core.diagnostics.DeviceFix.opensSettings]). */
    val onOpenSettings: (tv.own.owntv.core.diagnostics.DeviceFix) -> Unit = {},
)

private val PanelCorner = RoundedCornerShape(20.dp)
private val ChipCorner = RoundedCornerShape(14.dp)
private val AvailableGreen = Color(0xFF4ADE80)

/**
 * The full-screen assistant (approved concept, 17 Dec 2026, with the universal "Ask AI" name): a header with Home,
 * the conversation and question field on the left, verified cards and their actions on the right. Colors come from
 * the active brand theme ([OwnTVTheme]), so each brand shows its own accent.
 */
@Composable
fun AskAiScreen(
    vm: AskAiViewModel,
    actions: AskAiActions,
    simulated: Boolean,
    modifier: Modifier = Modifier,
) {
    // leaving in any way drops an unused voice-key request, so the microphone cannot open by itself on a later visit
    DisposableEffect(Unit) { onDispose { vm.takeListenRequest() } }
    AskAiPrivacyGate(onLeave = actions.onBack) { AskAiScreenContent(vm, actions, simulated, modifier) }
}

@Composable
private fun AskAiScreenContent(
    vm: AskAiViewModel,
    actions: AskAiActions,
    simulated: Boolean,
    modifier: Modifier,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val colors = OwnTVTheme.colors
    var question by remember { mutableStateOf("") }
    var voiceMissing by remember { mutableStateOf(false) }
    val inputFocus = remember { FocusRequester() }
    val firstCardFocus = remember { FocusRequester() }
    val primaryActionFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) { vm.onOpened() }

    // Ask AI 2.0 Phase 2: replies spoken by the TV's own voice when the brand allows it and the customer turned it on.
    // Any remote key stops speech at once; Back while speaking only stops it (a second Back leaves Ask AI).
    // One speaker for the app (Koin): the voice engine starts once, is warmed when Ask AI opens, and stays warm.
    val speaker: AskAiSpeaker = org.koin.compose.koinInject()
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { speaker.stop() } }
    LaunchedEffect(state.voice.active) { if (state.voice.active) speaker.warmUp() }
    val speaking by speaker.speaking.collectAsStateWithLifecycle()
    var swallowBackUp by remember { mutableStateOf(false) }
    var voicePanel by remember { mutableStateOf(false) }
    val voiceButtonFocus = remember { FocusRequester() }
    var prefsPanel by remember { mutableStateOf(false) }
    val prefsButtonFocus = remember { FocusRequester() }
    val appLocale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val spoken = spokenReply(state.status)
    LaunchedEffect(state.answerSeq) {
        if (state.answerSeq > 0 && spoken != null && vm.takeSpeakable(state.answerSeq)) {
            speakReply(vm, speaker, state, spoken, appLocale)
        }
    }
    BackHandler { if (speaker.speaking.value) speaker.stop() else { vm.cancel(); actions.onBack() } }

    // Watch now on a title with several versions: the app's version picker, the standard one highlighted unless the
    // question asked for 4K / Dolby Vision. One version: plays (or opens) directly, as before.
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var picker by remember { mutableStateOf<Pair<AskAiCard, tv.own.owntv.features.versions.VersionsUi>?>(null) }
    var lookingUp by remember { mutableStateOf(false) }
    val watch: (AskAiCard) -> Unit = { card ->
        speaker.stop()
        vm.onCardOpened(card) // focus comes back to this card from playback, the series page or the picker
        if (card.type == AskAiMediaType.LIVE) {
            primaryAction(card, actions)
        } else if (!lookingUp) {
            lookingUp = true
            scope.launch {
                try {
                    val ui = if (card.type == AskAiMediaType.MOVIE) actions.movieVersions(card.id) else actions.seriesVersions(card.id)
                    if (ui != null && ui.options.size > 1) {
                        picker = card to ui.copy(initialIndex = AskAiVersions.initialIndex(ui.options, card.id, card.wish))
                    } else {
                        primaryAction(card, actions)
                    }
                } finally {
                    lookingUp = false
                }
            }
        }
    }

    val submit: (String) -> Unit = { text ->
        if (text.isNotBlank()) {
            speaker.stop()
            voiceMissing = false
            vm.ask(text)
            question = ""
        }
    }
    val voicePrompt = stringResource(R.string.ask_ai_voice_prompt)
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!spoken.isNullOrBlank()) submit(spoken)
    }
    val startVoice: () -> Unit = {
        speaker.stop() // the microphone must not hear the reply
        // D5: the device's own speech recognizer; no microphone permission and no paid transcription.
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, voicePrompt)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        voiceMissing = try {
            voice.launch(intent); false
        } catch (e: ActivityNotFoundException) {
            true
        }
    }

    // The remote's search / voice key (on remotes that hand it to apps): start listening at once.
    val listenRequest by vm.listenRequests.collectAsStateWithLifecycle()
    LaunchedEffect(listenRequest) { if (vm.takeListenRequest()) { delay(150); startVoice() } }

    // Focus: the question field first; the first card when picks arrive; Try again after a failure.
    val status = state.status
    LaunchedEffect(Unit) { delay(50); runCatching { inputFocus.requestFocus() } }
    LaunchedEffect(status) {
        delay(60)
        val moved = when {
            // An app action with nothing to press (done, cancelled, not possible): back to the question field.
            status is AskAiStatus.Answered && status.answer is AskAiAnswer.Action &&
                (status.answer as AskAiAnswer.Action).outcome != AskAiActionOutcome.CONFIRM -> false
            status is AskAiStatus.Answered && state.cards.isNotEmpty() -> runCatching { firstCardFocus.requestFocus() }.isSuccess
            status is AskAiStatus.Answered || status is AskAiStatus.Failed || status is AskAiStatus.Unavailable ->
                runCatching { primaryActionFocus.requestFocus() }.isSuccess
            else -> false
        }
        // Thinking (the cards are dimmed and not focusable) or nothing to act on: the question field, never the
        // Home button.
        if (!moved) runCatching { inputFocus.requestFocus() }
    }

    Box(modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(horizontal = 20.dp, vertical = 14.dp)
            // The remote's search/voice key starts voice input while Ask AI is open.
            .onPreviewKeyEvent {
                if (swallowBackUp && it.key == Key.Back && it.type == KeyEventType.KeyUp) {
                    swallowBackUp = false
                    return@onPreviewKeyEvent true
                }
                if (speaker.speaking.value && it.type == KeyEventType.KeyDown) {
                    speaker.stop()
                    if (it.key == Key.Back) { swallowBackUp = true; return@onPreviewKeyEvent true }
                }
                if ((it.key == Key.Search || it.key == Key.VoiceAssist) && it.type == KeyEventType.KeyUp) { startVoice(); true } else false
            },
    ) {
        Header(
            simulated = simulated,
            onBack = { speaker.stop(); vm.cancel(); actions.onBack() },
            voice = state.voice,
            speaking = speaking,
            voiceFocus = voiceButtonFocus,
            onVoice = { speaker.stop(); voicePanel = true },
            prefsAvailable = state.prefs != null,
            prefsFocus = prefsButtonFocus,
            onPrefs = { speaker.stop(); prefsPanel = true },
        )
        Spacer(Modifier.height(12.dp))
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            ConversationPanel(
                state = state,
                question = question,
                onQuestionChange = { question = it.take(AskAiEngine.MAX_QUESTION_CHARS) },
                onSubmit = { submit(question) },
                onMic = startVoice,
                voiceMissing = voiceMissing,
                inputFocus = inputFocus,
                modifier = Modifier.weight(0.38f).fillMaxHeight(),
            )
            ResultsPanel(
                state = state,
                actions = actions,
                onAsk = submit,
                onRetry = vm::retry,
                onCheckDevice = { speaker.stop(); vm.checkDevice() },
                onFix = { fix -> speaker.stop(); if (fix.opensSettings) actions.onOpenSettings(fix) else vm.startFix(fix) },
                onConfirmFix = vm::confirmFix,
                onContactSupport = { speaker.stop(); vm.contactSupport() },
                onMoreLikeThis = vm::moreLikeThis,
                onFeedback = vm::feedback,
                onConfirmAction = vm::confirmAction,
                onActionRan = vm::actionRan,
                open = watch,
                firstCardFocus = firstCardFocus,
                primaryActionFocus = primaryActionFocus,
                modifier = Modifier.weight(0.62f).fillMaxHeight(),
            )
        }
    }
    val prefs = state.prefs
    if (prefsPanel && prefs != null) {
        AskAiPrefsPanel(
            prefs = prefs,
            onRegion = vm::setChannelRegion,
            onPersonalized = vm::setPersonalized,
            onReset = vm::resetLearned,
            onAnnouncements = vm::setAnnouncements,
            onQuietHours = vm::setQuietHours,
            returnFocus = prefsButtonFocus,
            onDismiss = { prefsPanel = false },
        )
    }
    if (voicePanel) {
        AskAiVoicePanel(
            voice = state.voice,
            speaker = speaker,
            onMode = vm::setVoiceMode,
            onPremiumVoice = vm::setPremiumVoice,
            onHoldOk = vm::setHoldOkShortcut,
            premiumSource = vm.premiumVoiceSource,
            onRate = vm::setVoiceRate,
            onVoice = vm::setVoice,
            returnFocus = voiceButtonFocus,
            onDismiss = { voicePanel = false },
        )
    }
    picker?.let { (card, ui) ->
        tv.own.owntv.features.versions.VersionPicker(
            options = ui.options,
            initialIndex = ui.initialIndex,
            returnFocusFor = { firstCardFocus },
            onChoose = { option ->
                picker = null
                if (card.type == AskAiMediaType.MOVIE) actions.onPlayMovieVersion(ui, option) else actions.onOpenSeries(option.itemId)
            },
            onDismiss = { picker = null },
        )
    }
    }
}

// ---------------------------------------------------------------- header

@Composable
private fun Header(
    simulated: Boolean,
    onBack: () -> Unit,
    voice: AskAiVoiceUi,
    speaking: Boolean,
    voiceFocus: FocusRequester,
    onVoice: () -> Unit,
    prefsAvailable: Boolean,
    prefsFocus: FocusRequester,
    onPrefs: () -> Unit,
) {
    val colors = OwnTVTheme.colors
    Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
        FocusableSurface(
            onClick = onBack,
            shape = ChipCorner,
            focusedContainerColor = colors.primaryContainer,
            unfocusedContainerColor = colors.surfaceContainer.copy(alpha = 0.7f),
        ) { focused ->
            val fg = if (focused) colors.onPrimaryContainer else colors.onSurface
            Row(Modifier.padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OwnTVIcon(icon = OwnTVIcon.BACK, tint = fg, modifier = Modifier.size(16.dp))
                Text(stringResource(R.string.ask_ai_back_home), style = MaterialTheme.typography.labelLarge, color = fg, fontWeight = FontWeight.SemiBold)
            }
        }
        Spacer(Modifier.width(18.dp))
        Sparkle(color = colors.primary, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.ask_ai_name), style = MaterialTheme.typography.headlineSmall, color = colors.onSurface, fontWeight = FontWeight.Bold)
        if (simulated) {
            Spacer(Modifier.width(12.dp))
            Box(Modifier.clip(ChipCorner).background(colors.tertiaryContainer).padding(horizontal = 8.dp, vertical = 3.dp)) {
                Text(stringResource(R.string.ask_ai_simulated_badge), style = MaterialTheme.typography.labelSmall, color = colors.onTertiaryContainer)
            }
        }
        Spacer(Modifier.weight(1f))
        if (prefsAvailable) {
            FocusableSurface(
                onClick = onPrefs,
                modifier = Modifier.focusRequester(prefsFocus),
                shape = ChipCorner,
                focusedContainerColor = colors.primaryContainer,
                unfocusedContainerColor = colors.surfaceContainer.copy(alpha = 0.7f),
            ) { focused ->
                val fg = if (focused) colors.onPrimaryContainer else colors.onSurface
                Row(Modifier.padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OwnTVIcon(icon = OwnTVIcon.SETTINGS, tint = fg, modifier = Modifier.size(16.dp))
                    Text(stringResource(R.string.ask_ai_prefs_chip), style = MaterialTheme.typography.labelLarge, color = fg, fontWeight = FontWeight.SemiBold)
                }
            }
            Spacer(Modifier.width(14.dp))
        }
        if (voice.allowed) {
            FocusableSurface(
                onClick = onVoice,
                modifier = Modifier.focusRequester(voiceFocus),
                shape = ChipCorner,
                focusedContainerColor = colors.primaryContainer,
                unfocusedContainerColor = colors.surfaceContainer.copy(alpha = 0.7f),
            ) { focused ->
                val fg = if (focused) colors.onPrimaryContainer else colors.onSurface
                Row(Modifier.padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OwnTVIcon(icon = OwnTVIcon.AUDIO, tint = if (voice.active) colors.primary else fg, modifier = Modifier.size(16.dp))
                    Text(
                        stringResource(
                            when {
                                speaking -> R.string.ask_ai_voice_speaking
                                voice.active -> R.string.ask_ai_voice_chip_on
                                else -> R.string.ask_ai_voice_chip_off
                            },
                        ),
                        style = MaterialTheme.typography.labelLarge, color = fg, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
        }
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant, fontWeight = FontWeight.SemiBold)
        Box(Modifier.padding(horizontal = 14.dp).width(1.dp).height(22.dp).background(colors.outlineVariant))
        Clock()
    }
}

@Composable
private fun Clock() {
    val colors = OwnTVTheme.colors
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(15_000); now = System.currentTimeMillis() } }
    val text = remember(now) { DateFormat.getTimeFormat(context).format(Date(now)) }
    Box(Modifier.clip(ChipCorner).background(colors.surfaceContainer.copy(alpha = 0.7f)).padding(horizontal = 14.dp, vertical = 7.dp)) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
    }
}

/** The four-point sparkle of the design, drawn in the brand accent. */
@Composable
internal fun Sparkle(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val c = Offset(w / 2, h / 2)
        val path = Path().apply {
            moveTo(c.x, 0f)
            quadraticTo(c.x + w * 0.08f, c.y - h * 0.08f, w, c.y)
            quadraticTo(c.x + w * 0.08f, c.y + h * 0.08f, c.x, h)
            quadraticTo(c.x - w * 0.08f, c.y + h * 0.08f, 0f, c.y)
            quadraticTo(c.x - w * 0.08f, c.y - h * 0.08f, c.x, 0f)
            close()
        }
        drawPath(path, color)
    }
}

// ---------------------------------------------------------------- left: conversation and input

@Composable
private fun ConversationPanel(
    state: AskAiUiState,
    question: String,
    onQuestionChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onMic: () -> Unit,
    voiceMissing: Boolean,
    inputFocus: FocusRequester,
    modifier: Modifier,
) {
    val colors = OwnTVTheme.colors
    val listState = rememberLazyListState()
    LaunchedEffect(state.conversation.size, state.status) {
        val last = state.conversation.size + (if (state.status is AskAiStatus.Thinking) 1 else 0) - 1
        if (last >= 0) listState.animateScrollToItem(last)
    }
    Column(
        modifier
            .clip(PanelCorner)
            .background(colors.surfaceContainerLow)
            .padding(16.dp),
    ) {
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(state.conversation) { _, turn -> TurnBubble(turn) }
            if (state.status is AskAiStatus.Thinking) item { ThinkingBubble() }
        }
        Spacer(Modifier.height(12.dp))
        QuestionField(question, onQuestionChange, onSubmit, onMic, inputFocus)
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(if (voiceMissing) R.string.ask_ai_voice_unavailable else R.string.ask_ai_input_hint),
            style = MaterialTheme.typography.labelSmall,
            color = if (voiceMissing) colors.tertiary else colors.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
            maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TurnBubble(turn: AskAiTurn) {
    val colors = OwnTVTheme.colors
    if (turn.role == AskAiRole.USER) {
        Column(Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.ask_ai_you), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Box(Modifier.clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainerHigh).padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(turn.moreLike?.let { stringResource(R.string.ask_ai_more_like_turn, it) } ?: turn.text.orEmpty(), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            }
        }
    } else {
        Row(Modifier.fillMaxWidth()) {
            Sparkle(colors.primary, Modifier.padding(top = 2.dp).size(16.dp))
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier.clip(RoundedCornerShape(16.dp)).background(colors.primaryContainer.copy(alpha = 0.35f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(answerSummary(turn.answer), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            }
        }
    }
}

@Composable
private fun ThinkingBubble() {
    val colors = OwnTVTheme.colors
    var dots by remember { mutableIntStateOf(1) }
    LaunchedEffect(Unit) { while (true) { delay(400); dots = dots % 3 + 1 } }
    // Real assistant answers usually take 1–4 s; past 6 s the customer is told it is still working (R3).
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(SLOW_ANSWER_MS); slow = true }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Sparkle(colors.primary.copy(alpha = 0.4f + 0.2f * dots), Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.ask_ai_thinking), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        if (slow) {
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.ask_ai_thinking_long), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
    }
}

private const val SLOW_ANSWER_MS = 6_000L

/**
 * A text answer that may be taller than the panel. When it fits it is centered and not focusable, as before. When it does
 * not, it takes focus and up/down scroll it; at either end the key moves focus on, so the remote is never trapped.
 */
@Composable
internal fun ScrollingAnswer(key: Any, content: @Composable ColumnScope.() -> Unit) {
    val colors = OwnTVTheme.colors
    val scroll = remember(key) { ScrollState(0) }
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }
    val overflows = scroll.maxValue in 1 until Int.MAX_VALUE
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .then(if (focused && overflows) Modifier.border(2.dp, colors.primary, PanelCorner) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent {
                val by = when (it.key) {
                    Key.DirectionDown -> answerScrollStep(scroll.value, scroll.maxValue, scroll.viewportSize, down = true)
                    Key.DirectionUp -> answerScrollStep(scroll.value, scroll.maxValue, scroll.viewportSize, down = false)
                    else -> 0
                }
                if (by != 0 && it.type == KeyEventType.KeyDown) scope.launch { scroll.animateScrollBy(by.toFloat()) }
                by != 0
            }
            .focusable(overflows),
    ) {
        val height = maxHeight
        Column(
            Modifier.fillMaxWidth().verticalScroll(scroll).heightIn(min = height).padding(if (overflows) 10.dp else 0.dp),
            verticalArrangement = Arrangement.Center, content = content,
        )
    }
}

/** Pixels one key press scrolls a tall answer; 0 at the end of the text (or when all of it fits): the key moves focus on. */
internal fun answerScrollStep(value: Int, max: Int, viewport: Int, down: Boolean): Int {
    if (max !in 1 until Int.MAX_VALUE || viewport <= 0) return 0
    val step = (viewport * 2 / 3).coerceAtLeast(1)
    return if (down) step.coerceAtMost(max - value) else -step.coerceAtMost(value)
}

/** Steps from the help articles, or the no-fix message, then the brand's support contact when there is one. */
@Composable
private fun SupportPanel(a: AskAiAnswer.Support, onCheckDevice: () -> Unit, focus: FocusRequester) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) { SupportText(a) }
        Spacer(Modifier.height(14.dp))
        ActionButton(stringResource(R.string.ask_ai_check_button), primary = false, onClick = onCheckDevice, modifier = Modifier.focusRequester(focus))
    }
}

@Composable
private fun SupportText(a: AskAiAnswer.Support) {
    val colors = OwnTVTheme.colors
    ScrollingAnswer(a) {
        Sparkle(colors.primary, Modifier.size(32.dp))
        Spacer(Modifier.height(14.dp))
        if (a.steps != null) {
            Text(stringResource(R.string.ask_ai_support_steps), style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
            Spacer(Modifier.height(10.dp))
            Text(a.steps, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
        } else if (!a.available) {
            Text(stringResource(R.string.ask_ai_support_off), style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.ask_ai_support_off_more), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
        } else {
            Text(
                stringResource(if (a.contact != null) R.string.ask_ai_support_no_article else R.string.ask_ai_support_soon),
                style = MaterialTheme.typography.titleLarge, color = colors.onSurface,
            )
        }
        a.contact?.let { c ->
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.ask_ai_support_contact, c.label), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            ContactMethods(c)
        }
        // Help with this question needed the seller's contact, but who sold this subscription could not be verified.
        if (a.contact == null && a.neutralContact && a.steps != null) {
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(if (a.technicalContact) R.string.ask_ai_contact_neutral_technical else R.string.ask_ai_contact_neutral),
                style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant,
            )
        }
    }
}

/**
 * The verified contact's methods (only those configured, in a fixed order) and its renewal instructions. Display only:
 * nothing here is focusable, so D-pad focus moves past the card (to the question field or the answer's buttons).
 */
@Composable
private fun ContactMethods(c: SupportContact) {
    val colors = OwnTVTheme.colors
    c.methods.forEach { (method, value) ->
        Spacer(Modifier.height(6.dp))
        Text(stringResource(contactMethodLabel(method), value), style = MaterialTheme.typography.bodyLarge, color = colors.primary)
    }
    c.renewal?.let {
        Spacer(Modifier.height(10.dp))
        Text(stringResource(R.string.ask_ai_contact_renewal, it), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
    }
}

/**
 * RI stage 5: who to contact, how to renew or upgrade. The contact is the one the service verified for this
 * subscription; without one, the neutral message. A renewal answer also shows the provider-checked subscription.
 */
@Composable
private fun ContactInfoPanel(a: AskAiAnswer.ContactInfo) {
    val colors = OwnTVTheme.colors
    val now = System.currentTimeMillis()
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
        Text(stringResource(contactTitle(a.topic)), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        a.status?.takeIf { it !is SubscriptionStatus.NoPlaylist }?.let { st ->
            Text(subscriptionSentence(st, now), style = MaterialTheme.typography.titleLarge, color = colors.onSurface, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(14.dp))
        }
        val c = a.contact
        if (c != null) {
            Box(Modifier.clip(ChipCorner).background(colors.surfaceContainerHigh).padding(horizontal = 18.dp, vertical = 14.dp)) {
                Column {
                    Text(stringResource(R.string.ask_ai_contact_who, c.label), style = MaterialTheme.typography.titleMedium, color = colors.onSurface, fontWeight = FontWeight.SemiBold)
                    ContactMethods(c)
                }
            }
        } else {
            Text(stringResource(R.string.ask_ai_contact_neutral), style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
        }
        Spacer(Modifier.height(14.dp))
        Text(
            stringResource(if (a.topic == SubscriptionTopic.UPGRADE) R.string.ask_ai_contact_upgrade_note else R.string.ask_ai_contact_no_charge),
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
        )
    }
}

private fun contactTitle(topic: SubscriptionTopic): Int = when (topic) {
    SubscriptionTopic.RENEW -> R.string.ask_ai_contact_title_renew
    SubscriptionTopic.UPGRADE -> R.string.ask_ai_contact_title_upgrade
    else -> R.string.ask_ai_contact_title_contact
}

/**
 * Two-stage TV field (as [tv.own.owntv.ui.components.OwnTVTextField]): focus highlights it, OK starts typing, the
 * keyboard's Send/Done asks. A microphone button sits at its start, as in the design.
 */
@Composable
internal fun QuestionField(
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onMic: () -> Unit,
    focus: FocusRequester,
) {
    val colors = OwnTVTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val fieldFocused by interaction.collectIsFocusedAsState()
    var editing by remember { mutableStateOf(false) }
    val innerFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val shape = RoundedCornerShape(26.dp)
    val active = fieldFocused || editing
    LaunchedEffect(editing) {
        if (editing) { runCatching { innerFocus.requestFocus() }; keyboard?.show() }
    }
    fun finish(send: Boolean) {
        editing = false
        keyboard?.hide()
        runCatching { focus.requestFocus() }
        if (send) onSubmit()
    }
    Row(
        Modifier.fillMaxWidth().height(56.dp).clip(shape).background(colors.surfaceContainerHigh)
            .border(if (active) 2.dp else 1.dp, if (active) colors.focusBorder else colors.outlineVariant, shape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val micLabel = stringResource(R.string.ask_ai_mic)
        FocusableSurface(
            onClick = onMic,
            modifier = Modifier.padding(start = 6.dp).size(44.dp).semantics { contentDescription = micLabel },
            shape = RoundedCornerShape(22.dp),
            focusedContainerColor = colors.primary,
            unfocusedContainerColor = Color.Transparent,
        ) { focused ->
            MicIcon(if (focused) colors.onPrimary else colors.primary, Modifier.size(22.dp))
        }
        Box(
            Modifier.weight(1f).fillMaxHeight().focusRequester(focus)
                .clickable(interactionSource = interaction, indication = null) { editing = true },
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { finish(send = true) }, onDone = { finish(send = true) }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                    .focusRequester(innerFocus)
                    .focusProperties { canFocus = editing }
                    .onFocusChanged { if (editing && !it.isFocused) editing = false }
                    .leaveOnVerticalDpad { direction ->
                        finish(send = false)
                        focusManager.moveFocus(direction)
                    }
                    .onPreviewKeyEvent {
                        if (it.key == Key.Back) {
                            if (it.type == KeyEventType.KeyUp) finish(send = false)
                            true
                        } else false
                    },
                decorationBox = { inner ->
                    Box(Modifier.fillMaxWidth()) {
                        if (value.isEmpty()) {
                            Text(stringResource(R.string.ask_ai_input_placeholder), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        inner()
                    }
                },
            )
        }
        if (value.isNotBlank()) {
            val sendLabel = stringResource(R.string.ask_ai_send)
            FocusableSurface(
                onClick = { finish(send = true) },
                modifier = Modifier.padding(end = 6.dp).semantics { contentDescription = sendLabel },
                shape = RoundedCornerShape(22.dp),
                focusedContainerColor = colors.primary,
                unfocusedContainerColor = colors.primaryContainer,
            ) { focused ->
                Text(sendLabel, style = MaterialTheme.typography.labelLarge, color = if (focused) colors.onPrimary else colors.onPrimaryContainer, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
            }
        }
    }
}

@Composable
internal fun MicIcon(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val s = size.minDimension / 24f
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = 2f * s, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawRoundRect(color, topLeft = Offset(9f * s, 3f * s), size = androidx.compose.ui.geometry.Size(6f * s, 11f * s), cornerRadius = androidx.compose.ui.geometry.CornerRadius(3f * s), style = stroke)
        val arc = Path().apply {
            moveTo(5.5f * s, 11f * s)
            cubicTo(5.5f * s, 18f * s, 18.5f * s, 18f * s, 18.5f * s, 11f * s)
        }
        drawPath(arc, color, style = stroke)
        drawLine(color, Offset(12f * s, 17.5f * s), Offset(12f * s, 21f * s), strokeWidth = 2f * s, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

// ---------------------------------------------------------------- right: results

@Composable
private fun ResultsPanel(
    state: AskAiUiState,
    actions: AskAiActions,
    onAsk: (String) -> Unit,
    onRetry: () -> Unit,
    onCheckDevice: () -> Unit,
    onFix: (tv.own.owntv.core.diagnostics.DeviceFix) -> Unit,
    onConfirmFix: (Boolean) -> Unit,
    onContactSupport: () -> Unit,
    onMoreLikeThis: (AskAiCard) -> Unit,
    onFeedback: (AskAiCard, AskAiFeedback) -> Unit,
    onConfirmAction: (Boolean) -> Unit,
    onActionRan: (Boolean) -> Unit,
    open: (AskAiCard) -> Unit,
    firstCardFocus: FocusRequester,
    primaryActionFocus: FocusRequester,
    modifier: Modifier,
) {
    val focusKey = state.openedKey
    val colors = OwnTVTheme.colors
    Box(modifier.clip(PanelCorner).background(colors.surfaceContainerLow.copy(alpha = 0.6f)).padding(18.dp).focusGroup()) {
        when (val s = state.status) {
            AskAiStatus.Ready -> Welcome(onAsk)
            AskAiStatus.Thinking -> if (state.cards.isNotEmpty()) CardsAndActions(state.cards, open, onMoreLikeThis, firstCardFocus, focusKey, dimmed = true)
                else Centered { ThinkingBubble() }
            is AskAiStatus.Unavailable -> Message(
                text = stringResource(problemText(s.problem)),
                button = stringResource(R.string.ask_ai_open_search) to { actions.onOpenSearch(state.lastQuestion.orEmpty()) },
                focus = primaryActionFocus,
                // The check works without the assistant, the internet or a playlist.
                second = stringResource(R.string.ask_ai_check_button) to onCheckDevice,
            )
            is AskAiStatus.Failed -> Message(
                text = stringResource(problemText(s.problem)),
                button = if (s.retryable) stringResource(R.string.ask_ai_try_again) to onRetry
                else stringResource(R.string.ask_ai_open_search) to { actions.onOpenSearch(state.lastQuestion.orEmpty()) },
                focus = primaryActionFocus,
            )
            is AskAiStatus.Answered -> when (val a = s.answer) {
                is AskAiAnswer.Subscription -> SubscriptionPanel(a.topic, a.status)
                is AskAiAnswer.ContactInfo -> ContactInfoPanel(a)
                is AskAiAnswer.Sports -> Message(stringResource(R.string.ask_ai_sports), stringResource(R.string.ask_ai_open_sports) to actions.onOpenSports, primaryActionFocus)
                AskAiAnswer.LiveGuide -> Message(stringResource(R.string.ask_ai_live_guide), stringResource(R.string.ask_ai_open_guide) to actions.onOpenGuide, primaryActionFocus)
                is AskAiAnswer.Support -> SupportPanel(a, onCheckDevice, primaryActionFocus)
                is AskAiAnswer.DeviceCheckResult -> DeviceCheckPanel(
                    a, onAgain = onCheckDevice, onSpeedTest = { actions.onAction(AskAiAction(AskAiActionKind.RUN_DIAGNOSTICS)) }, focus = primaryActionFocus,
                    onFix = onFix, onConfirm = onConfirmFix, onContactSupport = onContactSupport,
                )
                is AskAiAnswer.Announcement -> Message(answerSummary(a), null, primaryActionFocus)
                is AskAiAnswer.Action -> ActionPanel(a, actions, onConfirmAction, onActionRan, primaryActionFocus)
                is AskAiAnswer.NothingFound, is AskAiAnswer.Unsupported -> Message(
                    answerSummary(a),
                    // A refused request (unsafe, or not for this profile) never suggests searching for the same thing.
                    if (a is AskAiAnswer.Unsupported && a.reason == UnsupportedReason.UNSAFE) null
                    else stringResource(R.string.ask_ai_open_search) to { actions.onOpenSearch(state.lastQuestion.orEmpty()) },
                    primaryActionFocus,
                )
                else -> Column(Modifier.fillMaxSize()) {
                    if (a is AskAiAnswer.RecentlyAdded) {
                        Text(stringResource(R.string.ask_ai_recent_note), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                    }
                    // Picks made on the device take "Seen it" / "Not for me" (remembered for this profile).
                    val feedback = if (a is AskAiAnswer.Picks && a.cards.any { it.why != null }) onFeedback else null
                    CardsAndActions(state.cards, open, onMoreLikeThis, firstCardFocus, focusKey, dimmed = false, onFeedback = feedback)
                }
            }
        }
    }
}

/**
 * An app action: asks first when it must, runs once when ready (the outcome is then DONE, so coming back to Ask AI
 * never runs it again), and otherwise says why it cannot run.
 */
@Composable
private fun ActionPanel(
    a: AskAiAnswer.Action,
    actions: AskAiActions,
    onConfirm: (Boolean) -> Unit,
    onRan: (Boolean) -> Unit,
    focus: FocusRequester,
) {
    if (a.outcome == AskAiActionOutcome.READY) {
        LaunchedEffect(a) { onRan(actions.onAction(a.action)) }
    }
    if (a.outcome != AskAiActionOutcome.CONFIRM) {
        Message(actionSentence(a), button = null, focus = focus)
        return
    }
    val colors = OwnTVTheme.colors
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
        Sparkle(colors.primary, Modifier.size(32.dp))
        Spacer(Modifier.height(14.dp))
        Text(actionSentence(a), style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton(stringResource(R.string.ask_ai_action_yes), primary = true, onClick = { onConfirm(true) }, modifier = Modifier.focusRequester(focus))
            ActionButton(stringResource(R.string.ask_ai_action_no), primary = false, onClick = { onConfirm(false) })
        }
    }
}

@Composable
internal fun actionSentence(a: AskAiAnswer.Action): String = when (a.outcome) {
    AskAiActionOutcome.CONFIRM -> when (a.action.kind) {
        AskAiActionKind.MULTISCREEN_CLEAR -> stringResource(R.string.ask_ai_action_confirm_multiscreen_clear)
        AskAiActionKind.SLEEP_TIMER -> pluralStringResource(R.plurals.ask_ai_action_confirm_sleep, a.action.minutes ?: 0, a.action.minutes ?: 0)
        else -> stringResource(R.string.ask_ai_action_confirm)
    }
    AskAiActionOutcome.READY -> stringResource(R.string.ask_ai_action_working)
    AskAiActionOutcome.DONE -> stringResource(R.string.ask_ai_action_done)
    AskAiActionOutcome.CANCELLED -> stringResource(R.string.ask_ai_action_cancelled)
    AskAiActionOutcome.NOT_ALLOWED -> stringResource(R.string.ask_ai_action_not_allowed)
    AskAiActionOutcome.NEEDS_PLAYBACK -> stringResource(R.string.ask_ai_action_needs_playback)
    AskAiActionOutcome.UNAVAILABLE -> stringResource(R.string.ask_ai_action_unavailable)
    AskAiActionOutcome.NOT_OFFERED -> stringResource(R.string.ask_ai_action_not_offered)
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun Welcome(onAsk: (String) -> Unit) {
    val colors = OwnTVTheme.colors
    val examples = listOf(
        stringResource(R.string.ask_ai_example_action),
        stringResource(R.string.ask_ai_example_new),
        stringResource(R.string.ask_ai_example_subscription),
        stringResource(R.string.ask_ai_example_funny),
    )
    val firstExample = remember { FocusRequester() }
    Column(
        // Entering from the question field lands on the first example, not on whichever is nearest.
        Modifier.fillMaxSize().focusProperties { onEnter = { runCatching { firstExample.requestFocus() } } }.focusGroup(),
        verticalArrangement = Arrangement.Center,
    ) {
        Sparkle(colors.primary, Modifier.size(40.dp))
        Spacer(Modifier.height(14.dp))
        Text(stringResource(R.string.ask_ai_welcome_title), style = MaterialTheme.typography.headlineSmall, color = colors.onSurface, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.ask_ai_welcome_body, stringResource(R.string.app_name)), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(20.dp))
        examples.forEachIndexed { i, example ->
            FocusableSurface(
                onClick = { onAsk(example) },
                modifier = Modifier.padding(bottom = 10.dp).widthIn(max = 460.dp)
                    .then(if (i == 0) Modifier.focusRequester(firstExample) else Modifier),
                shape = ChipCorner,
                focusedContainerColor = colors.primaryContainer,
                unfocusedContainerColor = colors.surfaceContainerHigh,
                contentAlignment = Alignment.CenterStart,
            ) { focused ->
                Text(stringResource(R.string.ask_ai_example_quoted, example), style = MaterialTheme.typography.bodyLarge, color = if (focused) colors.onPrimaryContainer else colors.onSurface, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
            }
        }
    }
}

@Composable
private fun Message(text: String, button: Pair<String, () -> Unit>?, focus: FocusRequester, second: Pair<String, () -> Unit>? = null) {
    val colors = OwnTVTheme.colors
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
        Sparkle(colors.primary, Modifier.size(32.dp))
        Spacer(Modifier.height(14.dp))
        Text(text, style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
        if (button != null) {
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton(button.first, primary = true, onClick = button.second, modifier = Modifier.focusRequester(focus))
                if (second != null) ActionButton(second.first, primary = false, onClick = second.second)
            }
        }
    }
}

@Composable
private fun CardsAndActions(
    cards: List<AskAiCard>,
    open: (AskAiCard) -> Unit,
    onMoreLikeThis: (AskAiCard) -> Unit,
    firstCardFocus: FocusRequester,
    focusKey: String?,
    dimmed: Boolean,
    onFeedback: ((AskAiCard, AskAiFeedback) -> Unit)? = null,
) {
    // Back from playback or episodes: focus returns to the card that was opened.
    val start = cards.indexOfFirst { it.key == focusKey }.coerceAtLeast(0)
    var selected by remember(cards) { mutableIntStateOf(start) }
    val cardFocus = remember(cards) { List(cards.size) { FocusRequester() } }
    val rowState = rememberLazyListState(initialFirstVisibleItemIndex = start)
    val card = cards.getOrNull(selected) ?: return
    Column(Modifier.fillMaxSize().then(if (dimmed) Modifier.focusProperties { canFocus = false } else Modifier)) {
        LazyRow(Modifier.weight(1f).fillMaxWidth(), state = rowState, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(cards, key = { _, c -> c.key }) { i, c ->
                AskAiCardView(
                    card = c,
                    onClick = { open(c) },
                    onFocused = { selected = i },
                    modifier = Modifier
                        .focusRequester(cardFocus[i])
                        .then(if (i == start) Modifier.focusRequester(firstCardFocus) else Modifier),
                    dimmed = dimmed,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        // Up from an action goes back to the card it acts on, not to whichever card is nearest.
        val upToCard = Modifier.focusProperties { up = cardFocus.getOrNull(selected) ?: FocusRequester.Default }
        // Four buttons with "Seen it" / "Not for me": each as wide as its words, so all four fit beside the cards.
        val compact = onFeedback != null && card.type != AskAiMediaType.LIVE
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally)) {
            ActionButton(
                text = stringResource(if (card.type == AskAiMediaType.SERIES) R.string.ask_ai_open_series else R.string.ask_ai_watch_now),
                primary = true,
                icon = OwnTVIcon.PLAY,
                onClick = { open(card) },
                modifier = upToCard,
                compact = compact,
            )
            if (card.type != AskAiMediaType.LIVE) {
                ActionButton(stringResource(R.string.ask_ai_more_like_this), primary = false, onClick = { onMoreLikeThis(card) }, modifier = upToCard, compact = compact)
            }
            if (onFeedback != null && card.type != AskAiMediaType.LIVE) {
                ActionButton(stringResource(R.string.ask_ai_pick_seen), primary = false, onClick = { onFeedback(card, AskAiFeedback.SEEN) }, modifier = upToCard, compact = true)
                ActionButton(stringResource(R.string.ask_ai_pick_not_for_me), primary = false, onClick = { onFeedback(card, AskAiFeedback.NOT_FOR_ME) }, modifier = upToCard, compact = true)
            }
        }
    }
}

internal fun primaryAction(card: AskAiCard, actions: AskAiActions) = when (card.type) {
    AskAiMediaType.MOVIE -> actions.onPlayMovie(card.id)
    AskAiMediaType.SERIES -> actions.onOpenSeries(card.id)
    AskAiMediaType.LIVE -> actions.onPlayChannel(card.id)
}

@Composable
internal fun ActionButton(
    text: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: OwnTVIcon? = null,
    /** As wide as its words (a row of four); otherwise at least 200 dp. */
    compact: Boolean = false,
) {
    val colors = OwnTVTheme.colors
    FocusableSurface(
        onClick = onClick,
        modifier = modifier.height(52.dp).widthIn(min = if (compact) 0.dp else 200.dp),
        shape = ChipCorner,
        focusedContainerColor = colors.primary,
        unfocusedContainerColor = if (primary) colors.primary.copy(alpha = 0.75f) else colors.surfaceContainerHigh,
    ) { focused ->
        val fg = if (focused || primary) colors.onPrimary else colors.onSurface
        Row(Modifier.padding(horizontal = if (compact) 18.dp else 22.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (icon != null) OwnTVIcon(icon = icon, tint = fg, modifier = Modifier.size(18.dp), filled = true)
            Text(text, style = MaterialTheme.typography.titleMedium, color = fg, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun AskAiCardView(card: AskAiCard, onClick: () -> Unit, onFocused: () -> Unit, modifier: Modifier, dimmed: Boolean) {
    val colors = OwnTVTheme.colors
    val meta = cardMeta(card)
    val status = cardStatus(card)
    val a11y = stringResource(R.string.ask_ai_card_a11y, card.title, meta, status)
    FocusableSurface(
        onClick = onClick,
        modifier = modifier
            .width(158.dp)
            .fillMaxHeight()
            .onFocusChanged { if (it.isFocused) onFocused() }
            .semantics { contentDescription = a11y },
        shape = RoundedCornerShape(16.dp),
        focusedContainerColor = colors.surfaceContainerHigh,
        unfocusedContainerColor = colors.surfaceContainer,
        focusedScale = 1.04f,
        contentAlignment = Alignment.TopStart,
    ) { _ ->
        Column(Modifier.fillMaxSize().then(if (dimmed) Modifier.background(colors.background.copy(alpha = 0.35f)) else Modifier)) {
            Box(
                Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)).background(colors.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Text(card.title.take(1).uppercase(), style = MaterialTheme.typography.displaySmall, color = colors.onSurfaceVariant)
                if (!card.posterUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = card.posterUrl,
                        contentDescription = null,
                        contentScale = if (card.type == AskAiMediaType.LIVE) ContentScale.Fit else ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().then(if (card.type == AskAiMediaType.LIVE) Modifier.padding(18.dp) else Modifier),
                    )
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                Text(card.title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(meta, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(status, style = MaterialTheme.typography.labelMedium, color = AvailableGreen, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun cardMeta(card: AskAiCard): String {
    val type = stringResource(
        when (card.type) {
            AskAiMediaType.MOVIE -> R.string.ask_ai_card_movie
            AskAiMediaType.SERIES -> R.string.ask_ai_card_series
            AskAiMediaType.LIVE -> R.string.ask_ai_card_channel
        },
    )
    // A channel says its number, so the customer can also tune it with the remote's digits.
    if (card.type == AskAiMediaType.LIVE) {
        // Number (tune with the remote's digits), then quality and country when the provider says: "Channel 205 • FHD • US".
        val lead = card.number?.let { stringResource(R.string.ask_ai_card_channel_number, it) }
        val details = listOfNotNull(card.quality, card.region?.let { channelRegionLabel(it) })
        val tail = details.fold(null as String?) { acc, d -> if (acc == null) d else stringResource(R.string.ask_ai_card_meta, acc, d) }
        return when {
            lead != null && tail != null -> stringResource(R.string.ask_ai_card_meta, lead, tail)
            lead != null -> stringResource(R.string.ask_ai_card_meta, lead, type)
            tail != null -> stringResource(R.string.ask_ai_card_meta, type, tail)
            else -> type
        }
    }
    return card.year?.let { stringResource(R.string.ask_ai_card_meta, it.toString(), type) } ?: type
}

@Composable
private fun cardStatus(card: AskAiCard): String {
    card.why?.let { why ->
        return stringResource(
            when (why) {
                AskAiWhy.YOUR_GENRE -> R.string.ask_ai_why_your_genre
                AskAiWhy.NEW_TO_APP -> R.string.ask_ai_why_new_to_app
                AskAiWhy.NEW_RELEASE -> R.string.ask_ai_why_new_release
                AskAiWhy.WELL_KNOWN -> R.string.ask_ai_why_well_known
                AskAiWhy.MATCHES -> R.string.ask_ai_why_matches
            },
        )
    }
    val added = card.addedAt ?: return stringResource(R.string.ask_ai_available)
    val ageMs = System.currentTimeMillis() - added
    if (ageMs < 0 || ageMs > 31L * 86_400_000L) return stringResource(R.string.ask_ai_available)
    val rel = DateUtils.getRelativeTimeSpanString(added, System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS).toString()
    return stringResource(if (card.addedIsUpdate) R.string.ask_ai_card_updated else R.string.ask_ai_card_added, rel)
}

// ---------------------------------------------------------------- subscription

@Composable
private fun SubscriptionPanel(topic: SubscriptionTopic, status: SubscriptionStatus) {
    val colors = OwnTVTheme.colors
    val now = System.currentTimeMillis()
    val verified = status is SubscriptionStatus.Verified
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
        Text(stringResource(R.string.ask_ai_sub_title), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        Text(subscriptionHeadline(topic, status, now), style = MaterialTheme.typography.headlineSmall, color = colors.onSurface, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        val note = subscriptionNote(status, now)
        if (note != null) {
            // Not focusable: nothing to press. The same sentence is in the conversation for screen readers.
            Box(Modifier.clip(ChipCorner).background(if (verified) AvailableGreen.copy(alpha = 0.14f) else colors.tertiaryContainer)) {
                Text(note, style = MaterialTheme.typography.bodyLarge, color = if (verified) AvailableGreen else colors.onTertiaryContainer, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
            }
        }
        if (status is SubscriptionStatus.Verified && status.maxConnections > 0 && topic != SubscriptionTopic.CONNECTIONS) {
            Spacer(Modifier.height(10.dp))
            Text(pluralStringResource(R.plurals.ask_ai_sub_connections, status.maxConnections, status.maxConnections), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
        }
        if (status !is SubscriptionStatus.NoPlaylist) {
            Spacer(Modifier.height(18.dp))
            Text(stringResource(R.string.ask_ai_sub_renew), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun formatDate(ms: Long): String {
    val context = LocalContext.current
    return remember(ms) { DateFormat.getLongDateFormat(context).format(Date(ms)) }
}

@Composable
private fun daysText(expiryMs: Long, now: Long): String {
    val days = daysLeft(expiryMs, now)
    return if (days <= 0) stringResource(R.string.ask_ai_sub_last_day)
    else pluralStringResource(R.plurals.ask_ai_sub_days_left, days.toInt(), days.toInt())
}

/**
 * The answer's main sentence for its topic: "how many devices" states the provider's screen limit (Stage 6 fix: it
 * used to repeat the expiry sentence); the other topics state the subscription's end date.
 */
@Composable
internal fun subscriptionHeadline(topic: SubscriptionTopic, status: SubscriptionStatus, now: Long): String =
    when (val h = SubscriptionHeadline.of(topic, status)) {
        SubscriptionHeadline.EndDate -> subscriptionSentence(status, now)
        is SubscriptionHeadline.Screens -> stringResource(
            R.string.ask_ai_sub_devices, status.playlistName, pluralStringResource(R.plurals.ask_ai_sub_connections, h.count, h.count),
        )
        SubscriptionHeadline.ScreensUnknown -> stringResource(R.string.ask_ai_sub_devices_unknown, status.playlistName)
    }

/** Which sentence a subscription answer leads with (plain logic, unit-tested). */
internal sealed interface SubscriptionHeadline {
    data object EndDate : SubscriptionHeadline
    data class Screens(val count: Int) : SubscriptionHeadline
    data object ScreensUnknown : SubscriptionHeadline

    companion object {
        fun of(topic: SubscriptionTopic, status: SubscriptionStatus): SubscriptionHeadline = when {
            topic != SubscriptionTopic.CONNECTIONS || status is SubscriptionStatus.NoPlaylist -> EndDate
            status is SubscriptionStatus.Verified && status.maxConnections > 0 -> Screens(status.maxConnections)
            else -> ScreensUnknown
        }
    }
}

@Composable
internal fun subscriptionSentence(status: SubscriptionStatus, now: Long): String = when (status) {
    is SubscriptionStatus.Verified -> status.expiryMs?.let {
        stringResource(R.string.ask_ai_sub_expires, status.playlistName, formatDate(it), daysText(it, now))
    } ?: stringResource(R.string.ask_ai_sub_no_end, status.playlistName)
    is SubscriptionStatus.NotRefreshed -> status.expiryMs?.let {
        if (it <= now) stringResource(R.string.ask_ai_sub_expired, status.playlistName, formatDate(it))
        else stringResource(R.string.ask_ai_sub_expires, status.playlistName, formatDate(it), daysText(it, now))
    } ?: stringResource(R.string.ask_ai_sub_no_date, status.playlistName)
    is SubscriptionStatus.Expired -> status.expiryMs?.let { stringResource(R.string.ask_ai_sub_expired, status.playlistName, formatDate(it)) }
        ?: stringResource(R.string.ask_ai_sub_expired_no_date, status.playlistName)
    is SubscriptionStatus.NoAccountInfo -> stringResource(R.string.ask_ai_sub_no_info, status.playlistName)
    SubscriptionStatus.NoPlaylist -> stringResource(R.string.ask_ai_sub_no_playlist)
}

@Composable
private fun subscriptionNote(status: SubscriptionStatus, now: Long): String? = when (status) {
    is SubscriptionStatus.Verified -> stringResource(R.string.ask_ai_sub_verified)
    is SubscriptionStatus.NotRefreshed -> {
        val head = status.lastConfirmedMs?.let {
            stringResource(R.string.ask_ai_sub_last_confirmed, DateUtils.getRelativeTimeSpanString(it, now, DateUtils.MINUTE_IN_MILLIS).toString())
        } ?: stringResource(R.string.ask_ai_sub_not_refreshed)
        val reason = stringResource(
            when (status.reason) {
                SubscriptionStatus.NotRefreshed.Reason.OFFLINE -> R.string.ask_ai_sub_reason_offline
                SubscriptionStatus.NotRefreshed.Reason.UNREACHABLE -> R.string.ask_ai_sub_reason_unreachable
                SubscriptionStatus.NotRefreshed.Reason.NOT_SUPPORTED -> R.string.ask_ai_sub_reason_unsupported
            },
        )
        stringResource(R.string.ask_ai_sub_note, head, reason)
    }
    else -> null
}

// ---------------------------------------------------------------- text for answers

/** Reads a reply aloud. An announcement is read word for word with the TV's own installed voice, never a paid one. */
internal fun speakReply(vm: AskAiViewModel, speaker: AskAiSpeaker, state: AskAiUiState, spoken: String, appLocale: java.util.Locale) {
    val item = ((state.status as? AskAiStatus.Answered)?.answer as? AskAiAnswer.Announcement)?.item
    if (item != null) speaker.speak(item.text, announcementLocale(item, appLocale), announcementVoice(state.voice.settings))
    else speaker.speak(spoken, AskAiSpeech.localeFor(spoken, appLocale), state.voice.effective.let { if (it.enabled) it else it.copy(mode = AskAiVoiceMode.STANDARD) }, vm.premiumVoiceSource)
}

/** What is said aloud for the latest reply: the sentence on screen, the first titles, a support article's steps. */
@Composable
internal fun spokenReply(status: AskAiStatus): String? = when (status) {
    is AskAiStatus.Answered -> {
        val a = status.answer
        val titles = when (a) {
            is AskAiAnswer.Picks, is AskAiAnswer.TitleMatches, is AskAiAnswer.RecentlyAdded, is AskAiAnswer.Channels -> a.cards.map { it.title }
            else -> emptyList()
        }
        // A command that simply worked is not spoken: the screen shows "Done" and the customer sees it happen. Support
        // steps stay on screen (a spoken reply is a sentence, not the article).
        if (a is AskAiAnswer.Action && (a.outcome == AskAiActionOutcome.DONE || a.outcome == AskAiActionOutcome.READY)) null
        else AskAiSpeech.spokenText(answerSummary(a), titles, details = spokenContact(a))
    }
    is AskAiStatus.Failed -> stringResource(problemText(status.problem))
    is AskAiStatus.Unavailable -> stringResource(problemText(status.problem))
    else -> null
}

@Composable
internal fun answerSummary(answer: AskAiAnswer?): String = when (answer) {
    null -> ""
    is AskAiAnswer.Picks -> answer.message ?: pluralStringResource(R.plurals.ask_ai_picks, answer.cards.size, answer.cards.size)
    is AskAiAnswer.TitleMatches -> stringResource(R.string.ask_ai_title_matches, answer.query)
    is AskAiAnswer.RecentlyAdded -> stringResource(
        when (answer.window) {
            RecentWindow.TODAY -> R.string.ask_ai_recent_today
            RecentWindow.WEEK -> R.string.ask_ai_recent_week
            RecentWindow.MONTH -> R.string.ask_ai_recent_month
        },
    )
    is AskAiAnswer.Channels -> stringResource(R.string.ask_ai_channels)
    is AskAiAnswer.Subscription -> subscriptionHeadline(answer.topic, answer.status, System.currentTimeMillis())
    is AskAiAnswer.ContactInfo -> answer.contact?.let { stringResource(R.string.ask_ai_contact_summary, it.label) }
        ?: stringResource(R.string.ask_ai_contact_neutral)
    is AskAiAnswer.Sports -> stringResource(R.string.ask_ai_sports)
    AskAiAnswer.LiveGuide -> stringResource(R.string.ask_ai_live_guide)
    is AskAiAnswer.Support -> stringResource(
        when {
            answer.steps != null -> R.string.ask_ai_support_steps
            !answer.available -> R.string.ask_ai_support_off
            answer.contact != null -> R.string.ask_ai_support_no_article
            else -> R.string.ask_ai_support_soon
        },
    )
    is AskAiAnswer.Action -> actionSentence(answer)
    is AskAiAnswer.DeviceCheckResult -> checkSummary(answer)
    is AskAiAnswer.Announcement -> answer.item?.text ?: stringResource(R.string.ask_ai_announce_none)
    is AskAiAnswer.NothingFound -> stringResource(if (answer.forRecent != null) R.string.ask_ai_nothing_recent else R.string.ask_ai_nothing_found)
    is AskAiAnswer.Unsupported -> stringResource(
        when (answer.reason) {
            UnsupportedReason.OFF_TOPIC -> R.string.ask_ai_unsupported_off_topic
            UnsupportedReason.UNSAFE -> R.string.ask_ai_unsupported_unsafe
            UnsupportedReason.UNCLEAR -> R.string.ask_ai_unsupported_unclear
        },
    )
}

private fun problemText(p: AskAiProblem): Int = when (p) {
    AskAiProblem.OFFLINE -> R.string.ask_ai_unavailable_offline
    AskAiProblem.NO_PLAYLIST -> R.string.ask_ai_unavailable_no_playlist
    AskAiProblem.SUBSCRIPTION_INACTIVE -> R.string.ask_ai_unavailable_subscription_inactive
    AskAiProblem.SERVICE_UNAVAILABLE -> R.string.ask_ai_unavailable_service
    AskAiProblem.BUSY -> R.string.ask_ai_error_busy
    AskAiProblem.DAILY_LIMIT -> R.string.ask_ai_error_limit
    AskAiProblem.TIMEOUT -> R.string.ask_ai_error_timeout
    AskAiProblem.FAILED -> R.string.ask_ai_error_failed
}

/**
 * RI stage 5: the verified contact read aloud (Standard Voice, or premium where the brand allows it): its configured
 * methods and renewal instructions, in the same fixed wording as on screen. Nothing when the answer has no contact.
 */
@Composable
private fun spokenContact(a: AskAiAnswer): String? {
    val c = when (a) {
        is AskAiAnswer.ContactInfo -> a.contact
        is AskAiAnswer.Support -> a.contact
        else -> null
    } ?: return null
    val parts = c.methods.map { (method, value) -> stringResource(contactMethodLabel(method), value) }.toMutableList()
    if (a is AskAiAnswer.Support) parts.add(0, stringResource(R.string.ask_ai_support_contact, c.label))
    c.renewal?.let { parts += stringResource(R.string.ask_ai_contact_renewal, it) }
    return parts.joinToString(". ") { it.trimEnd('.', ':') } + "."
}

private fun contactMethodLabel(method: SupportContact.Method): Int = when (method) {
    SupportContact.Method.PHONE -> R.string.ask_ai_contact_phone
    SupportContact.Method.WHATSAPP -> R.string.ask_ai_contact_whatsapp
    SupportContact.Method.EMAIL -> R.string.ask_ai_contact_email
    SupportContact.Method.TELEGRAM -> R.string.ask_ai_contact_telegram
    SupportContact.Method.WEBSITE -> R.string.ask_ai_contact_website
}

/** A channel's country on its card: the provider's code ("US", "UK", "CA"), or a word for the groups without one. */
@Composable
internal fun channelRegionLabel(code: String): String = when (code) {
    AskAiChannelRegion.ARABIC -> stringResource(R.string.ask_ai_region_arabic)
    AskAiChannelRegion.CARIBBEAN -> stringResource(R.string.ask_ai_region_caribbean)
    AskAiChannelRegion.AFRICA -> stringResource(R.string.ask_ai_region_africa)
    else -> code
}
