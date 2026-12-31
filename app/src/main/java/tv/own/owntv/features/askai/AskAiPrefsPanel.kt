package tv.own.owntv.features.askai

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import tv.own.owntv.R
import tv.own.owntv.features.versions.ModalFocusHandoff
import tv.own.owntv.ui.components.dialogPanel
import tv.own.owntv.ui.theme.OwnTVTheme
import java.util.Locale

/**
 * Ask AI preferences of the active profile: which country's channels come first, whether picks are personal, and
 * forgetting what Ask AI learned. Same modal pattern as the voice panel (focus stays inside, Back closes).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AskAiPrefsPanel(
    prefs: AskAiProfileSettings,
    onRegion: (String?) -> Unit,
    onPersonalized: (Boolean) -> Unit,
    onReset: () -> Unit,
    onAnnouncements: (Boolean) -> Unit,
    onQuietHours: (AskAiQuietHours) -> Unit,
    returnFocus: FocusRequester,
    onDismiss: () -> Unit,
) {
    val colors = OwnTVTheme.colors
    val handoff = remember { ModalFocusHandoff() }
    val first = remember { FocusRequester() }
    val privacyFocus = remember { FocusRequester() }
    var privacy by remember { mutableStateOf(false) }
    var resetDone by remember { mutableStateOf(false) }
    val appLocale = LocalConfiguration.current.locales[0]
    val close = { handoff.handBack(returnFocus); onDismiss() }

    LaunchedEffect(Unit) {
        androidx.compose.runtime.withFrameNanos { }
        if (runCatching { first.requestFocus() }.isFailure) { delay(50); runCatching { first.requestFocus() } }
    }
    BackHandler { close() }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .focusProperties { onExit = { if (!handoff.released) cancelFocusChange() } }
            .focusGroup(),
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.dialogPanel(width = 660.dp, padding = 26.dp)) {
            Text(stringResource(R.string.ask_ai_prefs_title), style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.ask_ai_prefs_body), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            Column(Modifier.heightIn(max = 430.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Label(stringResource(R.string.ask_ai_prefs_personal))
                Text(stringResource(R.string.ask_ai_prefs_personal_body), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Choice(stringResource(R.string.ask_ai_prefs_on), prefs.personalized, Modifier.focusRequester(first)) { onPersonalized(true) }
                    Choice(stringResource(R.string.ask_ai_prefs_off), !prefs.personalized) { onPersonalized(false) }
                }
                Choice(stringResource(if (resetDone) R.string.ask_ai_prefs_reset_done else R.string.ask_ai_prefs_reset), selected = false) {
                    onReset(); resetDone = true
                }
                Label(stringResource(R.string.ask_ai_announce_title))
                Text(stringResource(R.string.ask_ai_announce_body), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Choice(stringResource(R.string.ask_ai_prefs_on), prefs.announcements) { onAnnouncements(true) }
                    Choice(stringResource(R.string.ask_ai_prefs_off), !prefs.announcements) { onAnnouncements(false) }
                }
                if (prefs.announcements) {
                    Label(stringResource(R.string.ask_ai_announce_quiet))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AskAiQuietHours.entries.forEach { q ->
                            val label = if (q == AskAiQuietHours.OFF) stringResource(R.string.ask_ai_announce_quiet_none)
                            else stringResource(R.string.ask_ai_announce_quiet_range, hourText(q.from), hourText(q.to))
                            Choice(label, prefs.quietHours == q) { onQuietHours(q) }
                        }
                    }
                }
                Label(stringResource(R.string.ask_ai_prefs_region))
                Text(stringResource(R.string.ask_ai_prefs_region_body), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AskAiChannelRegion.CHOICES.forEach { code ->
                        Choice(countryName(code, appLocale), prefs.region == code) { onRegion(code) }
                    }
                    Choice(stringResource(R.string.ask_ai_prefs_region_any), prefs.region == null) { onRegion(null) }
                }
                Choice(stringResource(R.string.ask_ai_privacy_title), selected = false, Modifier.padding(top = 6.dp).focusRequester(privacyFocus)) { privacy = true }
            }
            Spacer(Modifier.height(16.dp))
            Choice(stringResource(R.string.ask_ai_voice_done), selected = false) { close() }
        }
        if (privacy) AskAiPrivacyNotice(button = R.string.settings_close, onButton = { privacy = false }, onBack = { privacy = false }, returnFocus = privacyFocus)
    }
}

/** An hour as this TV shows the time (10:00 PM or 22:00). */
@Composable
private fun hourText(hour: Int): String {
    val context = androidx.compose.ui.platform.LocalContext.current
    val time = java.util.Calendar.getInstance().apply { set(java.util.Calendar.HOUR_OF_DAY, hour); set(java.util.Calendar.MINUTE, 0) }.time
    return android.text.format.DateFormat.getTimeFormat(context).format(time)
}

/** A region code's country name in the app's language ("UK" is ISO "GB"). */
private fun countryName(code: String, locale: Locale): String =
    Locale("", if (code == "UK") "GB" else code).getDisplayCountry(locale).ifBlank { code }
