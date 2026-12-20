package tv.own.owntv.features.versions

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

/**
 * Swallows OK/Enter for a moment after a version was chosen.
 *
 * Choosing in the version picker hands focus back (to the control that opened it, or one that stays on
 * screen) and starts playback or a version switch. A quick double OK on the remote then sent the second
 * press wherever focus was at that instant — the top bar's Search chip in 4.6.1 RC2, which opened Search
 * behind the film; or the opener, which would open the picker again or start the episode twice. For
 * [windowMs] after [arm], confirm keys are dropped (both the press and its release, so no click can
 * form). Other keys, and every key after the window, pass as usual.
 */
class ConfirmKeyGuard(private val windowMs: Long = WINDOW_MS) {
    private var armedAt: Long = Long.MIN_VALUE

    /** A choice was just made at [nowUptimeMs] (SystemClock.uptimeMillis, the key events' clock). */
    fun arm(nowUptimeMs: Long) { armedAt = nowUptimeMs }

    fun swallows(isConfirmKey: Boolean, eventUptimeMs: Long): Boolean {
        if (!isConfirmKey || armedAt == Long.MIN_VALUE) return false
        val age = eventUptimeMs - armedAt
        return age in 0 until windowMs
    }

    companion object {
        /** Longer than a fast double press on a TV remote (~150–300 ms), short enough to go unnoticed. */
        const val WINDOW_MS = 600L

        fun isConfirm(key: Key): Boolean = key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter
    }
}

/**
 * The one guard version pickers arm on a choice ([VersionPicker]); applied at the shell's root, so the
 * swallowed press cannot land anywhere in the window — the top bar included.
 */
object VersionChoiceKeyGuard {
    val guard = ConfirmKeyGuard()
    fun armNow() = guard.arm(android.os.SystemClock.uptimeMillis())
}

/** Applies [guard] to every key event that reaches this subtree (see [ConfirmKeyGuard]). */
fun Modifier.swallowConfirmKeys(guard: ConfirmKeyGuard): Modifier = onPreviewKeyEvent { event ->
    guard.swallows(ConfirmKeyGuard.isConfirm(event.key), event.nativeKeyEvent.eventTime)
}

/**
 * Swallows OK/Enter until the remote's OK is released, once something armed it while OK was still held.
 *
 * Ask AI's "Hold OK to ask" opens over the video while the customer's finger is still on OK: the key's repeats and
 * its release would otherwise reach whatever Ask AI focuses first and press it. Applied at the shell's root, like
 * [VersionChoiceKeyGuard]. A release that never comes (focus left the window) is forgotten after [MAX_HOLD_MS].
 */
object HeldConfirmKeyGuard {
    private const val MAX_HOLD_MS = 10_000L
    private var armedAt: Long = Long.MIN_VALUE

    /**
     * True between an OK press and its release, as seen at the shell's root (which sees every key, wherever focus
     * is). The player's controls move focus on the press, so their own handler can miss a quick release.
     */
    @Volatile
    var isHeld: Boolean = false
        private set

    fun armNow() { armedAt = android.os.SystemClock.uptimeMillis() }

    /** Records where the OK key is; call for every key event at the root, before [swallows]. */
    fun track(isConfirmKey: Boolean, isPress: Boolean, isRelease: Boolean) {
        if (!isConfirmKey) return
        if (isPress) isHeld = true
        if (isRelease) isHeld = false
    }

    /** True when this event must be dropped; the release that ends the hold is dropped too and disarms. */
    fun swallows(isConfirmKey: Boolean, isRelease: Boolean, eventUptimeMs: Long): Boolean {
        if (!isConfirmKey || armedAt == Long.MIN_VALUE) return false
        if (eventUptimeMs - armedAt > MAX_HOLD_MS) { armedAt = Long.MIN_VALUE; return false }
        if (isRelease) armedAt = Long.MIN_VALUE
        return true
    }
}

/** Applies [HeldConfirmKeyGuard] to every key event that reaches this subtree. */
fun Modifier.swallowHeldConfirmKey(): Modifier = onPreviewKeyEvent { event ->
    HeldConfirmKeyGuard.track(
        ConfirmKeyGuard.isConfirm(event.key),
        isPress = event.type == androidx.compose.ui.input.key.KeyEventType.KeyDown,
        isRelease = event.type == androidx.compose.ui.input.key.KeyEventType.KeyUp,
    )
    HeldConfirmKeyGuard.swallows(
        ConfirmKeyGuard.isConfirm(event.key),
        event.type == androidx.compose.ui.input.key.KeyEventType.KeyUp,
        event.nativeKeyEvent.eventTime,
    )
}
