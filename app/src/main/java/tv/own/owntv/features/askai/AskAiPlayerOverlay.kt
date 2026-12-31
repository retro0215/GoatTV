package tv.own.owntv.features.askai

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tv.own.owntv.R
import tv.own.owntv.ui.components.FocusableSurface
import tv.own.owntv.ui.theme.OwnTVTheme

/** How the in-player Ask AI was opened: the voice key listens at once; the HUD button or a remote shortcut also does. */
enum class AskAiOverlayStart { LISTEN, TYPE }

/** What the overlay shows at the top: the three states the customer must always be able to tell apart. */
enum class AskAiOverlayPhase { READY, LISTENING, PROCESSING, RESPONDING }

/** Pure: the indicator for the microphone, the question and the spoken reply (tested). */
fun askAiOverlayPhase(hearing: AskAiHearing, status: AskAiStatus, speaking: Boolean): AskAiOverlayPhase = when {
    hearing is AskAiHearing.Listening -> AskAiOverlayPhase.LISTENING
    hearing is AskAiHearing.Finishing || status is AskAiStatus.Thinking -> AskAiOverlayPhase.PROCESSING
    speaking -> AskAiOverlayPhase.RESPONDING
    status is AskAiStatus.Answered || status is AskAiStatus.Failed || status is AskAiStatus.Unavailable -> AskAiOverlayPhase.RESPONDING
    else -> AskAiOverlayPhase.READY
}

/** Pure: the player is quieter while the microphone is open and while the reply is spoken, never otherwise (tested). */
fun askAiOverlayDucks(hearing: AskAiHearing, speaking: Boolean): Boolean =
    hearing is AskAiHearing.Listening || hearing is AskAiHearing.Finishing || speaking

/**
 * Ask AI over the playing video (Phase 3). The video keeps playing underneath: nothing here touches the player's
 * lifecycle, engine or stream. The microphone is the in-app recognizer ([AskAiSpeechInput]), so no other screen covers
 * the app; it opens only when the customer asks for it and closes by itself after one sentence. The player is quieter
 * while listening and speaking ([duck]) and comes back to its level after.
 *
 * Back: closes the microphone, stops speech, or stops a question that is thinking, one at a time; then closes.
 * Typing is always there as the fallback (no recognizer, no permission, nothing heard).
 */
@Composable
fun AskAiPlayerOverlay(
    vm: AskAiViewModel,
    control: AskAiPlayerControl,
    actions: AskAiActions,
    start: AskAiOverlayStart,
    duck: (Boolean) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AskAiPrivacyGate(onLeave = onClose) { AskAiPlayerOverlayContent(vm, control, actions, start, duck, onClose, modifier) }
}

@Composable
private fun AskAiPlayerOverlayContent(
    vm: AskAiViewModel,
    control: AskAiPlayerControl,
    actions: AskAiActions,
    start: AskAiOverlayStart,
    duck: (Boolean) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val colors = OwnTVTheme.colors
    val context = LocalContext.current
    val state by vm.state.collectAsStateWithLifecycle()
    val mic = remember { AskAiSpeechInput(context) }
    // The app's one speaker (Koin), shared with the Ask AI screen: already warm when it has spoken before.
    val speaker: AskAiSpeaker = org.koin.compose.koinInject()
    val hearing by mic.hearing.collectAsStateWithLifecycle()
    val speaking by speaker.speaking.collectAsStateWithLifecycle()
    val appLocale = LocalConfiguration.current.locales[0]
    var question by remember { mutableStateOf("") }
    val panelFocus = remember { FocusRequester() }
    val inputFocus = remember { FocusRequester() }
    val actionFocus = remember { FocusRequester() }

    DisposableEffect(Unit) {
        vm.place = AskAiPlace.PLAYER
        vm.fixPlayer = control
        onDispose {
            vm.fixPlayer = null
            mic.release()
            speaker.stop()
            duck(false)
        }
    }
    LaunchedEffect(state.voice.active) { if (state.voice.active) speaker.warmUp() }
    // Quieter while listening or speaking only.
    val ducking = askAiOverlayDucks(hearing, speaking)
    LaunchedEffect(ducking) { duck(ducking) }

    val listen: () -> Unit = {
        speaker.stop() // the microphone must not hear the reply
        mic.start(appLocale.toLanguageTag())
    }
    // Home while listening: the microphone closes with the screen, and what it heard is not asked later.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { mic.cancel() }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) listen() else { mic.start(appLocale.toLanguageTag()) } // reports NO_PERMISSION: typing is offered
    }
    val speak: () -> Unit = {
        if (mic.available && !mic.hasPermission()) permission.launch(Manifest.permission.RECORD_AUDIO) else listen()
    }
    val submit: (String) -> Unit = { text ->
        if (text.isNotBlank()) {
            speaker.stop(); mic.cancel()
            vm.ask(text)
            question = ""
        }
    }

    LaunchedEffect(Unit) {
        vm.onOverlayOpened()
        delay(80)
        runCatching { panelFocus.requestFocus() }
        // Opening Ask AI is the customer's request to talk; the permission is asked once, from here, if needed.
        if (start == AskAiOverlayStart.LISTEN && mic.available && mic.hasPermission()) listen()
        else runCatching { inputFocus.requestFocus() }
    }
    // A sentence was heard: ask it. Nothing heard / no recognizer: the question field.
    LaunchedEffect(hearing) {
        when (val h = hearing) {
            is AskAiHearing.Heard -> { mic.consumed(); submit(h.text) }
            is AskAiHearing.Failed -> runCatching { inputFocus.requestFocus() }
            else -> Unit
        }
    }

    // Spoken reply (Phase 2 rules: brand switch + customer choice, never on a muted TV, once per answer).
    val spoken = spokenReply(state.status)
    LaunchedEffect(state.answerSeq) {
        if (state.answerSeq > 0 && spoken != null && vm.takeSpeakable(state.answerSeq)) {
            speakReply(vm, speaker, state, spoken, appLocale)
        }
    }

    // Actions run on the player; "Done" closes the overlay by itself shortly after (the customer sees it happen).
    val status = state.status
    val action = ((status as? AskAiStatus.Answered)?.answer as? AskAiAnswer.Action)
    // A language the stream does not name on some tracks: the customer picks the track (never a guess).
    var trackChoice by remember { mutableStateOf<Pair<AskAiActionKind, List<tv.own.owntv.player.TrackOption>>?>(null) }
    LaunchedEffect(action) {
        trackChoice = null
        when (action?.outcome) {
            AskAiActionOutcome.READY -> {
                val ran = control.run(action.action)
                when {
                    ran -> vm.actionRan(true)
                    action.action.kind in TRACK_KINDS && control.hasPlayer() -> {
                        val pick = control.tracksToPick(action.action)
                        if (pick.isNotEmpty()) {
                            trackChoice = action.action.kind to pick
                            delay(60); runCatching { actionFocus.requestFocus() }
                        } else {
                            vm.actionNotOffered()
                        }
                    }
                    else -> vm.actionRan(false)
                }
            }
            AskAiActionOutcome.DONE -> {
                delay(CLOSE_AFTER_DONE_MS)
                while (speaker.speaking.value) delay(200)
                onClose()
            }
            AskAiActionOutcome.CONFIRM -> { delay(60); runCatching { actionFocus.requestFocus() } }
            else -> Unit
        }
    }
    LaunchedEffect(status) {
        val check = (status as? AskAiStatus.Answered)?.answer as? AskAiAnswer.DeviceCheckResult
        if (check != null && check.running == null && (check.confirming != null || check.offers.isNotEmpty() || check.contactSupport)) { delay(60); runCatching { actionFocus.requestFocus() } }
        if (status is AskAiStatus.Answered && status.answer.cards.isNotEmpty()) { delay(60); runCatching { actionFocus.requestFocus() } }
    }

    val phase = askAiOverlayPhase(hearing, status, speaking)
    val close: () -> Unit = { mic.cancel(); speaker.stop(); vm.cancel(); onClose() }

    // A film or series with several versions: the app's version picker, as on the Ask AI screen (standard highlighted
    // unless 4K / Dolby Vision was asked for). One version, or a channel: plays directly.
    val scope = rememberCoroutineScope()
    var picker by remember { mutableStateOf<Pair<AskAiCard, tv.own.owntv.features.versions.VersionsUi>?>(null) }
    var lookingUp by remember { mutableStateOf(false) }
    val watch: (AskAiCard) -> Unit = { card ->
        speaker.stop()
        if (card.type == AskAiMediaType.LIVE) {
            close(); primaryAction(card, actions)
        } else if (!lookingUp) {
            lookingUp = true
            scope.launch {
                try {
                    val ui = if (card.type == AskAiMediaType.MOVIE) actions.movieVersions(card.id) else actions.seriesVersions(card.id)
                    if (ui != null && ui.options.size > 1) {
                        picker = card to ui.copy(initialIndex = AskAiVersions.initialIndex(ui.options, card.id, card.wish))
                    } else {
                        close(); primaryAction(card, actions)
                    }
                } finally {
                    lookingUp = false
                }
            }
        }
    }

    // Back does one thing at a time, then closes.
    val back: () -> Unit = {
        when {
            hearing is AskAiHearing.Listening || hearing is AskAiHearing.Finishing -> mic.cancel()
            speaker.speaking.value -> speaker.stop()
            status is AskAiStatus.Thinking -> vm.cancel()
            else -> close()
        }
    }
    // Android 16 sends Back here and not as a key; without this the player underneath would close instead.
    BackHandler(onBack = back)

    Box(
        modifier
            .fillMaxSize()
            .onPreviewKeyEvent { e ->
                // Any key stops the spoken reply at once (Phase 2).
                if (e.type == KeyEventType.KeyDown && speaker.speaking.value && e.key != Key.Back) { speaker.stop(); return@onPreviewKeyEvent false }
                if (e.key != Key.Back) return@onPreviewKeyEvent false
                if (e.type == KeyEventType.KeyUp) back()
                true // the player underneath never sees this Back
            },
    ) {
        // A soft shade so the panel reads over any picture; the video stays visible above it.
        Box(
            Modifier.fillMaxWidth().height(360.dp).align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)))),
        )
        Column(
            Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp).widthIn(max = 980.dp).fillMaxWidth(0.82f)
                .clip(RoundedCornerShape(22.dp)).background(colors.surfaceContainer.copy(alpha = 0.94f))
                .padding(horizontal = 24.dp, vertical = 18.dp)
                .focusRequester(panelFocus).focusGroup(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Sparkle(colors.primary, Modifier.size(24.dp))
                Text(stringResource(R.string.ask_ai_player_title), style = MaterialTheme.typography.titleMedium, color = colors.onSurface, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                PhaseChip(phase, (hearing as? AskAiHearing.Listening)?.level ?: 0f)
            }
            Spacer(Modifier.height(10.dp))
            // What is being heard, asked or answered.
            val body = when {
                hearing is AskAiHearing.Listening -> (hearing as AskAiHearing.Listening).partial.ifBlank { stringResource(R.string.ask_ai_player_say) }
                hearing is AskAiHearing.Failed -> stringResource(hearingProblemText((hearing as AskAiHearing.Failed).problem))
                status is AskAiStatus.Thinking -> state.lastQuestion.orEmpty()
                trackChoice != null -> stringResource(
                    if (trackChoice?.first == AskAiActionKind.SET_SUBTITLES) R.string.ask_ai_track_pick_subtitles else R.string.ask_ai_track_pick_audio,
                )
                status is AskAiStatus.Answered -> answerSummary(status.answer)
                else -> spoken ?: stringResource(R.string.ask_ai_player_hint)
            }
            Text(body, style = MaterialTheme.typography.titleLarge, color = colors.onSurface, maxLines = 3, overflow = TextOverflow.Ellipsis)
            // Confirmation, or up to four cards to pick from (a channel named is never tuned blind).
            val choosing = trackChoice
            if (choosing != null) {
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    choosing.second.take(MAX_TRACKS).forEachIndexed { i, track ->
                        FocusableSurface(
                            onClick = {
                                trackChoice = null
                                vm.actionRan(control.selectTrack(choosing.first, track))
                            },
                            modifier = Modifier.widthIn(min = 150.dp, max = 260.dp).then(if (i == 0) Modifier.focusRequester(actionFocus) else Modifier),
                            shape = RoundedCornerShape(14.dp),
                            focusedContainerColor = colors.primaryContainer,
                            unfocusedContainerColor = colors.surfaceContainerHigh,
                        ) { focused ->
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                                Text(
                                    track.label.ifBlank { track.codec.orEmpty() },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (focused) colors.onPrimaryContainer else colors.onSurface,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                track.codec?.let { Text(it.uppercase(), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                    }
                }
            } else if (action?.outcome == AskAiActionOutcome.CONFIRM) {
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionButton(stringResource(R.string.ask_ai_action_yes), primary = true, onClick = { vm.confirmAction(true) }, modifier = Modifier.focusRequester(actionFocus))
                    ActionButton(stringResource(R.string.ask_ai_action_no), primary = false, onClick = { vm.confirmAction(false) })
                }
            } else if (status is AskAiStatus.Answered && status.answer is AskAiAnswer.DeviceCheckResult) {
                Spacer(Modifier.height(12.dp))
                FixButtons(status.answer, actionFocus, onFix = { speaker.stop(); vm.startFix(it) }, onConfirm = vm::confirmFix, onContactSupport = { speaker.stop(); vm.contactSupport() })
            } else if (status is AskAiStatus.Answered && status.answer.cards.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    status.answer.cards.take(MAX_CARDS).forEachIndexed { i, card ->
                        FocusableSurface(
                            onClick = { watch(card) },
                            modifier = Modifier.width(210.dp).then(if (i == 0) Modifier.focusRequester(actionFocus) else Modifier),
                            shape = RoundedCornerShape(14.dp),
                            focusedContainerColor = colors.primaryContainer,
                            unfocusedContainerColor = colors.surfaceContainerHigh,
                        ) { focused ->
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                                Text(card.title, style = MaterialTheme.typography.titleSmall, color = if (focused) colors.onPrimaryContainer else colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(cardMeta(card), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            QuestionField(value = question, onValueChange = { question = it }, onSubmit = { submit(question) }, onMic = speak, focus = inputFocus)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.ask_ai_player_back_hint), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
    }
    picker?.let { (card, ui) ->
        tv.own.owntv.features.versions.VersionPicker(
            options = ui.options,
            initialIndex = ui.initialIndex,
            returnFocusFor = { actionFocus },
            onChoose = { option ->
                picker = null
                close()
                if (card.type == AskAiMediaType.MOVIE) actions.onPlayMovieVersion(ui, option) else actions.onOpenSeries(option.itemId)
            },
            onDismiss = { picker = null },
        )
    }
}

@Composable
private fun PhaseChip(phase: AskAiOverlayPhase, level: Float) {
    val colors = OwnTVTheme.colors
    val (label, color) = when (phase) {
        AskAiOverlayPhase.LISTENING -> stringResource(R.string.ask_ai_player_listening) to Color(0xFFEF4444)
        AskAiOverlayPhase.PROCESSING -> stringResource(R.string.ask_ai_player_processing) to colors.primary
        AskAiOverlayPhase.RESPONDING -> stringResource(R.string.ask_ai_player_responding) to Color(0xFF4ADE80)
        AskAiOverlayPhase.READY -> stringResource(R.string.ask_ai_player_ready) to colors.onSurfaceVariant
    }
    Row(
        Modifier.clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHigh).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (phase == AskAiOverlayPhase.LISTENING) {
            // Three bars that follow the voice: the microphone is visibly open.
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom) {
                listOf(0.55f, 1f, 0.7f).forEach { f ->
                    Box(Modifier.width(4.dp).height((6 + 14 * (0.25f + 0.75f * level) * f).dp).clip(RoundedCornerShape(2.dp)).background(color))
                }
            }
        } else {
            Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(color))
        }
        Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
    }
}

private fun hearingProblemText(p: AskAiHearingProblem): Int = when (p) {
    AskAiHearingProblem.NO_RECOGNIZER -> R.string.ask_ai_player_no_recognizer
    AskAiHearingProblem.NO_PERMISSION -> R.string.ask_ai_player_no_permission
    AskAiHearingProblem.NOTHING_HEARD -> R.string.ask_ai_player_nothing_heard
    AskAiHearingProblem.NO_MICROPHONE -> R.string.ask_ai_player_no_microphone
    AskAiHearingProblem.BUSY -> R.string.ask_ai_player_busy
    AskAiHearingProblem.NETWORK -> R.string.ask_ai_player_network
}

private const val MAX_CARDS = 4
private const val CLOSE_AFTER_DONE_MS = 1_800L
private const val MAX_TRACKS = 5
private val TRACK_KINDS = setOf(AskAiActionKind.SET_AUDIO_LANGUAGE, AskAiActionKind.SET_SUBTITLES)
