package tv.own.owntv.features.askai

import android.content.Context
import android.text.format.Formatter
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.core.diagnostics.CheckFinding
import tv.own.owntv.core.diagnostics.CodecSupport
import tv.own.owntv.core.diagnostics.DeviceCheck
import tv.own.owntv.core.diagnostics.DeviceCheckRules
import tv.own.owntv.core.diagnostics.DeviceFix
import tv.own.owntv.core.diagnostics.DiagCodec
import tv.own.owntv.core.diagnostics.FixReport
import tv.own.owntv.core.diagnostics.FixVerdict
import tv.own.owntv.core.diagnostics.Measured
import tv.own.owntv.core.diagnostics.NetworkTransport
import tv.own.owntv.core.diagnostics.ServiceFact
import tv.own.owntv.core.diagnostics.SyncOutcome
import tv.own.owntv.core.diagnostics.VodEngine
import tv.own.owntv.core.diagnostics.WhyNot
import tv.own.owntv.core.diagnostics.orNull
import tv.own.owntv.player.AudioOutputKind
import tv.own.owntv.player.DecoderKind
import tv.own.owntv.player.PlaybackFact
import tv.own.owntv.player.StreamEngine
import tv.own.owntv.ui.theme.OwnTVTheme
import java.text.NumberFormat
import java.util.Locale

/** What a finding says, with the next step. Fixed wording: the assistant never writes any of it. */
internal fun findingText(f: CheckFinding): Int = when (f) {
    CheckFinding.NO_INTERNET -> R.string.ask_ai_find_no_internet
    CheckFinding.ACCOUNT_REJECTED -> R.string.ask_ai_find_account_rejected
    CheckFinding.SERVICE_UNREACHABLE -> R.string.ask_ai_find_service_unreachable
    CheckFinding.NO_PLAYLIST -> R.string.ask_ai_find_no_playlist
    CheckFinding.PLAYBACK_REFUSED -> R.string.ask_ai_find_playback_refused
    CheckFinding.PLAYBACK_AUDIO_FAILED -> R.string.ask_ai_find_playback_audio
    CheckFinding.PLAYBACK_VIDEO_FAILED -> R.string.ask_ai_find_playback_video
    CheckFinding.PLAYBACK_FAILED -> R.string.ask_ai_find_playback_failed
    CheckFinding.WIFI_WEAK -> R.string.ask_ai_find_wifi_weak
    CheckFinding.CONNECTION_SLOW -> R.string.ask_ai_find_connection_slow
    CheckFinding.UNSTABLE_STREAM -> R.string.ask_ai_find_unstable_stream
    CheckFinding.UNSTABLE_CAUSE_UNKNOWN -> R.string.ask_ai_find_unstable_unknown
    CheckFinding.PICTURE_DROPS -> R.string.ask_ai_find_picture_drops
    CheckFinding.MEMORY_LOW -> R.string.ask_ai_find_memory_low
    CheckFinding.STORAGE_LOW -> R.string.ask_ai_find_storage_low
    CheckFinding.PLAYLIST_EMPTY -> R.string.ask_ai_find_playlist_empty
    CheckFinding.PLAYLIST_REFRESH_FAILED -> R.string.ask_ai_find_playlist_failed
    CheckFinding.GUIDE_MISSING -> R.string.ask_ai_find_guide_missing
    CheckFinding.GUIDE_EMPTY -> R.string.ask_ai_find_guide_empty
    CheckFinding.GUIDE_REFRESH_FAILED -> R.string.ask_ai_find_guide_failed
    CheckFinding.GUIDE_OLD -> R.string.ask_ai_find_guide_old
}

/** The measured values as label and text, every one present: a value that could not be measured says why. */
internal class DeviceCheckRows(private val context: Context, locale: Locale) {
    private val numbers = NumberFormat.getIntegerInstance(locale)
    private val decimals = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }

    private fun s(id: Int, vararg a: Any): String = context.getString(id, *a)
    private fun n(v: Number): String = numbers.format(v)
    private fun size(bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    private fun why(w: WhyNot): String = s(
        when (w) {
            WhyNot.NOTHING_PLAYED -> R.string.ask_ai_why_nothing_played
            WhyNot.NOT_REPORTED -> R.string.ask_ai_why_not_reported
            WhyNot.NOT_ON_WIFI -> R.string.ask_ai_why_not_wifi
            WhyNot.NOT_RUN -> R.string.ask_ai_why_not_run
            WhyNot.CHECK_FAILED -> R.string.ask_ai_why_failed
        },
    )

    private fun <T> value(m: Measured<T>, text: (T) -> String?): String = when (m) {
        is Measured.Value -> text(m.value) ?: why(WhyNot.NOT_REPORTED)
        is Measured.Unavailable -> why(m.why)
    }

    fun of(c: DeviceCheck): List<Pair<String, String>> = buildList {
        fun row(label: Int, text: String) = add(s(label) to text)
        row(R.string.ask_ai_row_device, value(c.device) { s(R.string.ask_ai_val_device, it.manufacturer, it.model, it.androidRelease) })
        row(R.string.ask_ai_row_app, c.app.versionName)
        row(R.string.ask_ai_row_storage, value(c.device) { if (it.storageTotalBytes <= 0) null else s(R.string.ask_ai_val_free, size(it.storageFreeBytes), size(it.storageTotalBytes)) })
        row(R.string.ask_ai_row_cache, value(c.imageCache) { s(R.string.ask_ai_val_used, size(it.usedBytes), size(it.maxBytes)) })
        row(R.string.ask_ai_row_memory, value(c.memory) { s(R.string.ask_ai_val_free, size(it.availableBytes), size(it.totalBytes)) })
        row(R.string.ask_ai_row_network, value(c.internet) { net ->
            val kind = transport(net.transport)
            when {
                !net.reachable -> s(R.string.ask_ai_val_no_internet)
                net.latencyMs == null -> kind
                else -> s(R.string.ask_ai_val_network, kind, n(net.latencyMs))
            }
        })
        row(R.string.ask_ai_row_wifi, value(c.wifiDbm) { dbm ->
            s(
                when {
                    dbm <= DeviceCheckRules.WEAK_WIFI_DBM -> R.string.ask_ai_val_wifi_weak
                    dbm <= DeviceCheckRules.FAIR_WIFI_DBM -> R.string.ask_ai_val_wifi_fair
                    else -> R.string.ask_ai_val_wifi_strong
                },
                n(dbm),
            )
        })
        row(R.string.ask_ai_row_speed, value(c.speed) { s(R.string.ask_ai_val_speed, decimals.format(it.downloadMbps)) })
        row(R.string.ask_ai_row_service, value(c.service) {
            s(
                when (it) {
                    is ServiceFact.Ok -> R.string.ask_ai_val_working
                    is ServiceFact.Rejected -> R.string.ask_ai_val_refused
                    is ServiceFact.Unreachable -> R.string.ask_ai_val_no_answer
                    ServiceFact.NoSource -> R.string.ask_ai_val_none
                },
            )
        })
        row(R.string.ask_ai_row_playlist, value(c.playlist) { if (!it.hasSource) s(R.string.ask_ai_val_none) else s(R.string.ask_ai_val_items, n(it.total), refresh(c.playlistSync.orNull)) })
        row(R.string.ask_ai_row_guide, value(c.guide) { g ->
            if (g.sourceCount == 0) s(R.string.ask_ai_val_none)
            else s(R.string.ask_ai_val_programmes, n(g.programmes), refresh(c.guideSync.orNull ?: if (g.lastSyncFailed) SyncOutcome.FAILED else null))
        })
        playback(c.playback, c)
    }

    private fun MutableList<Pair<String, String>>.playback(m: Measured<PlaybackFact>, c: DeviceCheck) {
        fun row(label: Int, text: (PlaybackFact) -> String?) = add(s(label) to value(m, text))
        add(
            s(R.string.ask_ai_row_player) to (
                m.orNull?.readout?.engine?.let { s(if (it == StreamEngine.MPV) R.string.diag_engine_mpv else R.string.diag_engine_exo) }
                    ?: value(c.player) { s(if (it.vodEngine == VodEngine.MPV) R.string.diag_engine_mpv else R.string.diag_engine_exo) }
                ),
        )
        row(R.string.ask_ai_row_video) { p ->
            p.readout?.video?.let { v ->
                join(
                    v.codec,
                    if (v.width != null && v.height != null) s(R.string.ask_ai_val_video_size, v.width, v.height) else null,
                    v.fps?.let { s(R.string.ask_ai_val_fps, decimals.format(it)) },
                )
            }
        }
        row(R.string.ask_ai_row_decoder) { p ->
            p.readout?.decoder?.let { d ->
                when {
                    d.hardware || d.kind == DecoderKind.HARDWARE -> s(R.string.ask_ai_val_hardware)
                    d.software || d.kind == DecoderKind.SOFTWARE -> s(R.string.ask_ai_val_software)
                    else -> d.name // the kind is not known: only the name is
                }
            }
        }
        row(R.string.ask_ai_row_dropped) { p -> p.droppedFrames?.let(::n) }
        row(R.string.ask_ai_row_loading) { p -> s(R.string.ask_ai_val_counts, n(p.recentRebuffers), n(p.totalRebuffers)) }
        row(R.string.ask_ai_row_reconnects) { p -> s(R.string.ask_ai_val_counts, n(p.recentReconnects), n(p.totalReconnects)) }
        row(R.string.ask_ai_row_error) { p -> s(if (p.failed) R.string.ask_ai_val_yes else R.string.ask_ai_val_none) }
        row(R.string.ask_ai_row_audio) { p ->
            join(
                p.readout?.audio?.codec,
                p.readout?.audio?.channelCount?.let { s(R.string.ask_ai_val_channels, n(it)) },
                p.readout?.audio?.let { p.readout.audioOutput }?.let { s(if (it == AudioOutputKind.PASSTHROUGH) R.string.ask_ai_val_passthrough else R.string.ask_ai_val_decoded) },
            )
        }
        row(R.string.ask_ai_row_audio_tracks) { p -> p.readout?.audioTracks?.let(::n) }
        add(
            s(R.string.ask_ai_row_dolby) to value(c.device) { d ->
                val known = listOf(DiagCodec.AC3, DiagCodec.EAC3).mapNotNull { d.codecs[it] }
                if (known.isEmpty()) null
                else s(if (known.any { it == CodecSupport.SUPPORTED }) R.string.ask_ai_val_dolby_yes else R.string.ask_ai_val_dolby_no)
            },
        )
    }

    private fun join(vararg parts: String?): String? = parts.filterNot { it.isNullOrBlank() }.joinToString(" · ").ifBlank { null }

    private fun transport(t: NetworkTransport): String = s(
        when (t) {
            NetworkTransport.WIFI -> R.string.ask_ai_val_wifi
            NetworkTransport.ETHERNET -> R.string.ask_ai_val_ethernet
            else -> R.string.ask_ai_val_other
        },
    )

    private fun refresh(o: SyncOutcome?): String = s(
        when (o) {
            SyncOutcome.SUCCEEDED -> R.string.ask_ai_val_refresh_ok
            SyncOutcome.FAILED -> R.string.ask_ai_val_refresh_failed
            SyncOutcome.RUNNING -> R.string.ask_ai_val_refresh_running
            null -> R.string.ask_ai_val_refresh_unknown
        },
    )
}

internal fun fixLabel(f: DeviceFix): Int = when (f) {
    DeviceFix.RETRY_PLAYBACK -> R.string.ask_ai_fix_retry
    DeviceFix.OTHER_AUDIO_TRACK -> R.string.ask_ai_fix_audio
    DeviceFix.SWITCH_PLAYER -> R.string.ask_ai_fix_player
    DeviceFix.REFRESH_PLAYLIST -> R.string.ask_ai_fix_playlist
    DeviceFix.REFRESH_GUIDE -> R.string.ask_ai_fix_guide
    DeviceFix.CLEAR_IMAGES -> R.string.ask_ai_fix_images
    DeviceFix.OPEN_PLAYLISTS -> R.string.ask_ai_fix_open_playlists
    DeviceFix.OPEN_GUIDES -> R.string.ask_ai_fix_open_guides
    DeviceFix.OPEN_PLAYER_SETTINGS -> R.string.ask_ai_fix_open_player
}

/** What the customer agrees to, in plain words. */
private fun fixQuestion(f: DeviceFix): Int = when (f) {
    DeviceFix.RETRY_PLAYBACK -> R.string.ask_ai_fix_ask_retry
    DeviceFix.OTHER_AUDIO_TRACK -> R.string.ask_ai_fix_ask_audio
    DeviceFix.SWITCH_PLAYER -> R.string.ask_ai_fix_ask_player
    else -> R.string.ask_ai_action_confirm
}

private fun verdictText(r: FixReport): Int = when (r.verdict) {
    FixVerdict.FIXED -> R.string.ask_ai_fix_result_fixed
    FixVerdict.NOT_FIXED -> R.string.ask_ai_fix_result_same
    FixVerdict.TOO_EARLY -> if (r.fix == DeviceFix.SWITCH_PLAYER) R.string.ask_ai_fix_result_player else R.string.ask_ai_fix_result_early
    FixVerdict.STILL_RUNNING -> R.string.ask_ai_fix_result_running
    FixVerdict.CANNOT_TELL -> R.string.ask_ai_fix_result_unknown
    FixVerdict.NOT_DONE -> R.string.ask_ai_fix_result_not_done
}

/** The one sentence shown in the conversation and over the player, and spoken. */
@Composable
internal fun checkSummary(a: AskAiAnswer.DeviceCheckResult): String = stringResource(
    when {
        a.running != null -> R.string.ask_ai_fix_working
        a.confirming != null -> fixQuestion(a.confirming)
        a.report != null -> verdictText(a.report)
        else -> a.findings.firstOrNull()?.let(::findingText) ?: R.string.ask_ai_check_clear
    },
)

/** The steps as buttons, "Do it?" for one that asks first, or nothing while one runs. The first button takes [focus]. */
@Composable
internal fun FixButtons(
    a: AskAiAnswer.DeviceCheckResult, focus: FocusRequester,
    onFix: (DeviceFix) -> Unit, onConfirm: (Boolean) -> Unit, onContactSupport: () -> Unit,
    rest: @Composable (firstTaken: Boolean) -> Unit = {},
) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        when {
            a.running != null -> Unit
            a.confirming != null -> {
                ActionButton(stringResource(R.string.ask_ai_action_yes), primary = true, onClick = { onConfirm(true) })
                ActionButton(stringResource(R.string.ask_ai_action_no), primary = false, onClick = { onConfirm(false) }, modifier = Modifier.focusRequester(focus)) // a hurried second OK changes nothing
            }
            else -> {
                a.offers.forEachIndexed { i, f ->
                    ActionButton(stringResource(fixLabel(f)), primary = i == 0, onClick = { onFix(f) }, modifier = if (i == 0) Modifier.focusRequester(focus) else Modifier)
                }
                if (a.contactSupport) {
                    ActionButton(
                        stringResource(R.string.ask_ai_fix_contact), primary = a.offers.isEmpty(), onClick = onContactSupport,
                        modifier = if (a.offers.isEmpty()) Modifier.focusRequester(focus) else Modifier,
                    )
                }
                rest(a.offers.isNotEmpty() || a.contactSupport)
            }
        }
    }
}

/** The device check's answer: what was found, then everything that was measured (and what could not be). */
@Composable
internal fun DeviceCheckPanel(a: AskAiAnswer.DeviceCheckResult, onAgain: () -> Unit, onSpeedTest: () -> Unit, focus: FocusRequester,
    onFix: (DeviceFix) -> Unit, onConfirm: (Boolean) -> Unit, onContactSupport: () -> Unit) {
    val colors = OwnTVTheme.colors
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val rows = remember(a, locale) { DeviceCheckRows(context, locale).of(a.check) }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            ScrollingAnswer(a) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Sparkle(colors.primary, Modifier.size(28.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.ask_ai_check_title), style = MaterialTheme.typography.titleLarge, color = colors.onSurface, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(12.dp))
                if (a.running != null || a.confirming != null || a.report != null) {
                    Text(checkSummary(a), style = MaterialTheme.typography.titleMedium, color = colors.primary)
                    Spacer(Modifier.height(12.dp))
                }
                if (a.findings.isEmpty()) {
                    Text(stringResource(R.string.ask_ai_check_clear), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                } else {
                    a.findings.forEach { f ->
                        Text(stringResource(findingText(f)), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.padding(bottom = 10.dp))
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.ask_ai_check_readings), style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                Spacer(Modifier.height(6.dp))
                rows.forEach { (label, value) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(label, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.width(190.dp))
                        Text(value, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, modifier = Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.ask_ai_check_local), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(14.dp))
        // The buttons change under the remote (asking, running, done): the focus follows them.
        androidx.compose.runtime.LaunchedEffect(a) {
            if (a.running == null) { kotlinx.coroutines.delay(60); runCatching { focus.requestFocus() } }
        }
        FixButtons(a, focus, onFix, onConfirm, onContactSupport) { firstTaken ->
            ActionButton(stringResource(R.string.ask_ai_check_again), primary = !firstTaken, onClick = onAgain, modifier = if (firstTaken) Modifier else Modifier.focusRequester(focus))
            ActionButton(stringResource(R.string.ask_ai_check_speed_test), primary = false, onClick = onSpeedTest)
        }
    }
}
