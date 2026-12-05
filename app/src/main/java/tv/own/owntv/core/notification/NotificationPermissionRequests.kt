package tv.own.owntv.core.notification

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * BUG-027: POST_NOTIFICATIONS was declared but never requested, so on Android 13+ every reminder notification (and push)
 * was silently blocked. The app now asks once per run, at the moment it is useful: when a reminder is set. The system
 * decides whether a dialog appears (it stops showing after the user declines twice); a refusal changes nothing else,
 * the in-app reminder banner keeps working, and Settings → Upcoming reminders says notifications are off.
 *
 * Nothing here launches UI: MainActivity collects [requests] while it is on screen and shows the system dialog.
 */
object NotificationPermissionRequests {
    /** The runtime permission exists from Android 13 (API 33). */
    const val RUNTIME_PERMISSION_SDK = 33

    private val _requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val requests: SharedFlow<Unit> = _requests.asSharedFlow()

    @Volatile private var askedThisRun = false

    /** Whether the system dialog should be shown: Android 13+, not granted yet. */
    fun shouldAsk(sdkInt: Int, granted: Boolean): Boolean = sdkInt >= RUNTIME_PERMISSION_SDK && !granted

    /** A reminder was set: ask (at most once per app run; the activity checks [shouldAsk]). */
    fun requestIfNeeded() {
        if (askedThisRun) return
        askedThisRun = true
        _requests.tryEmit(Unit)
    }

    internal fun resetForTest() { askedThisRun = false }
}
