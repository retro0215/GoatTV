package tv.own.owntv.core.remote

/**
 * P2-D: turns a button's key events into at most one shortcut per press. Pure (no timers, no Android types), so every
 * case is a unit test: the times are the KeyEvent's own downTime / eventTime.
 *
 * - A key with no shortcut in the current scope is never touched ([Outcome.Pass]).
 * - Short only: acts on the press; the auto-repeats a held button sends and its release are swallowed.
 * - Long only: acts once the button has been held [RemoteShortcuts.LONG_PRESS_MS] (on a repeat, or on the release
 *   for a remote that sends no repeats); a quick press does nothing.
 * - Short and long: a quick press acts on the release, a hold acts once while held.
 * - A release whose press was not seen (it began in a dialog, or before the app had focus), a release Android
 *   cancelled, or the same press delivered twice within [DUPLICATE_MS] (some HDMI-CEC remotes) never acts.
 * - The scope is the one when the button went down, so a press that opens a screen cannot act again there.
 */
class RemoteShortcutPresses {

    sealed interface Outcome {
        /** Not a shortcut here: hand the event on unchanged. */
        data object Pass : Outcome
        /** Part of a shortcut press: swallow it. */
        data object Consume : Outcome
        /** Swallow it and run [action]. */
        data class Fire(val action: RemoteShortcutAction) : Outcome
    }

    private class Press(val keyCode: Int, val downTime: Long, val scope: RemoteShortcutScope, var fired: Boolean)

    private var press: Press? = null
    private var lastFireKey = -1
    private var lastFireAt = Long.MIN_VALUE

    fun onKeyDown(
        bindings: List<RemoteShortcutBinding>,
        scope: RemoteShortcutScope,
        keyCode: Int,
        repeatCount: Int,
        downTime: Long,
        eventTime: Long,
    ): Outcome {
        val current = press
        if (repeatCount > 0 || (current != null && current.keyCode == keyCode && current.downTime == downTime)) {
            // A held button. Only one we started tracking is ours.
            if (current == null || current.keyCode != keyCode) return if (RemoteShortcuts.handles(bindings, keyCode, scope)) Outcome.Consume else Outcome.Pass
            if (!current.fired && eventTime - current.downTime >= RemoteShortcuts.LONG_PRESS_MS) {
                val long = RemoteShortcuts.find(bindings, keyCode, RemoteShortcutPress.LONG, current.scope)
                if (long != null) return fire(current, long.action, eventTime)
            }
            return Outcome.Consume
        }
        if (!RemoteShortcuts.handles(bindings, keyCode, scope)) {
            press = null
            return Outcome.Pass
        }
        val p = Press(keyCode, downTime, scope, fired = false)
        press = p
        if (keyCode == lastFireKey && eventTime - lastFireAt < DUPLICATE_MS) {
            p.fired = true // the same press again: swallow this one whole
            return Outcome.Consume
        }
        val hasLong = RemoteShortcuts.find(bindings, keyCode, RemoteShortcutPress.LONG, scope) != null
        val short = RemoteShortcuts.find(bindings, keyCode, RemoteShortcutPress.SHORT, scope)
        // With no long press to wait for, a short press acts at once.
        if (short != null && !hasLong) return fire(p, short.action, eventTime)
        return Outcome.Consume
    }

    fun onKeyUp(
        bindings: List<RemoteShortcutBinding>,
        scope: RemoteShortcutScope,
        keyCode: Int,
        canceled: Boolean,
        downTime: Long,
        eventTime: Long,
    ): Outcome {
        val p = press
        if (p == null || p.keyCode != keyCode || p.downTime != downTime) {
            // A release without its press: never acts; swallowed only if the key is a shortcut here.
            return if (RemoteShortcuts.handles(bindings, keyCode, scope)) Outcome.Consume else Outcome.Pass
        }
        press = null
        if (p.fired || canceled) return Outcome.Consume
        val held = eventTime - p.downTime
        if (held >= RemoteShortcuts.LONG_PRESS_MS) {
            RemoteShortcuts.find(bindings, keyCode, RemoteShortcutPress.LONG, p.scope)?.let { return fire(p, it.action, eventTime) }
        }
        RemoteShortcuts.find(bindings, keyCode, RemoteShortcutPress.SHORT, p.scope)?.let { return fire(p, it.action, eventTime) }
        return Outcome.Consume
    }

    private fun fire(p: Press, action: RemoteShortcutAction, at: Long): Outcome {
        p.fired = true
        lastFireKey = p.keyCode
        lastFireAt = at
        return Outcome.Fire(action)
    }

    companion object {
        /** A second press of the same button sooner than this after an action is taken as a duplicate. */
        const val DUPLICATE_MS = 250L
    }
}
