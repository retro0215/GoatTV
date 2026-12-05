package tv.own.owntv.core.sync.work

import android.content.Intent
import androidx.work.ListenableWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 10O (ANR-001 on the onn): after an app update, [ReminderAlarmReceiver] read every reminder from the database
 * inside the MY_PACKAGE_REPLACED broadcast. That read was the first database open; it waited for the 38 to 39
 * migration and Android declared the app not responding. Re-arming now runs as background work
 * ([ReminderRescheduleWorker]); the broadcast only queues it. Without Robolectric or WorkManager's test library in this
 * project, the receiver is checked by its routing and its source; the re-arm itself is the existing
 * [ReminderAlarms.rescheduleAll], covered by ReminderDeliveryRepairTest.
 */
class ReminderRearmOffBroadcastTest {

    private val source: String by lazy {
        val f = listOf("src/main/java/tv/own/owntv/core/sync/work/ReminderAlarms.kt", "app/src/main/java/tv/own/owntv/core/sync/work/ReminderAlarms.kt")
            .map(::File).first { it.exists() }
        f.readText()
    }

    /** The receiver's onReceive, up to its goAsync. */
    private val beforeAsync: String get() =
        source.substringAfter("override fun onReceive(context: Context, intent: Intent) {").substringBefore("goAsync()")

    @Test fun `an update, a reboot and a clock change are re-armed later, an alarm fires now, anything else is ignored`() {
        assertEquals(ReminderAlarmReceiver.Route.RESCHEDULE_LATER, ReminderAlarmReceiver.route(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(ReminderAlarmReceiver.Route.RESCHEDULE_LATER, ReminderAlarmReceiver.route(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(ReminderAlarmReceiver.Route.RESCHEDULE_LATER, ReminderAlarmReceiver.route(Intent.ACTION_TIME_CHANGED))
        assertEquals(ReminderAlarmReceiver.Route.FIRE, ReminderAlarmReceiver.route(ReminderAlarms.ACTION_FIRE))
        assertEquals(ReminderAlarmReceiver.Route.IGNORE, ReminderAlarmReceiver.route("android.intent.action.SOMETHING_ELSE"))
        assertEquals(ReminderAlarmReceiver.Route.IGNORE, ReminderAlarmReceiver.route(null))
    }

    @Test fun `the re-arm path only queues work, before any database access or goAsync`() {
        val rearm = beforeAsync.substringAfter("Route.RESCHEDULE_LATER ->").substringBefore("Route.FIRE ->")
        assertTrue(rearm, rearm.contains("ReminderRescheduleWorker.enqueue("))
        assertTrue(rearm, rearm.contains("return"))
        for (database in listOf("rescheduleAll", "koin", "GlobalContext", "Dao", "scope.launch")) {
            assertFalse("$database in the broadcast's re-arm path", rearm.contains(database))
        }
        val async = source.substringAfter("goAsync()").substringBefore("companion object")
        assertFalse("the async part no longer re-arms", async.contains("rescheduleAll"))
        assertFalse(async.contains("ACTION_MY_PACKAGE_REPLACED"))
    }

    @Test fun `the worker re-arms with the existing function and is created by the app's worker factory`() {
        val worker = source.substringAfter("class ReminderRescheduleWorker(")
        assertTrue(worker.contains("ReminderAlarms.rescheduleAll(reminderDao, WorkManagerReminderJobs(applicationContext)"))
        val factory = listOf("src/main/java/tv/own/owntv/core/sync/work/KoinWorkerFactory.kt", "app/src/main/java/tv/own/owntv/core/sync/work/KoinWorkerFactory.kt")
            .map(::File).first { it.exists() }.readText()
        assertTrue(factory.contains("ReminderRescheduleWorker::class.java.name -> ReminderRescheduleWorker(appContext, workerParameters, koin.get())"))
    }

    @Test fun `a failed re-arm is retried a few times, then left to the next reboot, update or clock change`() {
        assertTrue(ReminderRescheduleWorker.afterFailure(0) is ListenableWorker.Result.Retry)
        assertTrue(ReminderRescheduleWorker.afterFailure(2) is ListenableWorker.Result.Retry)
        assertTrue(ReminderRescheduleWorker.afterFailure(3) is ListenableWorker.Result.Failure)
        assertTrue(ReminderRescheduleWorker.afterFailure(10) is ListenableWorker.Result.Failure)
    }
}
