package tv.own.owntv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import tv.own.owntv.ui.components.OwnTVSpinner

/** After this long without the first screen, the startup window adds a spinner (no "done" wording). */
internal const val STARTUP_LOADING_HINT_MS = 3_000L

/** Size of the brand mark: the visible area of the system splash icon, so the hand-off does not jump. */
private const val STARTUP_MARK_DP = 160

/**
 * ANR-001: the first screen while the shell's dependencies are built off the main thread. It looks like the system
 * splash (the brand's window colour and splash mark), holds focus so the window takes input at once, and reads no
 * profile, catalog or player state, so nothing behind the profile gate can appear here. D-pad and Enter have nothing
 * to act on; Back keeps the Activity's default behaviour.
 *
 * The splash mark is decoded on an I/O thread (some brands ship a 2 MB PNG); until then only the colour shows.
 */
@Composable
internal fun StartupWindow() {
    val context = LocalContext.current
    val mark by produceState<ImageBitmap?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val px = (STARTUP_MARK_DP * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
                androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_splash_mark)?.toBitmap(px, px)?.asImageBitmap()
            }.getOrNull()
        }
    }
    val showSpinner by produceState(false) {
        delay(STARTUP_LOADING_HINT_MS)
        value = true
    }
    val focus = remember { FocusRequester() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colorResource(R.color.owntv_window_bg))
            .focusRequester(focus)
            .focusable(),
        contentAlignment = Alignment.Center,
    ) {
        mark?.let { Image(bitmap = it, contentDescription = null, modifier = Modifier.size(STARTUP_MARK_DP.dp)) }
        if (showSpinner) {
            OwnTVSpinner(
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 64.dp),
                sizeDp = 36,
                color = Color.White.copy(alpha = 0.8f),
            )
        }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
}
