package tv.own.owntv.features.askai

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tv.own.owntv.R
import tv.own.owntv.features.versions.ModalFocusHandoff
import tv.own.owntv.ui.components.OwnTVButton
import tv.own.owntv.ui.components.dialogPanel
import tv.own.owntv.ui.components.modalScrim
import tv.own.owntv.ui.theme.OwnTVTheme

/** The privacy notice's text and whether this TV has shown it. Nothing here is sent anywhere. */
object AskAiPrivacy {
    /** Raise it when the text changes in substance: the notice is then shown once more before Ask AI opens. */
    const val VERSION = 1

    /** The sections in reading order: heading and text. The app's own name is the parameter of every text. */
    val SECTIONS: List<Pair<Int, Int>> = listOf(
        R.string.ask_ai_privacy_connects_title to R.string.ask_ai_privacy_connects_body,
        R.string.ask_ai_privacy_asking_title to R.string.ask_ai_privacy_asking_body,
        R.string.ask_ai_privacy_voice_title to R.string.ask_ai_privacy_voice_body,
        R.string.ask_ai_privacy_openai_title to R.string.ask_ai_privacy_openai_body,
        R.string.ask_ai_privacy_keep_title to R.string.ask_ai_privacy_keep_body,
        R.string.ask_ai_privacy_subscription_title to R.string.ask_ai_privacy_subscription_body,
        R.string.ask_ai_privacy_announcements_title to R.string.ask_ai_privacy_announcements_body,
        R.string.ask_ai_privacy_diagnostics_title to R.string.ask_ai_privacy_diagnostics_body,
        R.string.ask_ai_privacy_stays_title to R.string.ask_ai_privacy_stays_body,
        R.string.ask_ai_privacy_support_title to R.string.ask_ai_privacy_support_body,
        R.string.ask_ai_privacy_requests_title to R.string.ask_ai_privacy_requests_body,
    )

    fun due(shownVersion: Int): Boolean = shownVersion < VERSION

    fun shownVersion(context: Context): Int = prefs(context).getInt(SHOWN, 0)

    fun markShown(context: Context) = prefs(context).edit().putInt(SHOWN, VERSION).apply()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private const val FILE = "ask_ai_privacy"
    private const val SHOWN = "shown_version"
}

/**
 * Which presses of OK count. Ask AI can open while OK is still held down (hold OK during playback): the release of
 * that press, and its repeats, must not close a notice nobody has read.
 */
internal class FreshPress {
    private var fresh = false

    /** True when this OK key event belongs to a press that began while the notice was open. */
    fun accepts(down: Boolean, repeat: Int): Boolean {
        if (down && repeat == 0) fresh = true
        return fresh
    }
}

/**
 * Ask AI opens behind this. The first time on this TV the notice comes first and [content] does not exist yet: no
 * microphone, no question, no answer read aloud. Continue opens Ask AI; Back ([onLeave]) leaves, and the notice comes
 * again next time.
 */
@Composable
internal fun AskAiPrivacyGate(onLeave: () -> Unit, content: @Composable () -> Unit) {
    val context = LocalContext.current
    var due by remember { mutableStateOf(AskAiPrivacy.due(AskAiPrivacy.shownVersion(context))) }
    if (due) {
        AskAiPrivacyNotice(button = R.string.setup_continue, onButton = { AskAiPrivacy.markShown(context); due = false }, onBack = onLeave)
    } else {
        content()
    }
}

/**
 * The notice as a dialog. One button holds the focus; Up and Down scroll the text. [returnFocus]: the control that
 * opened it, on a screen that stays underneath; it gets the focus back before the notice goes away.
 */
@Composable
fun AskAiPrivacyNotice(@StringRes button: Int, onButton: () -> Unit, onBack: () -> Unit, returnFocus: FocusRequester? = null) {
    val colors = OwnTVTheme.colors
    val app = stringResource(R.string.app_name)
    val focus = remember { FocusRequester() }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val press = remember { FreshPress() }
    val handoff = remember { ModalFocusHandoff() }
    val leave: (() -> Unit) -> Unit = { then -> returnFocus?.let(handoff::handBack); then() }
    LaunchedEffect(Unit) {
        androidx.compose.runtime.withFrameNanos { }
        if (runCatching { focus.requestFocus() }.isFailure) { delay(50); runCatching { focus.requestFocus() } }
    }
    BackHandler { leave(onBack) }
    Box(
        Modifier.fillMaxSize().modalScrim()
            .focusProperties { onExit = { if (!handoff.released) cancelFocusChange() } }.focusGroup()
            .onPreviewKeyEvent { e ->
                val down = e.type == KeyEventType.KeyDown
                when (e.key) {
                    Key.DirectionDown -> { if (down) scope.launch { scroll.animateScrollBy(SCROLL_STEP) }; true }
                    Key.DirectionUp -> { if (down) scope.launch { scroll.animateScrollBy(-SCROLL_STEP) }; true }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> !press.accepts(down, e.nativeKeyEvent.repeatCount)
                    Key.Back -> { if (!down) leave(onBack); true } // nothing underneath (a playing video) sees this Back
                    else -> false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.padding(vertical = 18.dp).dialogPanel(width = 760.dp, padding = 24.dp, scroll = false)) {
            Text(stringResource(R.string.ask_ai_privacy_title), style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
            Spacer(Modifier.height(12.dp))
            // The text takes what the title and the button leave, also with large text on a small screen.
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)) {
                Text(stringResource(R.string.ask_ai_privacy_intro, app), style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
                AskAiPrivacy.SECTIONS.forEach { (title, body) ->
                    Spacer(Modifier.height(14.dp))
                    Text(stringResource(title), style = MaterialTheme.typography.titleSmall, color = colors.primary, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(3.dp))
                    Text(stringResource(body, app), style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.ask_ai_privacy_hint), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            OwnTVButton(stringResource(button), onClick = { leave(onButton) }, modifier = Modifier.focusRequester(focus))
        }
    }
}

private const val SCROLL_STEP = 220f
