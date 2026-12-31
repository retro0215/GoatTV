package tv.own.owntv.core.remote

import android.view.KeyEvent

/**
 * P2-D: the one place remote shortcuts act. MainActivity's window callback offers it every key before Compose sees
 * it; it answers true only for a key the customer assigned that has a shortcut where the remote is being used
 * ([scope]). Everything else goes on unchanged, so with no shortcuts (the default) nothing is different.
 *
 * Dialogs (the shortcut editor's "press a button" step included) have their own window, so their keys never come
 * here. Main thread only: key dispatch, the shell's effects and the handlers all run there.
 */
object RemoteShortcutDispatcher {

    /** The customer's shortcuts, from settings (the shell keeps this current). */
    @Volatile var bindings: List<RemoteShortcutBinding> = RemoteShortcuts.defaults

    /**
     * Set by the shell: [RemoteShortcutScope.BROWSE] on the screens, [RemoteShortcutScope.NONE] in Multiscreen and
     * Ask AI. While [playerShown] the player's own [playerScope] applies instead.
     */
    @Volatile var browseScope: RemoteShortcutScope = RemoteShortcutScope.NONE
    @Volatile var playerShown: Boolean = false

    /** Set by the fullscreen player's controls while they are mounted: live or VOD, NONE while a panel is open. */
    @Volatile var playerScope: RemoteShortcutScope = RemoteShortcutScope.NONE

    val scope: RemoteShortcutScope get() = if (playerShown) playerScope else browseScope

    /** Run an action; false when it cannot run right now (a section the brand hides, no channel playing...). */
    @Volatile var browseHandler: ((RemoteShortcutAction) -> Boolean)? = null
    @Volatile var playerHandler: ((RemoteShortcutAction) -> Boolean)? = null

    /** Told about every key taken here, because the shell's own key handler never sees it. */
    @Volatile var onKeyTaken: (() -> Unit)? = null

    /** True while Settings -> Remote shortcuts is open: no shortcut acts there, every button reaches the editor. */
    @Volatile var paused: Boolean = false

    private val presses = RemoteShortcutPresses()

    fun dispatch(event: KeyEvent): Boolean {
        val b = bindings
        if (b.isEmpty() || paused) return false
        val scope = scope
        val outcome = when (event.action) {
            KeyEvent.ACTION_DOWN -> presses.onKeyDown(b, scope, event.keyCode, event.repeatCount, event.downTime, event.eventTime)
            KeyEvent.ACTION_UP -> presses.onKeyUp(
                b, scope, event.keyCode,
                canceled = event.flags and KeyEvent.FLAG_CANCELED != 0,
                downTime = event.downTime, eventTime = event.eventTime,
            )
            else -> RemoteShortcutPresses.Outcome.Pass
        }
        if (outcome != RemoteShortcutPresses.Outcome.Pass) onKeyTaken?.invoke()
        return when (outcome) {
            RemoteShortcutPresses.Outcome.Pass -> false
            RemoteShortcutPresses.Outcome.Consume -> true
            is RemoteShortcutPresses.Outcome.Fire -> {
                val handler = if (playerShown) playerHandler else browseHandler
                val ran = runCatching { handler?.invoke(outcome.action) ?: false }.getOrDefault(false)
                if (!ran) tv.own.owntv.core.diagnostics.SafeLog.d("RemoteShortcuts", "shortcut ${outcome.action} not available here")
                true
            }
        }
    }
}
