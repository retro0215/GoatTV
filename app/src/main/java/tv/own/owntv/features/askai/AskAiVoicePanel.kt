package tv.own.owntv.features.askai

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import tv.own.owntv.R
import tv.own.owntv.features.versions.ModalFocusHandoff
import tv.own.owntv.ui.components.FocusableSurface
import tv.own.owntv.ui.components.dialogPanel
import tv.own.owntv.ui.theme.OwnTVTheme
import java.util.Locale

/** The languages Ask AI speaks (the app's translated languages). */
internal val ASK_AI_VOICE_LANGUAGES = listOf("en", "es", "fr")

/**
 * Spoken replies: on/off, speed, and a voice per language from the voices installed on this TV, each with a sample.
 * Same modal pattern as the version picker: focus stays inside, Back closes, focus returns to the Voice button.
 */
@Composable
internal fun AskAiVoicePanel(
    voice: AskAiVoiceUi,
    speaker: AskAiSpeaker,
    onMode: (AskAiVoiceMode) -> Unit,
    onPremiumVoice: (AskAiPremiumVoice) -> Unit,
    onHoldOk: (Boolean) -> Unit,
    premiumSource: AskAiPremiumVoiceSource?,
    onRate: (AskAiVoiceRate) -> Unit,
    onVoice: (language: String, name: String?) -> Unit,
    returnFocus: FocusRequester,
    onDismiss: () -> Unit,
) {
    val colors = OwnTVTheme.colors
    val handoff = remember { ModalFocusHandoff() }
    val first = remember { FocusRequester() }
    val appLanguage = LocalConfiguration.current.locales[0].language
    var language by remember { mutableStateOf(if (appLanguage in ASK_AI_VOICE_LANGUAGES) appLanguage else "en") }
    var options by remember { mutableStateOf<List<AskAiVoiceOption>?>(null) }
    val sample = sampleText(language)
    val close = { speaker.stop(); handoff.handBack(returnFocus); onDismiss() }
    // Samples are heard even with Text only selected (the customer is choosing), always with Standard Voice.
    val standard = voice.settings.copy(mode = AskAiVoiceMode.STANDARD)

    LaunchedEffect(Unit) {
        androidx.compose.runtime.withFrameNanos { }
        if (runCatching { first.requestFocus() }.isFailure) { delay(50); runCatching { first.requestFocus() } }
    }
    LaunchedEffect(language) { options = null; options = speaker.voices(language) }
    BackHandler { close() }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .focusProperties { onExit = { if (!handoff.released) cancelFocusChange() } }
            .focusGroup(),
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.dialogPanel(width = 620.dp, padding = 26.dp)) {
            Text(stringResource(R.string.ask_ai_voice_title), style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.ask_ai_voice_body), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            Column(Modifier.heightIn(max = 430.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Label(stringResource(R.string.ask_ai_voice_on))
                // Three modes: Text Only, Standard Voice (this TV, free) and Premium AI Voice (only when the brand offers it).
                val mode = voice.settings.mode
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Choice(stringResource(R.string.ask_ai_voice_off), mode == AskAiVoiceMode.TEXT, Modifier.focusRequester(first)) { speaker.stop(); onMode(AskAiVoiceMode.TEXT) }
                    Choice(stringResource(R.string.ask_ai_voice_mode_standard), mode == AskAiVoiceMode.STANDARD || (mode == AskAiVoiceMode.PREMIUM && !voice.premiumAllowed)) {
                        onMode(AskAiVoiceMode.STANDARD)
                        speaker.speak(sample, Locale(language), standard)
                    }
                    if (voice.premiumAllowed) {
                        Choice(stringResource(R.string.ask_ai_voice_mode_premium), mode == AskAiVoiceMode.PREMIUM) {
                            onMode(AskAiVoiceMode.PREMIUM)
                            speaker.speak(sample, Locale(language), voice.settings.copy(mode = AskAiVoiceMode.PREMIUM), premiumSource)
                        }
                    }
                }
                if (voice.premiumAllowed && mode == AskAiVoiceMode.PREMIUM) {
                    Text(stringResource(R.string.ask_ai_voice_premium_note, stringResource(R.string.app_name)), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Label(stringResource(R.string.ask_ai_voice_premium_label))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AskAiPremiumVoice.entries.forEach { pv ->
                            Choice(stringResource(if (pv == AskAiPremiumVoice.FEMALE) R.string.ask_ai_voice_premium_female else R.string.ask_ai_voice_premium_male), voice.settings.premiumVoice == pv) {
                                onPremiumVoice(pv)
                                speaker.speak(sample, Locale(language), voice.settings.copy(mode = AskAiVoiceMode.PREMIUM, premiumVoice = pv), premiumSource)
                            }
                        }
                    }
                }
                Label(stringResource(R.string.ask_ai_shortcut_label))
                Text(stringResource(R.string.ask_ai_shortcut_body), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Choice(stringResource(R.string.ask_ai_shortcut_hold_ok), voice.settings.holdOkShortcut) { onHoldOk(true) }
                    Choice(stringResource(R.string.ask_ai_shortcut_off), !voice.settings.holdOkShortcut) { onHoldOk(false) }
                }
                Label(stringResource(R.string.ask_ai_voice_speed))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AskAiVoiceRate.entries.forEach { rate ->
                        Choice(stringResource(rateLabel(rate)), voice.settings.rate == rate) {
                            onRate(rate)
                            speaker.speak(sample, Locale(language), standard.copy(rate = rate))
                        }
                    }
                }
                Label(stringResource(R.string.ask_ai_voice_language))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ASK_AI_VOICE_LANGUAGES.forEach { lang ->
                        Choice(languageName(lang), language == lang) { speaker.stop(); language = lang }
                    }
                }
                Label(stringResource(R.string.ask_ai_voice_choice))
                val list = options
                when {
                    list == null -> Text(stringResource(R.string.ask_ai_voice_loading), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    list.isEmpty() -> Text(stringResource(R.string.ask_ai_voice_none), style = MaterialTheme.typography.bodyMedium, color = colors.tertiary)
                    else -> {
                        val picked = voice.settings.voices[language]
                        Choice(stringResource(R.string.ask_ai_voice_automatic), picked == null, Modifier.fillMaxWidth()) {
                            onVoice(language, null)
                            speaker.speak(sample, Locale(language), standard.copy(voices = voice.settings.voices - language))
                        }
                        list.take(MAX_VOICES).forEachIndexed { i, o ->
                            val label = if (o.highQuality) stringResource(R.string.ask_ai_voice_option_hq, i + 1) else stringResource(R.string.ask_ai_voice_option, i + 1)
                            Choice(label, picked == o.name, Modifier.fillMaxWidth()) {
                                onVoice(language, o.name)
                                speaker.speak(sample, Locale(language), standard.copy(voices = voice.settings.voices + (language to o.name)))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Choice(stringResource(R.string.ask_ai_voice_done), selected = false) { close() }
        }
    }
}

@Composable
internal fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = OwnTVTheme.colors.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
}

@Composable
internal fun Choice(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = OwnTVTheme.colors
    FocusableSurface(
        onClick = onClick,
        modifier = modifier,
        selected = selected,
        shape = RoundedCornerShape(14.dp),
        focusedContainerColor = colors.primaryContainer,
        unfocusedContainerColor = colors.surfaceContainer.copy(alpha = 0.7f),
        selectedContainerColor = colors.secondaryContainer,
    ) { focused ->
        Text(
            (if (selected) "✓ " else "") + text,
            style = MaterialTheme.typography.labelLarge,
            color = if (focused) colors.onPrimaryContainer else colors.onSurface,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
        )
    }
}

private fun rateLabel(rate: AskAiVoiceRate): Int = when (rate) {
    AskAiVoiceRate.SLOWER -> R.string.ask_ai_voice_slower
    AskAiVoiceRate.NORMAL -> R.string.ask_ai_voice_normal
    AskAiVoiceRate.FASTER -> R.string.ask_ai_voice_faster
}

/** A language's own name in that language ("Español"), as the language settings list them. */
private fun languageName(tag: String): String = Locale(tag).let { it.getDisplayLanguage(it) }.replaceFirstChar { it.titlecase(Locale(tag)) }

/** The sample sentence in [language], whatever language the app is in. */
@Composable
private fun sampleText(language: String): String {
    val context = LocalContext.current
    val current = LocalConfiguration.current
    return remember(language, current) {
        val config = Configuration(current).apply { setLocale(Locale(language)) }
        context.createConfigurationContext(config).getString(R.string.ask_ai_voice_sample)
    }
}

private const val MAX_VOICES = 8
