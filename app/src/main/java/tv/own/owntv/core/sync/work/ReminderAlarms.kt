package tv.own.owntv.core.sync.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import tv.own.owntv.core.database.dao.ReminderDao
import tv.own.owntv.core.database.entity.ReminderEntity
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * COMPAT-002: reminders were WorkManager delays only, which Android may run minutes late (Doze, App Standby, a
 * sleeping TV), and which count elapsed time, so a clock correction moved them. Where Android permits it, each
 * reminder moment now also gets an exact, wall-clock alarm that may wake the device; the WorkManager job stays as the
 * fallback, and whichever runs first cancels the other.
 *
 * Permitted: below Android 12 always; from Android 12 only while the user allows "Alarms & reminders" for the app
 * (SCHEDULE_EXACT_ALARM: allowed by default on 12–13, off by default for new installs on 14+). The app never asks for
 * it and never uses USE_EXACT_ALARM; without it, reminders behave exactly as before.
 */
object ReminderAlarms {
    private const val TAG = "REMINDER_ALARM"
    const val ACTION_FIRE = "tv.own.owntv.action.REMINDER_ALARM"
    const val EXTRA_TYPE = "type"
    const val EXTRA_REMINDER_ID = "reminder_id"
    const val EXTRA_CHANNEL_ID = "channel_id"
    const val EXTRA_START_MS = "program_start_ms"

    /** Whether an exact alarm may be set on this Android version with this grant. */
    fun exactAllowed(sdkInt: Int, canScheduleExactAlarms: () -> Boolean): Boolean =
        sdkInt < Build.VERSION_CODES.S || runCatching(canScheduleExactAlarms).getOrDefault(false)

    /** The wall-clock moments of a reminder: the warning a minute before the start, the tune at the start. */
    fun triggers(reminder: ReminderEntity, nowMs: Long): Map<ReminderFiring.Type, Long> = mapOf(
        ReminderFiring.Type.WARNING to maxOf(nowMs, reminder.programStartMs - ReminderScheduler.WARNING_LEAD_MS),
        ReminderFiring.Type.AUTOTUNE to maxOf(nowMs, reminder.programStartMs),
    )

    fun schedule(context: Context, reminder: ReminderEntity, nowMs: Long = System.currentTimeMillis()) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        if (!exactAllowed(Build.VERSION.SDK_INT) { Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarms.canScheduleExactAlarms() }) {
            Log.d(TAG, "REMINDER_ALARM_INEXACT (exact alarms not permitted; WorkManager only)")
            return
        }
        triggers(reminder, nowMs).forEach { (type, at) ->
            runCatching {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(context, type, reminder.id, reminder.channelId, reminder.programStartMs, create = true)!!)
            }.onFailure { SafeLog.w(TAG, "REMINDER_ALARM_FAILED type=${type.key}", it) } // a revoked grant: WorkManager remains
        }
    }

    fun cancel(context: Context, channelId: Long, programStartMs: Long) {
        ReminderFiring.Type.entries.forEach { cancel(context, it, channelId, programStartMs) }
    }

    fun cancel(context: Context, type: ReminderFiring.Type, channelId: Long, programStartMs: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        pending(context, type, 0, channelId, programStartMs, create = false)?.let {
            alarms.cancel(it)
            it.cancel()
        }
    }

    /** One alarm per (moment, channel, start): the same key as the WorkManager jobs, so set/cancel always agree. */
    internal fun alarmUri(type: ReminderFiring.Type, channelId: Long, programStartMs: Long): Uri =
        "owntv-reminder://${type.key}/$channelId/$programStartMs".toUri()

    private fun pending(context: Context, type: ReminderFiring.Type, reminderId: Long, channelId: Long, startMs: Long, create: Boolean): PendingIntent? {
        val intent = Intent(context, ReminderAlarmReceiver::class.java)
            .setAction(ACTION_FIRE)
            .setData(alarmUri(type, channelId, startMs))
            .putExtra(EXTRA_TYPE, type.key)
            .putExtra(EXTRA_REMINDER_ID, reminderId)
            .putExtra(EXTRA_CHANNEL_ID, channelId)
            .putExtra(EXTRA_START_MS, startMs)
        val flags = PendingIntent.FLAG_IMMUTABLE or if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    /**
     * After a reboot, an app update or a clock change: Android dropped the alarms (reboot, update) or the WorkManager
     * delays no longer match the wall clock (clock change). Every reminder still to come is scheduled again; nothing
     * is deleted here (ended reminders are cleaned up when the app opens, as before).
     */
    suspend fun rescheduleAll(reminderDao: ReminderDao, jobs: ReminderJobs, nowMs: Long) {
        reminderDao.getAll().filter { it.programStartMs > nowMs }.forEach(jobs::schedule)
    }
}

/**
 * COMPAT-002: runs an exact reminder alarm ([ReminderAlarms]), and re-arms reminders after a reboot, an app update
 * or a clock change. Not exported: only the system and the app itself reach it.
 */
class ReminderAlarmReceiver : BroadcastReceiver() {

    /** What a broadcast leads to. */
    enum class Route { FIRE, RESCHEDULE_LATER, IGNORE }

    override fun onReceive(context: Context, intent: Intent) {
        when (route(intent.action)) {
            Route.IGNORE -> return
            // Phase 10O (ANR-001 on the onn): re-arming read every reminder from the database inside this broadcast. After
            // an update that read was the first database open, it waited for the migration, and Android declared the app
            // not responding. It now runs as background work; the broadcast only queues it.
            Route.RESCHEDULE_LATER -> {
                runCatching { ReminderRescheduleWorker.enqueue(context.applicationContext) }
                    .onFailure { SafeLog.w("REMINDER_ALARM", "reminder re-arm not queued", it) }
                return
            }
            Route.FIRE -> Unit
        }
        val koin = GlobalContext.getOrNull() ?: return
        val pending = goAsync()
        scope.launch {
            try {
                when (intent.action) {
                    ReminderAlarms.ACTION_FIRE -> {
                        val type = ReminderFiring.Type.of(intent.getStringExtra(ReminderAlarms.EXTRA_TYPE))
                        val channelId = intent.getLongExtra(ReminderAlarms.EXTRA_CHANNEL_ID, -1L)
                        val startMs = intent.getLongExtra(ReminderAlarms.EXTRA_START_MS, -1L)
                        // The WorkManager job for this moment is no longer needed (no second warning or tune).
                        val name = if (type == ReminderFiring.Type.WARNING) ReminderScheduler.warningWorkName(channelId, startMs)
                        else ReminderScheduler.autotuneWorkName(channelId, startMs)
                        runCatching { WorkManager.getInstance(context).cancelUniqueWork(name) }
                        koin.get<ReminderFiring>().fire(type, intent.getLongExtra(ReminderAlarms.EXTRA_REMINDER_ID, -1L), channelId, startMs)
                    }
                }
            } catch (e: Exception) {
                SafeLog.w("REMINDER_ALARM", "reminder alarm handling failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun route(action: String?): Route = when (action) {
            ReminderAlarms.ACTION_FIRE -> Route.FIRE
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED -> Route.RESCHEDULE_LATER
            else -> Route.IGNORE
        }
    }
}

/**
 * Phase 10O: re-arms every reminder still to come after a reboot, an app update or a clock change (see
 * [ReminderAlarms.rescheduleAll]), as background work instead of inside the broadcast. The WorkManager reminder jobs
 * remain the fallback meanwhile, as they always were.
 */
class ReminderRescheduleWorker(
    appContext: Context,
    params: WorkerParameters,
    private val reminderDao: ReminderDao,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = try {
        ReminderAlarms.rescheduleAll(reminderDao, WorkManagerReminderJobs(applicationContext), System.currentTimeMillis())
        Result.success()
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        SafeLog.w("REMINDER_ALARM", "reminder re-arm failed attempt=$runAttemptCount", e)
        afterFailure(runAttemptCount)
    }

    companion object {
        const val WORK_NAME = "reminder-rearm"
        const val MAX_RETRIES = 3

        /** Retried with WorkManager's back-off a few times (a database still opening), then left to the next trigger. */
        fun afterFailure(runAttemptCount: Int): Result = if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()

        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<ReminderRescheduleWorker>().build(),
            )
        }
    }
}
