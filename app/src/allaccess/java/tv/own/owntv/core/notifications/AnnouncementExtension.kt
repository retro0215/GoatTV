package tv.own.owntv.core.notifications

import com.pushwoosh.notification.NotificationServiceExtension
import com.pushwoosh.notification.PushMessage
import tv.own.owntv.core.diagnostics.SafeLog
import tv.own.owntv.features.askai.PrefsAskAiAnnouncementStore

/** Sees every push message, also while the app is closed. Keeps only marked brand-wide announcements; changes nothing else. */
class AnnouncementExtension : NotificationServiceExtension() {
    override fun onMessageReceived(message: PushMessage): Boolean {
        try {
            applicationContext?.let { PrefsAskAiAnnouncementStore.received(it, message.customData, message.header, message.message) }
        } catch (e: Throwable) {
            SafeLog.w("AskAi", "announcement not read", e) // whatever happens here, the notification is shown as always
        }
        return super.onMessageReceived(message)
    }
}
