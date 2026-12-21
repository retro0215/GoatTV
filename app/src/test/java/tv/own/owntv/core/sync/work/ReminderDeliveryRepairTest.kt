package tv.own.owntv.core.sync.work

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ReminderDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ReminderEntity
import tv.own.owntv.core.launcher.LauncherDeepLink
import tv.own.owntv.core.notification.NotificationPermissionRequests
import tv.own.owntv.core.notification.ReminderEventBus
import java.io.File

/**
 * Phase 10F: BUG-041 (an automatic tune with no screen listening keeps the reminder and is offered when the app opens
 * while the programme is on), BUG-042 (the notification's tap opens the reminder, which tunes through its own checks),
 * BUG-027 (the notification permission is asked for when a reminder is set, Android 13+ only), COMPAT-002 (an exact
 * alarm where permitted, WorkManager as the fallback, re-armed after a reboot, an update or a clock change). Fake
 * tables, a fake clock, no notification or alarm is really posted.
 */
class ReminderDeliveryRepairTest {

    private val hour = 3_600_000L
    private var now = 1_800_000_000_000L
    private val rows = mutableListOf<ReminderEntity>()
    private val activeProfile = MutableStateFlow(1L)
    private val scheduled = mutableListOf<Long>()
    private val cancelled = mutableListOf<Pair<Long, Long>>()

    private val jobs = object : ReminderJobs {
        override fun schedule(reminder: ReminderEntity) { scheduled += reminder.id }
        override fun cancel(channelId: Long, programStartMs: Long) { cancelled += channelId to programStartMs }
    }

    private val reminderDao = mockk<ReminderDao>().also { dao ->
        coEvery { dao.getAll() } answers { rows.toList() }
        coEvery { dao.getById(any()) } answers { rows.find { it.id == firstArg<Long>() } }
        coEvery { dao.deleteById(any()) } answers { rows.removeAll { it.id == firstArg<Long>() } }
        coEvery { dao.forSlot(any(), any()) } answers { rows.filter { it.channelId == firstArg<Long>() && it.programStartMs == secondArg<Long>() }.sortedBy { it.id } }
        coEvery { dao.countForSlot(any(), any()) } answers { rows.count { it.channelId == firstArg<Long>() && it.programStartMs == secondArg<Long>() } }
        coEvery { dao.insert(any()) } answers { val r = firstArg<ReminderEntity>().copy(id = (rows.maxOfOrNull { it.id } ?: 0) + 1); rows += r; r.id }
        coEvery { dao.getFor(any(), any(), any()) } answers { rows.find { it.profileId == firstArg<Long>() && it.channelId == secondArg<Long>() && it.programStartMs == thirdArg<Long>() } }
    }

    private fun reminder(id: Long, profile: Long = 1, start: Long = now + 10 * 60_000, end: Long = start + hour) = ReminderEntity(
        id = id, profileId = profile, sourceId = 10, channelId = 100 + id, channelName = "Channel $id", channelNumber = null,
        programId = null, programTitle = "Programme $id", programStartMs = start, programEndMs = end,
        triggerAtMs = start - 60_000, createdAtMs = now,
    ).also { rows += it }

    private val notified = mutableListOf<Long>()
    private var screenListening = false
    private val firing = ReminderFiring(
        reminderDao = reminderDao,
        notify = { notified += it.id },
        belongsToActiveProfile = { it.profileId == activeProfile.value },
        deliverTune = { screenListening },
        now = { now },
    )

    private fun fire(type: ReminderFiring.Type, r: ReminderEntity) = runBlocking { firing.fire(type, r.id, r.channelId, r.programStartMs) }

    // ---- BUG-041 ----

    @Test fun `a tune with no screen listening keeps the reminder - the original deleted it anyway`() {
        val r = reminder(1, start = now)
        assertEquals(ReminderFiring.Outcome.KEPT_FOR_LATER, fire(ReminderFiring.Type.AUTOTUNE, r))
        assertTrue(rows.any { it.id == 1L })
        screenListening = true
        assertEquals(ReminderFiring.Outcome.TUNED, fire(ReminderFiring.Type.AUTOTUNE, r))
        assertTrue("taken by a screen: removed, as before", rows.isEmpty())
    }

    @Test fun `the event bus reports a tune as accepted only when the screen accepts it`() = runBlocking {
        val r = reminder(1)
        assertFalse("nobody listening", ReminderEventBus.emitAutotune(r))
        for ((answer, expected) in listOf(true to true, false to false)) {
            val job = launch(Dispatchers.Default) { ReminderEventBus.autotuneEvents.collect { it.accepted.complete(answer) } }
            kotlinx.coroutines.delay(200) // the screen is collecting
            assertEquals("screen answered $answer", expected, ReminderEventBus.emitAutotune(r, answerTimeoutMs = 2_000))
            job.cancel()
        }
        val silent = launch(Dispatchers.Default) { ReminderEventBus.autotuneEvents.collect { /* never answers */ } }
        kotlinx.coroutines.delay(200)
        assertFalse("no answer in time keeps the reminder", ReminderEventBus.emitAutotune(r, answerTimeoutMs = 100))
        silent.cancel()
    }

    @Test fun `Phase 10G - alarm and worker for the same moment deliver once`() {
        val r = reminder(1)
        assertEquals(ReminderFiring.Outcome.NOTIFIED, fire(ReminderFiring.Type.WARNING, r))
        assertEquals(ReminderFiring.Outcome.ALREADY_HANDLED, fire(ReminderFiring.Type.WARNING, r))
        assertEquals("one warning", listOf(1L), notified)
        val t = reminder(2, start = now)
        assertEquals(ReminderFiring.Outcome.KEPT_FOR_LATER, fire(ReminderFiring.Type.AUTOTUNE, t))
        screenListening = true
        assertEquals("a kept tune may still be delivered by the later trigger", ReminderFiring.Outcome.TUNED, fire(ReminderFiring.Type.AUTOTUNE, t))
        assertEquals(ReminderFiring.Outcome.ALREADY_HANDLED, fire(ReminderFiring.Type.AUTOTUNE, t))
    }

    @Test fun `Phase 10G - the shell answers each tune - removed only when it tuned or was offered`() {
        val shell = src("java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("request.accepted.complete(tuneReminderChannel(reminder, start.channelId))"))
        assertTrue(shell.contains("request.accepted.complete(true) // offered"))
        assertTrue("refused: kept for its own profile", shell.contains("ReminderDelivery.Start.Ignore -> request.accepted.complete(already)"))
    }

    private fun programReminders(relinker: ReminderRelinker = ReminderRelinker(reminderDao, mockk<ChannelDao>(relaxed = true), jobs, now = { now }), onSet: () -> Unit = {}) =
        ProgramReminders(
            reminderDao, mockk<ChannelDao>().also { coEvery { it.getById(any()) } answers { ChannelEntity(id = firstArg(), sourceId = 10, name = "C", streamUrl = "s") } },
            mockk<SourceDao>().also { coEvery { it.sourceIdsForProfile(any()) } returns listOf(10L) },
            relinker, jobs, activeProfile,
            channelAccess = { tv.own.owntv.core.content.LiveChannelAccess(activeProfile.value, false, emptySet(), emptySet(), emptySet()) },
            now = { now }, onReminderSet = onSet,
        )

    @Test fun `opening the app offers the active profile's missed tune once, while its programme is on`() = runBlocking {
        val airing = reminder(1, start = now - 20 * 60_000)
        reminder(2, start = now - 3 * hour, end = now - hour) // ended
        reminder(3, profile = 2, start = now - 10 * 60_000) // another profile's
        reminder(4, start = now + hour) // still to come
        val offered = programReminders().takeMissedTunes()
        assertEquals(listOf(airing.id), offered.map { it.id })
        assertEquals("taken once; ended removed; others untouched", listOf(3L, 4L), rows.map { it.id })
        assertTrue(programReminders().takeMissedTunes().isEmpty())
    }

    @Test fun `a restart keeps an airing missed tune for its profile, removes ended ones, re-arms future ones`() = runBlocking {
        reminder(1, start = now - 20 * 60_000)
        reminder(2, start = now - 3 * hour, end = now - hour)
        reminder(3, start = now + hour)
        ReminderRelinker(reminderDao, mockk(relaxed = true), jobs, now = { now }).restoreAfterRestart()
        assertEquals(listOf(1L, 3L), rows.map { it.id })
        assertEquals(listOf(3L), scheduled)
    }

    @Test fun `obsolete - half an hour after the start a reminder neither notifies nor tunes, it is removed`() {
        val r = reminder(1, start = now - 31 * 60_000)
        screenListening = true
        assertEquals(ReminderFiring.Outcome.EXPIRED, fire(ReminderFiring.Type.AUTOTUNE, r))
        assertTrue(rows.isEmpty())
    }

    // ---- profile isolation of the system notification ----

    @Test fun `the warning is posted only for the profile in use - never another profile's title`() {
        val mine = reminder(1)
        val theirs = reminder(2, profile = 2)
        assertEquals(ReminderFiring.Outcome.NOTIFIED, fire(ReminderFiring.Type.WARNING, mine))
        assertEquals(ReminderFiring.Outcome.SKIPPED_OTHER_PROFILE, fire(ReminderFiring.Type.WARNING, theirs))
        assertEquals(listOf(1L), notified)
        assertEquals("the warning never deletes", 2, rows.size)
    }

    // ---- F3 (OwnTV 5.2.3 audit, v40): two profiles, one programme, one shared pair of jobs ----

    private fun sameProgramme(): Pair<ReminderEntity, ReminderEntity> {
        val p1 = reminder(1, start = now)
        val p2 = p1.copy(id = 2, profileId = 2).also { rows += it } // same channel + start, other profile
        return p1 to p2
    }

    @Test fun `the shared job warns and tunes for the profile in use, whichever reminder id it carries`() {
        val (p1, p2) = sameProgramme()
        activeProfile.value = 2L
        assertEquals(ReminderFiring.Outcome.NOTIFIED, fire(ReminderFiring.Type.WARNING, p1)) // job enqueued last by profile 1
        assertEquals(listOf(2L), notified)
        screenListening = true
        assertEquals(ReminderFiring.Outcome.TUNED, fire(ReminderFiring.Type.AUTOTUNE, p1))
        assertEquals("profile 1 keeps its reminder for later (BUG-041)", listOf(p1.id), rows.map { it.id })
        assertTrue(rows.none { it.id == p2.id })
    }

    @Test fun `with neither profile on screen the warning is skipped and both reminders are kept`() {
        val (p1, _) = sameProgramme()
        activeProfile.value = 3L
        assertEquals(ReminderFiring.Outcome.SKIPPED_OTHER_PROFILE, fire(ReminderFiring.Type.WARNING, p1))
        assertTrue(notified.isEmpty())
        assertEquals(2, rows.size)
    }

    @Test fun `an obsolete programme removes every profile's reminder for it`() {
        val (p1, _) = sameProgramme()
        val late = ReminderFiring(reminderDao, { notified += it.id }, { it.profileId == activeProfile.value }, { true },
            now = { p1.programStartMs + ReminderFiring.LATE_LIMIT_MS + 1 })
        assertEquals(ReminderFiring.Outcome.EXPIRED, runBlocking { late.fire(ReminderFiring.Type.AUTOTUNE, p1.id, p1.channelId, p1.programStartMs) })
        assertTrue(rows.isEmpty())
    }

    // ---- BUG-042 ----

    @Test fun `the notification's tap is a reminder deep link the app parses`() {
        mockkStatic(android.net.Uri::class)
        try {
            val uri = mockk<android.net.Uri> {
                every { scheme } returns "owntv"
                every { host } returns "reminder"
                every { getQueryParameter("id") } returns "42"
            }
            assertEquals(LauncherDeepLink.Reminder(42), LauncherDeepLink.parse(uri))
            every { uri.getQueryParameter("id") } returns "0"
            assertNull("no such reminder id", LauncherDeepLink.parse(uri))
        } finally {
            unmockkStatic(android.net.Uri::class)
        }
    }

    private fun src(path: String) =
        (File("src/main/$path").takeIf(File::exists) ?: File("app/src/main/$path")).readText()

    @Test fun `wiring - the tap reaches the reminder's own checks, missed tunes are offered not forced`() {
        val notifier = src("java/tv/own/owntv/core/notification/ReminderNotifier.kt")
        assertTrue(notifier.contains("data = tapUri(reminder.id)"))
        assertFalse("the extra nobody read is gone", notifier.contains("putExtra(EXTRA_CHANNEL_ID"))
        assertTrue(notifier.contains("reminder.id.toInt(), // one per reminder"))
        val shell = src("java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("is LauncherDeepLink.Reminder -> {\n                reminderTapId = deepLink.reminderId"))
        val tap = shell.substringAfter("LaunchedEffect(reminderTapId) {").substringBefore("val sidebarLabel")
        assertTrue("same path as the banner's Watch (BUG-045 re-check)", tap.contains("watchReminder(reminder)"))
        val missed = shell.substringAfter("programReminders.takeMissedTunes()").substringBefore("val dismissReminderBanner")
        assertTrue(missed.contains("if (programReminders.tuneChannelId(offer) == null) return@launch"))
        assertTrue("a banner, never a tune without the customer", missed.contains("ReminderBannerState(offer, starting = true)"))
        assertFalse(missed.contains("tuneReminderChannel("))
        val activity = src("java/tv/own/owntv/MainActivity.kt")
        assertTrue(activity.contains("pendingDeepLink = LauncherDeepLink.parse(intent.data)"))
    }

    // ---- BUG-027 ----

    @Test fun `the permission is asked only on Android 13+, only when missing, once per run, and only when a reminder is set`() = runBlocking {
        assertFalse(NotificationPermissionRequests.shouldAsk(32, granted = false))
        assertTrue(NotificationPermissionRequests.shouldAsk(33, granted = false))
        assertFalse(NotificationPermissionRequests.shouldAsk(34, granted = true))

        var asked = 0
        val reminders = programReminders(onSet = { asked++ })
        val ch = ChannelEntity(id = 500, sourceId = 10, name = "C", streamUrl = "s")
        assertEquals(ProgramReminders.SetResult.ENDED, reminders.set(ch, "Gone", now - 2 * hour, now - hour))
        assertEquals("a refused reminder asks nothing", 0, asked)
        assertEquals(ProgramReminders.SetResult.SET, reminders.set(ch, "Later", now + hour, now + 2 * hour))
        assertEquals(1, asked)

        NotificationPermissionRequests.resetForTest()
        val got = java.util.concurrent.atomic.AtomicInteger()
        val job = launch(Dispatchers.Default) { NotificationPermissionRequests.requests.collect { got.incrementAndGet() } }
        kotlinx.coroutines.delay(300) // the activity is collecting
        repeat(3) { NotificationPermissionRequests.requestIfNeeded(); kotlinx.coroutines.delay(100) } // each would be delivered
        withTimeout(5_000) { while (got.get() == 0) kotlinx.coroutines.delay(5) }
        kotlinx.coroutines.delay(100)
        assertEquals("once per app run", 1, got.get())
        job.cancel()

        val settings = src("java/tv/own/owntv/features/settings/UpcomingRemindersScreen.kt")
        assertTrue("Settings says when notifications are off", settings.contains("R.string.content_reminder_notifications_off"))
        val notifier = src("java/tv/own/owntv/core/notification/ReminderNotifier.kt")
        assertTrue("nothing is posted (or thrown) when they are off", notifier.contains("if (!compat.areNotificationsEnabled()) {"))
    }

    // ---- COMPAT-002 ----

    @Test fun `exact alarms - always below Android 12, from 12 only with the user's grant, never on an error`() {
        assertTrue(ReminderAlarms.exactAllowed(30) { false })
        assertTrue(ReminderAlarms.exactAllowed(31) { true })
        assertFalse(ReminderAlarms.exactAllowed(31) { false })
        assertFalse(ReminderAlarms.exactAllowed(34) { throw SecurityException("synthetic") })
        val r = reminder(1, start = now + 10 * 60_000)
        assertEquals(mapOf(ReminderFiring.Type.WARNING to r.programStartMs - 60_000, ReminderFiring.Type.AUTOTUNE to r.programStartMs), ReminderAlarms.triggers(r, now))
        val late = reminder(2, start = now - 1)
        assertTrue("a moment already passed fires now", ReminderAlarms.triggers(late, now).values.all { it == now })
    }

    @Test fun `after a reboot, an update or a clock change every reminder still to come is re-armed, nothing deleted`() = runBlocking {
        reminder(1, start = now - 10 * 60_000)
        reminder(2, start = now + hour)
        reminder(3, profile = 2, start = now + 2 * hour)
        ReminderAlarms.rescheduleAll(reminderDao, jobs, now)
        assertEquals(listOf(2L, 3L), scheduled)
        assertEquals(3, rows.size)
    }

    @Test fun `wiring - exact alarm and WorkManager share one key and cancel each other, receiver private, no new prompts`() {
        val scheduler = src("java/tv/own/owntv/core/sync/work/ReminderScheduler.kt")
        assertTrue(scheduler.contains("runCatching { ReminderAlarms.schedule(context, reminder, now) }"))
        assertTrue(scheduler.contains("runCatching { ReminderAlarms.cancel(context, channelId, programStartMs) }"))
        assertTrue(src("java/tv/own/owntv/core/sync/work/ReminderWorker.kt").contains("ReminderAlarms.cancel(applicationContext, type, channelId, programStartMs)"))
        val alarms = src("java/tv/own/owntv/core/sync/work/ReminderAlarms.kt")
        assertTrue(alarms.contains("runCatching { WorkManager.getInstance(context).cancelUniqueWork(name) }"))
        val manifest = src("AndroidManifest.xml")
        assertTrue(manifest.contains("android.permission.SCHEDULE_EXACT_ALARM"))
        assertFalse("never the restricted alarm-clock permission", manifest.contains("USE_EXACT_ALARM"))
        val receiver = manifest.substringAfter("android:name=\".core.sync.work.ReminderAlarmReceiver\"").substringBefore("</receiver>")
        assertTrue(receiver.contains("android:exported=\"false\""))
        listOf("BOOT_COMPLETED", "MY_PACKAGE_REPLACED", "TIME_SET").forEach { assertTrue(it, receiver.contains("android.intent.action.$it")) }
    }
}
