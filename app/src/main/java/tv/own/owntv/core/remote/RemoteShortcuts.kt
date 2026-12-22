package tv.own.owntv.core.remote

import android.view.KeyEvent

/**
 * P2-D: configurable remote shortcuts (idea from upstream OwnTV_Core RemoteShortcuts.kt, rewritten for GoatTV).
 *
 * Nothing is assigned by default, so the remote behaves exactly as before until the customer adds a shortcut.
 * Only the extra buttons in [assignableKeys] can be assigned: buttons GoatTV itself never handles (the D-pad, OK,
 * Back, channel, media, digit, Menu, Page and voice/search keys are never on the list). That keeps Ask AI's hold-OK
 * and voice key, Multiscreen's tile controls, the skip button, playback controls, zapping, Sports and the TV Guide
 * as they are. RemoteShortcutKeysTest scans the sources and fails if a key on the list starts being handled.
 */
enum class RemoteShortcutAction(val scopes: Set<RemoteShortcutScope>) {
    OPEN_HOME(BROWSE_ONLY),
    OPEN_LIVE_TV(BROWSE_ONLY),
    /** The TV Guide: from the screens, or the full guide over the channel playing. */
    OPEN_GUIDE(setOf(RemoteShortcutScope.BROWSE, RemoteShortcutScope.PLAYER_LIVE)),
    OPEN_MOVIES(BROWSE_ONLY),
    OPEN_SERIES(BROWSE_ONLY),
    OPEN_SPORTS(BROWSE_ONLY),
    OPEN_FAVORITES(BROWSE_ONLY),
    OPEN_SEARCH(BROWSE_ONLY),
    OPEN_DOWNLOADS(BROWSE_ONLY),
    OPEN_MULTISCREEN(BROWSE_ONLY),
    OPEN_SETTINGS(BROWSE_ONLY),
    /** The channel list over the channel playing (what D-pad Left does with the controls hidden). */
    CHANNEL_LIST(setOf(RemoteShortcutScope.PLAYER_LIVE)),
    /** Recently watched channels over the channel playing (D-pad Right with the controls hidden). */
    RECENT_CHANNELS(setOf(RemoteShortcutScope.PLAYER_LIVE)),
    /** Add or remove the channel, film or show playing from Favorites. */
    TOGGLE_FAVORITE(setOf(RemoteShortcutScope.PLAYER_LIVE, RemoteShortcutScope.PLAYER_VOD)),
    ;
}

private val BROWSE_ONLY = setOf(RemoteShortcutScope.BROWSE)

/**
 * Where the remote is being used. [NONE] covers every place a shortcut must never act: Multiscreen, Ask AI, the
 * player while one of its panels or a reminder is up, and anything the shell does not name.
 */
enum class RemoteShortcutScope { NONE, BROWSE, PLAYER_LIVE, PLAYER_VOD }

enum class RemoteShortcutPress { SHORT, LONG }

data class RemoteShortcutBinding(val keyCode: Int, val press: RemoteShortcutPress, val action: RemoteShortcutAction) {
    /** One action per button and press: assigning the same button and press again replaces it. */
    val slot: Pair<Int, RemoteShortcutPress> get() = keyCode to press
}

object RemoteShortcuts {

    /** Factory setting: none, so the remote does exactly what it did before P2-D. */
    val defaults: List<RemoteShortcutBinding> = emptyList()

    /** Held at least this long, a press is a long press. */
    const val LONG_PRESS_MS = 600L

    /**
     * Extra remote buttons a customer may assign. None of them is handled anywhere in GoatTV (checked by
     * RemoteShortcutKeysTest). Every one is a non-text key, so a text field never sees a shortcut instead of a letter.
     */
    val assignableKeys: Set<Int> = linkedSetOf(
        KeyEvent.KEYCODE_GUIDE,
        KeyEvent.KEYCODE_INFO,
        KeyEvent.KEYCODE_CAPTIONS,
        KeyEvent.KEYCODE_PROG_RED,
        KeyEvent.KEYCODE_PROG_GREEN,
        KeyEvent.KEYCODE_PROG_YELLOW,
        KeyEvent.KEYCODE_PROG_BLUE,
        KeyEvent.KEYCODE_BOOKMARK,
        KeyEvent.KEYCODE_LAST_CHANNEL,
        KeyEvent.KEYCODE_TV,
        KeyEvent.KEYCODE_DVR,
        KeyEvent.KEYCODE_WINDOW,
        KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK,
        KeyEvent.KEYCODE_TV_TELETEXT,
        KeyEvent.KEYCODE_TV_ZOOM_MODE,
        KeyEvent.KEYCODE_F1,
        KeyEvent.KEYCODE_F2,
        KeyEvent.KEYCODE_F3,
        KeyEvent.KEYCODE_F4,
        KeyEvent.KEYCODE_BUTTON_1,
        KeyEvent.KEYCODE_BUTTON_2,
        KeyEvent.KEYCODE_BUTTON_3,
        KeyEvent.KEYCODE_BUTTON_4,
    )

    fun isAssignable(keyCode: Int): Boolean = keyCode in assignableKeys

    /** A button's Android name without the prefix ("F1", "BUTTON 1"), for buttons with no name of their own. */
    fun keyName(keyCode: Int): String = KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_").replace('_', ' ')

    private const val SEPARATOR = '|'

    fun encode(bindings: Collection<RemoteShortcutBinding>): Set<String> =
        bindings.mapTo(linkedSetOf()) { "${it.keyCode}$SEPARATOR${it.press.name}$SEPARATOR${it.action.name}" }

    /**
     * Stored or restored values back to bindings. Anything that is not a valid assignment now (an unknown action from a
     * newer version, a key that is no longer assignable, a second action for the same button and press) is dropped,
     * so a backup can never bring in a conflict.
     */
    fun decode(values: Collection<String>?): List<RemoteShortcutBinding> {
        if (values.isNullOrEmpty()) return defaults
        val out = LinkedHashMap<Pair<Int, RemoteShortcutPress>, RemoteShortcutBinding>()
        for (value in values.sorted()) {
            val parts = value.split(SEPARATOR)
            if (parts.size != 3) continue
            val key = parts[0].toIntOrNull()?.takeIf(::isAssignable) ?: continue
            val press = RemoteShortcutPress.entries.firstOrNull { it.name == parts[1] } ?: continue
            val action = RemoteShortcutAction.entries.firstOrNull { it.name == parts[2] } ?: continue
            val b = RemoteShortcutBinding(key, press, action)
            out.putIfAbsent(b.slot, b)
        }
        return out.values.toList()
    }

    sealed interface Assignment {
        /** Saved; [replaced] is what the button and press did before, if anything. */
        data class Ok(val bindings: List<RemoteShortcutBinding>, val replaced: RemoteShortcutBinding?) : Assignment
        /** The button is GoatTV's own (or unknown to the remote list): nothing changes. */
        data object ReservedKey : Assignment
    }

    /** Assign [binding], replacing whatever that button and press did. Reserved buttons are refused. */
    fun assign(bindings: List<RemoteShortcutBinding>, binding: RemoteShortcutBinding): Assignment {
        if (!isAssignable(binding.keyCode)) return Assignment.ReservedKey
        val replaced = bindings.firstOrNull { it.slot == binding.slot }
        return Assignment.Ok(bindings.filterNot { it.slot == binding.slot } + binding, replaced?.takeIf { it != binding })
    }

    fun remove(bindings: List<RemoteShortcutBinding>, binding: RemoteShortcutBinding): List<RemoteShortcutBinding> =
        bindings.filterNot { it.slot == binding.slot }

    /** The binding a press of [keyCode] would use in [scope], or null when the key does nothing there. */
    fun find(bindings: List<RemoteShortcutBinding>, keyCode: Int, press: RemoteShortcutPress, scope: RemoteShortcutScope): RemoteShortcutBinding? =
        if (scope == RemoteShortcutScope.NONE) null
        else bindings.firstOrNull { it.keyCode == keyCode && it.press == press && scope in it.action.scopes }

    /** Whether [keyCode] has any shortcut in [scope] (if not, its presses are left alone). */
    fun handles(bindings: List<RemoteShortcutBinding>, keyCode: Int, scope: RemoteShortcutScope): Boolean =
        scope != RemoteShortcutScope.NONE && bindings.any { it.keyCode == keyCode && scope in it.action.scopes }
}
