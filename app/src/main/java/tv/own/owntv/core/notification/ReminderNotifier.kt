package tv.own.owntv.core.notification

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import tv.own.owntv.MainActivity
import tv.own.owntv.R
import tv.own.owntv.core.database.entity.ReminderEntity
import tv.own.owntv.core.diagnostics.SafeLog

object ReminderEventBus {
    private const val TAG = "REMINDER_EVENT_BUS"
    private val _reminderEvents = MutableSharedFlow<ReminderEntity>(extraBufferCapacity = 10)
    val reminderEvents: SharedFlow<ReminderEntity> = _reminderEvents.asSharedFlow()

    /**
     * Phase 10G review of BUG-041: a tune is a request the screen answers. [accepted] is true once the screen tuned the
     * channel or showed its "starting" banner; false when it refused (another profile's reminder, a channel the profile
     * may not watch) or the tune failed. Only an accepted tune lets the reminder be removed.
     */
    class AutotuneRequest(val reminder: ReminderEntity) {
        val accepted = kotlinx.coroutines.CompletableDeferred<Boolean>()
    }

    private val _autotuneEvents = MutableSharedFlow<AutotuneRequest>(extraBufferCapacity = 10)
    val autotuneEvents: SharedFlow<AutotuneRequest> = _autotuneEvents.asSharedFlow()

    fun emit(reminder: ReminderEntity) {
        SafeLog.d(TAG, "REMINDER_EVENT_SENT: title=${reminder.programTitle}")
        _reminderEvents.tryEmit(reminder)
    }

    /**
     * BUG-041: hands the tune to the screen that is listening and waits for its answer; true only when the screen
     * accepted it (tuned, or showed the "starting" banner). With the app in the background nobody listens; a refused
     * or failed tune, or no answer in time, is false too. In each of those cases the caller keeps the reminder.
     */
    suspend fun emitAutotune(reminder: ReminderEntity, answerTimeoutMs: Long = AUTOTUNE_ANSWER_TIMEOUT_MS): Boolean {
        if (_autotuneEvents.subscriptionCount.value == 0) return false
        val request = AutotuneRequest(reminder)
        if (!_autotuneEvents.tryEmit(request)) return false
        val accepted = kotlinx.coroutines.withTimeoutOrNull(answerTimeoutMs) { request.accepted.await() } ?: false
        SafeLog.d(TAG, "AUTOTUNE_EVENT_SENT: accepted=$accepted")
        return accepted
    }

    /**
     * The screen answers at once for a banner or a refusal; a tune answers once the channel started (or failed).
     * Phase 10H review: under Android's ~10 s limit for a receiver's goAsync() (the exact alarm fires through one);
     * no answer in time keeps the reminder (it is then offered once, never lost).
     */
    const val AUTOTUNE_ANSWER_TIMEOUT_MS = 8_000L
}

class ReminderNotifier(private val context: Context) {

    companion object {
        private const val TAG = "REMINDER_NOTIFIER"
        const val CHANNEL_ID = "epg_program_reminders"

        /** BUG-042: the notification opens this, which MainActivity reads (the old extra was never read). */
        fun tapUri(reminderId: Long): android.net.Uri = tv.own.owntv.core.launcher.LauncherDeepLink.Reminder(reminderId).toUri()
    }

    @SuppressLint("MissingPermission")
    fun notify(reminder: ReminderEntity) {
        SafeLog.d(TAG, "REMINDER_NOTIFY: title=${reminder.programTitle}")
        ReminderEventBus.emit(reminder)

        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Program Reminders",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Program reminders for live TV"
                enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        }

        // BUG-042: a deep link the app reads (onCreate / onNewIntent parse intent.data); the extra it replaces was
        // never read, so a tap only opened Home. The reminder's own checks decide what the tap may tune.
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = tapUri(reminder.id)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            reminder.id.toInt(), // one per reminder (the data differs too); channelId+start could collide
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = context.getString(R.string.content_reminder_title)
        val text = context.getString(R.string.content_reminder_message, reminder.channelName)

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText("${reminder.programTitle}\n$text"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        // BUG-027: notifications turned off (Android 13+ permission not granted, or blocked by the user): the in-app
        // banner above still shows while the app is open; nothing is posted and nothing fails.
        val compat = NotificationManagerCompat.from(context)
        if (!compat.areNotificationsEnabled()) {
            Log.d(TAG, "REMINDER_NOTIFY_SKIPPED notifications disabled")
            return
        }
        runCatching { compat.notify(reminder.id.toInt(), notification) }
    }
}
