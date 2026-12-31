package tv.own.owntv.features.settings

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.koin.androidx.compose.koinViewModel
import tv.own.owntv.R
import tv.own.owntv.core.remote.RemoteShortcutAction
import tv.own.owntv.core.remote.RemoteShortcutBinding
import tv.own.owntv.core.remote.RemoteShortcutDispatcher
import tv.own.owntv.core.remote.RemoteShortcutPress
import tv.own.owntv.core.remote.RemoteShortcuts
import tv.own.owntv.features.shell.MainSection
import tv.own.owntv.features.shell.shortcutSection
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.dialogPanel
import tv.own.owntv.ui.components.modalScrim
import tv.own.owntv.ui.components.roundedPanel
import tv.own.owntv.ui.components.trapAllFocusExit
import tv.own.owntv.ui.theme.OwnTVTheme

/** The editor's steps: press a button, pick press or hold, pick the action, confirm a replacement. */
private sealed interface ShortcutStep {
    data object None : ShortcutStep
    data class Capture(val reserved: Boolean) : ShortcutStep
    data class Press(val keyCode: Int) : ShortcutStep
    data class Action(val keyCode: Int, val press: RemoteShortcutPress) : ShortcutStep
    data class Replace(val binding: RemoteShortcutBinding, val old: RemoteShortcutBinding, val result: List<RemoteShortcutBinding>) : ShortcutStep
    data class Remove(val binding: RemoteShortcutBinding) : ShortcutStep
    data object Reset : ShortcutStep
}

/** The actions offered: every one, less sections this brand never shows (Favorites where it is off). */
internal fun offeredShortcutActions(brandSections: Set<MainSection>): List<RemoteShortcutAction> =
    RemoteShortcutAction.entries.filter { a -> shortcutSection(a)?.let { !it.isBrowse || it in brandSections } ?: true }

/**
 * P2-D: Settings -> Remote shortcuts. Shortcuts never act while this screen is open, so pressing a button to
 * assign it (or any button) cannot also run its current shortcut.
 */
@Composable
fun RemoteShortcutsSettingsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vm: SettingsViewModel = koinViewModel()
    val bindings by vm.remoteShortcuts.collectAsStateWithLifecycle()
    val colors = OwnTVTheme.colors
    val firstFocus = remember { FocusRequester() }
    var step by remember { mutableStateOf<ShortcutStep>(ShortcutStep.None) }

    DisposableEffect(Unit) {
        RemoteShortcutDispatcher.paused = true
        onDispose { RemoteShortcutDispatcher.paused = false }
    }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }
    LaunchedEffect(step) {
        if (step == ShortcutStep.None) { kotlinx.coroutines.delay(60); runCatching { firstFocus.requestFocus() } }
    }
    BackHandler(enabled = step == ShortcutStep.None) { onBack() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .roundedPanel()
            .focusProperties { onEnter = { runCatching { firstFocus.requestFocus() } } }
            .focusGroup()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 40.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Header(title = stringResource(R.string.settings_remote_shortcuts), onBack = onBack)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.settings_remote_shortcuts_description), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))

        Row2(
            icon = OwnTVIcon.ADD,
            title = stringResource(R.string.settings_remote_shortcuts_add),
            desc = stringResource(R.string.settings_remote_shortcuts_add_description),
            chevron = true,
            onClick = { step = ShortcutStep.Capture(reserved = false) },
            modifier = Modifier.focusRequester(firstFocus),
        )
        Row2(
            icon = OwnTVIcon.CLOSE,
            title = stringResource(R.string.settings_remote_shortcuts_reset),
            desc = stringResource(R.string.settings_remote_shortcuts_reset_description),
            onClick = { step = ShortcutStep.Reset },
        )

        if (bindings.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            GroupLabel(stringResource(R.string.settings_remote_shortcuts_yours))
            for (b in bindings) {
                Row2(
                    icon = OwnTVIcon.MENU,
                    title = stringResource(R.string.settings_remote_shortcuts_item, remoteKeyLabel(b.keyCode), pressLabel(b.press)),
                    chip = actionLabel(b.action),
                    onClick = { step = ShortcutStep.Remove(b) },
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        GroupLabel(stringResource(R.string.settings_how_it_works))
        Text(
            stringResource(R.string.settings_remote_shortcuts_help),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
    }

    when (val s = step) {
        ShortcutStep.None -> Unit
        is ShortcutStep.Capture -> CaptureKeyDialog(
            reserved = s.reserved,
            onKey = { code -> step = if (RemoteShortcuts.isAssignable(code)) ShortcutStep.Press(code) else ShortcutStep.Capture(reserved = true) },
            onDismiss = { step = ShortcutStep.None },
        )
        is ShortcutStep.Press -> PickerDialog(
            title = stringResource(R.string.settings_remote_shortcuts_when),
            options = RemoteShortcutPress.entries.map { it.name to pressLabel(it) },
            selected = RemoteShortcutPress.SHORT.name,
            onSelect = { v -> step = ShortcutStep.Action(s.keyCode, RemoteShortcutPress.valueOf(v)) },
            onDismiss = { step = ShortcutStep.None },
        )
        is ShortcutStep.Action -> {
            val current = bindings.firstOrNull { it.keyCode == s.keyCode && it.press == s.press }
            PickerDialog(
                title = stringResource(R.string.settings_remote_shortcuts_action),
                options = offeredShortcutActions(MainSection.allBrowse).map { it.name to actionLabel(it) },
                selected = current?.action?.name.orEmpty(),
                onSelect = { v ->
                    val binding = RemoteShortcutBinding(s.keyCode, s.press, RemoteShortcutAction.valueOf(v))
                    step = when (val r = RemoteShortcuts.assign(bindings, binding)) {
                        is RemoteShortcuts.Assignment.Ok ->
                            if (r.replaced != null) ShortcutStep.Replace(binding, r.replaced, r.bindings)
                            else { vm.setRemoteShortcuts(r.bindings); ShortcutStep.None }
                        RemoteShortcuts.Assignment.ReservedKey -> ShortcutStep.Capture(reserved = true)
                    }
                },
                onDismiss = { step = ShortcutStep.None },
            )
        }
        is ShortcutStep.Replace -> ConfirmDialog(
            title = stringResource(R.string.settings_remote_shortcuts_replace),
            message = stringResource(
                R.string.settings_remote_shortcuts_replace_message,
                stringResource(R.string.settings_remote_shortcuts_item, remoteKeyLabel(s.old.keyCode), pressLabel(s.old.press)),
                actionLabel(s.old.action),
                actionLabel(s.binding.action),
            ),
            confirmLabel = stringResource(R.string.settings_remote_shortcuts_replace_button),
            onConfirm = { vm.setRemoteShortcuts(s.result); step = ShortcutStep.None },
            onDismiss = { step = ShortcutStep.None },
        )
        is ShortcutStep.Remove -> ConfirmDialog(
            title = stringResource(R.string.settings_remote_shortcuts_remove),
            message = stringResource(
                R.string.settings_remote_shortcuts_item,
                stringResource(R.string.settings_remote_shortcuts_item, remoteKeyLabel(s.binding.keyCode), pressLabel(s.binding.press)),
                actionLabel(s.binding.action),
            ),
            confirmLabel = stringResource(R.string.settings_remote_shortcuts_remove_button),
            onConfirm = { vm.setRemoteShortcuts(RemoteShortcuts.remove(bindings, s.binding)); step = ShortcutStep.None },
            onDismiss = { step = ShortcutStep.None },
        )
        ShortcutStep.Reset -> ConfirmDialog(
            title = stringResource(R.string.settings_remote_shortcuts_reset),
            message = stringResource(R.string.settings_remote_shortcuts_reset_confirm),
            confirmLabel = stringResource(R.string.common_reset),
            onConfirm = { vm.resetRemoteShortcuts(); step = ShortcutStep.None },
            onDismiss = { step = ShortcutStep.None },
        )
    }
}

/** "Press the button to use": takes the next button press. Back cancels; GoatTV's own buttons are refused. */
@Composable
private fun CaptureKeyDialog(reserved: Boolean, onKey: (Int) -> Unit, onDismiss: () -> Unit) {
    val colors = OwnTVTheme.colors
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(80); runCatching { focus.requestFocus() } }
    BackHandler { onDismiss() }
    Box(Modifier.fillMaxSize().modalScrim().trapAllFocusExit().focusGroup(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.dialogPanel(width = 460.dp, padding = 28.dp)
                .focusRequester(focus)
                .onPreviewKeyEvent { e ->
                    val n = e.nativeKeyEvent
                    when {
                        n.keyCode == KeyEvent.KEYCODE_BACK || n.keyCode == KeyEvent.KEYCODE_ESCAPE -> false // BackHandler
                        e.type == KeyEventType.KeyDown && n.repeatCount == 0 -> { onKey(n.keyCode); true }
                        else -> true // its release and repeats: nothing behind the dialog sees them
                    }
                }
                .focusable(),
        ) {
            Text(stringResource(R.string.settings_remote_shortcuts_press), style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
            Spacer(Modifier.height(10.dp))
            if (reserved) {
                Text(stringResource(R.string.settings_remote_shortcuts_reserved, stringResource(R.string.app_name)), style = MaterialTheme.typography.bodyMedium, color = colors.primary)
                Spacer(Modifier.height(8.dp))
            }
            Text(stringResource(R.string.settings_remote_shortcuts_press_hint), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun pressLabel(p: RemoteShortcutPress): String = stringResource(
    when (p) {
        RemoteShortcutPress.SHORT -> R.string.settings_remote_shortcuts_short
        RemoteShortcutPress.LONG -> R.string.settings_remote_shortcuts_long
    },
)

@Composable
internal fun actionLabel(a: RemoteShortcutAction): String {
    shortcutSection(a)?.let { return stringResource(R.string.settings_remote_shortcuts_open, stringResource(it.labelRes)) }
    return stringResource(
        when (a) {
            RemoteShortcutAction.CHANNEL_LIST -> R.string.settings_remote_shortcuts_channel_list
            RemoteShortcutAction.RECENT_CHANNELS -> R.string.settings_remote_shortcuts_recent_channels
            else -> R.string.settings_remote_shortcuts_favorite
        },
    )
}

@Composable
internal fun remoteKeyLabel(keyCode: Int): String {
    val res = when (keyCode) {
        KeyEvent.KEYCODE_GUIDE -> R.string.settings_remote_key_guide
        KeyEvent.KEYCODE_INFO -> R.string.settings_remote_key_info
        KeyEvent.KEYCODE_CAPTIONS -> R.string.settings_remote_key_captions
        KeyEvent.KEYCODE_PROG_RED -> R.string.settings_remote_key_red
        KeyEvent.KEYCODE_PROG_GREEN -> R.string.settings_remote_key_green
        KeyEvent.KEYCODE_PROG_YELLOW -> R.string.settings_remote_key_yellow
        KeyEvent.KEYCODE_PROG_BLUE -> R.string.settings_remote_key_blue
        KeyEvent.KEYCODE_BOOKMARK -> R.string.settings_remote_key_bookmark
        KeyEvent.KEYCODE_LAST_CHANNEL -> R.string.settings_remote_key_last_channel
        KeyEvent.KEYCODE_TV -> R.string.settings_remote_key_tv
        KeyEvent.KEYCODE_DVR -> R.string.settings_remote_key_dvr
        else -> null
    }
    return if (res != null) stringResource(res)
    else stringResource(R.string.settings_remote_key_button, RemoteShortcuts.keyName(keyCode))
}
