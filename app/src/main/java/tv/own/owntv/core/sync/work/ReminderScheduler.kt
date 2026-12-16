package tv.own.owntv.core.sync.work

import android.content.Context
import android.util.Log
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import tv.own.owntv.BuildConfig
import tv.own.owntv.core.database.entity.ReminderEntity
import java.util.concurrent.TimeUnit
import tv.own.owntv.core.diagnostics.SafeLog

object ReminderScheduler {
    private const val TAG = "REMINDER_SCHEDULER"
    /** The warning comes this long before the start. */
    const val WARNING_LEAD_MS = 60_000L

    fun schedule(context: Context, reminder: ReminderEntity) {
        val now = System.currentTimeMillis()
        val warningTrigger = maxOf(now, reminder.programStartMs - WARNING_LEAD_MS)
        val autotuneTrigger = maxOf(now, reminder.programStartMs)

        val warningDelayMs = maxOf(0L, warningTrigger - now)
        val autotuneDelayMs = maxOf(0L, autotuneTrigger - now)

        if (BuildConfig.DEBUG) {
            Log.d(TAG, "REMINDER_DEBUG_TIMING")
        }

        val warningData = Data.Builder()
            .putString("work_type", "warning")
            .putLong("reminder_id", reminder.id)
            .putLong("channel_id", reminder.channelId)
            .putLong("program_start_ms", reminder.programStartMs)
            .build()

        val warningReq = OneTimeWorkRequestBuilder<ReminderWorker>()
            .setInitialDelay(warningDelayMs, TimeUnit.MILLISECONDS)
            .setInputData(warningData)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            warningWorkName(reminder.channelId, reminder.programStartMs),
            ExistingWorkPolicy.REPLACE,
            warningReq,
        )

        val autotuneData = Data.Builder()
            .putString("work_type", "autotune")
            .putLong("reminder_id", reminder.id)
            .putLong("channel_id", reminder.channelId)
            .putLong("program_start_ms", reminder.programStartMs)
            .build()

        val autotuneReq = OneTimeWorkRequestBuilder<ReminderWorker>()
            .setInitialDelay(autotuneDelayMs, TimeUnit.MILLISECONDS)
            .setInputData(autotuneData)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            autotuneWorkName(reminder.channelId, reminder.programStartMs),
            ExistingWorkPolicy.REPLACE,
            autotuneReq,
        )
        // COMPAT-002: plus an exact, wall-clock alarm where Android permits one (WorkManager above stays as the fallback).
        runCatching { ReminderAlarms.schedule(context, reminder, now) }
        SafeLog.d(TAG, "REMINDER_SCHEDULED: channelId=${reminder.channelId}, title=${reminder.programTitle}")
    }

    fun cancel(context: Context, channelId: Long, programStartMs: Long) {
        SafeLog.d(TAG, "REMINDER_CANCELLED: channelId=$channelId, start=$programStartMs")
        WorkManager.getInstance(context).cancelUniqueWork(warningWorkName(channelId, programStartMs))
        WorkManager.getInstance(context).cancelUniqueWork(autotuneWorkName(channelId, programStartMs))
        runCatching { ReminderAlarms.cancel(context, channelId, programStartMs) } // COMPAT-002
    }

    /** Unique WorkManager names; [schedule] and [cancel] must agree, so both read them from here. */
    internal fun warningWorkName(channelId: Long, programStartMs: Long) = "epg_warning_${channelId}_$programStartMs"
    internal fun autotuneWorkName(channelId: Long, programStartMs: Long) = "epg_autotune_${channelId}_$programStartMs"
}

/** The scheduling operations reminder maintenance needs, so it can run without WorkManager in tests. */
interface ReminderJobs {
    fun schedule(reminder: ReminderEntity)
    fun cancel(channelId: Long, programStartMs: Long)
}

/** Production [ReminderJobs]: the existing [ReminderScheduler] WorkManager jobs. */
class WorkManagerReminderJobs(private val context: Context) : ReminderJobs {
    override fun schedule(reminder: ReminderEntity) = ReminderScheduler.schedule(context, reminder)
    override fun cancel(channelId: Long, programStartMs: Long) = ReminderScheduler.cancel(context, channelId, programStartMs)
}
