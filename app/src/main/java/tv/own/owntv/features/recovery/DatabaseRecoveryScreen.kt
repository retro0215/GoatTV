package tv.own.owntv.features.recovery

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.Text
import androidx.compose.ui.res.stringResource
import tv.own.owntv.R
import kotlinx.coroutines.launch

/**
 * Shown instead of the shell when the database cannot be opened — a migration that failed, or a file
 * SQLite refuses. The app used to wipe itself in this situation (`fallbackToDestructiveMigration`);
 * it no longer does, so the user's data is still on the device and the fix is a code fix, not a
 * reinstall. This screen says exactly that and offers a retry, with a clearly-labelled last-resort
 * reset that only happens if the user asks for it twice.
 */
@Composable
fun DatabaseRecoveryScreen(
    message: String?,
    onRetry: () -> Unit,
    onResetData: () -> Unit,
) {
    var confirmingReset by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Box(Modifier.fillMaxSize().background(Color(0xFF0B0B0D)), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = 760.dp).padding(48.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.recovery_title, stringResource(R.string.app_name)), fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text(
                stringResource(R.string.recovery_data_safe_full),
                fontSize = 18.sp,
                color = Color(0xFFCFCFD6),
            )
            if (!message.isNullOrBlank()) {
                Text(message, fontSize = 14.sp, color = Color(0xFF8A8A94))
            }
            Button(onClick = onRetry, modifier = Modifier.focusRequester(focus).focusable()) {
                Text(stringResource(R.string.recovery_retry))
            }
            Text(
                stringResource(R.string.recovery_backup_hint),
                fontSize = 14.sp,
                color = Color(0xFF8A8A94),
            )
            Button(onClick = { if (confirmingReset) onResetData() else confirmingReset = true }) {
                Text(stringResource(if (confirmingReset) R.string.recovery_confirm_reset else R.string.recovery_reset))
            }
        }
    }
}

/**
 * DATA-001: shown when SQLite reported a damaged database (instead of the old silent delete) or a repair was
 * interrupted. [onRepair] runs off the main thread and returns the honest outcome; nothing is deleted at any step.
 * "Start fresh" is the same twice-confirmed last resort as before, and now keeps the old database as a copy.
 */
@Composable
fun DatabaseRepairScreen(
    attemptsLeft: Int,
    initialResult: tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome?,
    lost: String?,
    onRepair: suspend () -> tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome,
    onContinue: () -> Unit,
    onStartFresh: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf(initialResult) }
    var left by remember { androidx.compose.runtime.mutableIntStateOf(attemptsLeft) }
    var confirmingReset by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(running, result) { runCatching { focus.requestFocus() } }

    val r = result
    val done = r != null && r.succeeded
    Box(Modifier.fillMaxSize().background(Color(0xFF0B0B0D)), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = 760.dp).padding(48.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.recovery_damaged_title, stringResource(R.string.app_name)), fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
            if (r == null || !done) Text(stringResource(R.string.recovery_damaged_body), fontSize = 18.sp, color = Color(0xFFCFCFD6))
            when {
                running -> Text(stringResource(R.string.recovery_repairing), fontSize = 18.sp, color = Color.White)
                r != null -> Text(outcomeText(context, r, lost), fontSize = 18.sp, color = Color.White)
                left <= 0 -> Text(stringResource(R.string.recovery_attempts_exhausted), fontSize = 18.sp, color = Color.White)
            }
            if (!running) {
                if (done) {
                    Button(onClick = onContinue, modifier = Modifier.focusRequester(focus).focusable()) {
                        Text(stringResource(R.string.recovery_continue))
                    }
                } else {
                    if (left > 0) {
                        Button(
                            onClick = {
                                running = true
                                scope.launch {
                                    val o = onRepair()
                                    if (o.kind != tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.LOW_STORAGE) left -= 1
                                    result = o
                                    running = false
                                }
                            },
                            modifier = Modifier.focusRequester(focus).focusable(),
                        ) { Text(stringResource(R.string.recovery_repair)) }
                    }
                    Text(stringResource(R.string.recovery_backup_hint), fontSize = 14.sp, color = Color(0xFF8A8A94))
                    Button(onClick = { if (confirmingReset) onStartFresh() else confirmingReset = true }) {
                        Text(stringResource(if (confirmingReset) R.string.recovery_confirm_reset else R.string.recovery_reset))
                    }
                }
            }
        }
    }
}

private fun outcomeText(
    context: android.content.Context,
    o: tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome,
    lost: String?,
): String {
    return when (o.kind) {
        tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.RECOVERED_ALL -> context.getString(R.string.recovery_result_all)
        tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.RECOVERED_CUSTOMER_DATA -> context.getString(R.string.recovery_result_customer)
        tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.RECOVERED_CATALOG_PARTIAL -> context.getString(R.string.recovery_result_catalog)
        tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.RECOVERED_PARTIAL ->
            context.getString(R.string.recovery_result_partial, lostList(context, o.report?.permanentLosses?.map { it.table } ?: lost?.split(',').orEmpty()))
        tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.NO_DAMAGE -> context.getString(R.string.recovery_result_no_damage)
        tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.LOW_STORAGE ->
            context.getString(R.string.recovery_result_low_storage, android.text.format.Formatter.formatShortFileSize(context, o.neededBytes))
        tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.FAILED -> context.getString(R.string.recovery_result_failed)
        tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.GAVE_UP -> context.getString(R.string.recovery_attempts_exhausted)
    }
}

/** Customer-facing names for the permanent tables a repair could not fully recover. */
private fun lostList(context: android.content.Context, tables: List<String>): String = tables.map { t ->
    when (t) {
        "profiles" -> R.string.recovery_lost_profiles
        "sources", "profile_source" -> R.string.recovery_lost_playlists
        "favorites" -> R.string.recovery_lost_favorites
        "watch_history", "playback_progress" -> R.string.recovery_lost_history
        "downloads" -> R.string.recovery_lost_downloads
        "reminders" -> R.string.recovery_lost_reminders
        else -> R.string.recovery_lost_other
    }
}.distinct().joinToString(", ") { context.getString(it) }
