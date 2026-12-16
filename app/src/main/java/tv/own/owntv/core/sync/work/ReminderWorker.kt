package tv.own.owntv.core.sync.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * The WorkManager trigger for a reminder (always scheduled; the fallback when no exact alarm is permitted). The work
 * itself is [ReminderFiring], shared with [ReminderAlarmReceiver]; whichever trigger runs first cancels the other.
 */
class ReminderWorker(
    appContext: Context,
    params: WorkerParameters,
    private val firing: ReminderFiring,
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "REMINDER_WORK"
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        Log.d(TAG, "REMINDER_WORK_START")
        val type = ReminderFiring.Type.of(inputData.getString("work_type"))
        val channelId = inputData.getLong("channel_id", -1L)
        val programStartMs = inputData.getLong("program_start_ms", -1L)
        // COMPAT-002: the exact alarm for this moment, if any, is no longer needed.
        runCatching { ReminderAlarms.cancel(applicationContext, type, channelId, programStartMs) }
        val outcome = firing.fire(type, inputData.getLong("reminder_id", -1L), channelId, programStartMs)
        SafeLog.d(TAG, "REMINDER_WORK_DONE type=${type.key} outcome=$outcome")
        Result.success()
    }
}
