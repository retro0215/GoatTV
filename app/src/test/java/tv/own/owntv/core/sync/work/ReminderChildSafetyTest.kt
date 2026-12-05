package tv.own.owntv.core.sync.work

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.content.LiveChannelAccess
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ReminderDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ReminderEntity
import tv.own.owntv.core.model.MediaType

/**
 * BUG-045: a reminder's automatic tune (and the banner's Watch) checked only ownership and the playlist —
 * not Live TV's rules. A channel or group hidden after the reminder was set still tuned, and so did a
 * channel a playlist refresh re-linked into a group a Kids profile may not watch. Now both are refused,
 * unknown rules tune nothing, reminders are never deleted by the check, and allowed reminders work.
 * (Another profile's reminder never tuned and still does not — that ownership rule is unchanged.)
 */
class ReminderChildSafetyTest {

    private val news = CategoryEntity(id = 1, sourceId = 10, mediaType = MediaType.LIVE, name = "USA | News", remoteId = "n")
    private val adult = CategoryEntity(id = 2, sourceId = 10, mediaType = MediaType.LIVE, name = "XXX | Adults", remoteId = "x")

    private val newsChannel = ChannelEntity(id = 100, sourceId = 10, categoryId = news.id, name = "News 1", streamUrl = "s100", remoteId = "100")
    private val adultChannel = ChannelEntity(id = 200, sourceId = 10, categoryId = adult.id, name = "X 1", streamUrl = "s200", remoteId = "200")
    private val channels = listOf(newsChannel, adultChannel)

    private val parent = 1L
    private val kids = 2L
    private val activeProfile = MutableStateFlow(kids)
    private var rules: (Long) -> LiveChannelAccess? = { pid -> access(pid) }
    private var rulesAsked = 0

    private fun access(profileId: Long, cust: SectionCustomizations = SectionCustomizations()) =
        LiveChannelAccess.of(profileId, isKids = profileId == kids, categories = listOf(news, adult), customizations = cust)

    private fun reminder(id: Long, profileId: Long, channel: ChannelEntity) = ReminderEntity(
        id = id, profileId = profileId, sourceId = channel.sourceId, channelId = channel.id, channelName = channel.name,
        channelNumber = null, programId = null, programTitle = "Show", programStartMs = 2_000_000L, programEndMs = 3_000_000L,
        triggerAtMs = 1_940_000L, createdAtMs = 0L,
    )

    private val stored = mutableListOf<ReminderEntity>()
    private val reminderDao = mockk<ReminderDao>(relaxed = true).also { dao ->
        coEvery { dao.getById(any()) } answers { stored.find { it.id == firstArg<Long>() } }
        coEvery { dao.getFor(any(), any()) } answers { stored.find { it.channelId == firstArg<Long>() && it.programStartMs == secondArg<Long>() } }
        coEvery { dao.insert(any()) } answers { val r = firstArg<ReminderEntity>().copy(id = 900L + stored.size); stored += r; r.id }
    }
    private val channelDao = mockk<ChannelDao>().also { dao ->
        coEvery { dao.getById(any()) } answers { channels.find { it.id == firstArg<Long>() } }
    }
    private val sourceDao = mockk<SourceDao>().also { dao ->
        coEvery { dao.sourceIdsForProfile(any()) } returns listOf(10L)
    }
    private val relinker = ReminderRelinker(reminderDao, channelDao, object : ReminderJobs {
        override fun schedule(reminder: ReminderEntity) {}
        override fun cancel(channelId: Long, programStartMs: Long) {}
    })
    private val scheduled = mutableListOf<Long>()
    private val jobs = object : ReminderJobs {
        override fun schedule(reminder: ReminderEntity) { scheduled += reminder.id }
        override fun cancel(channelId: Long, programStartMs: Long) {}
    }
    private val reminders = ProgramReminders(
        reminderDao, channelDao, sourceDao, relinker, jobs, activeProfile,
        channelAccess = { rulesAsked++; rules(activeProfile.value) },
        now = { 1_000_000L },
    )

    private fun tune(r: ReminderEntity) = runBlocking { stored += r; reminders.tuneChannelId(r) }

    private fun assertNothingDeleted() {
        coVerify(exactly = 0) { reminderDao.deleteById(any()) }
        coVerify(exactly = 0) { reminderDao.delete(any(), any()) }
    }

    // ---- Automatic tune / Watch ----

    @Test fun `a Kids reminder on a channel now in an adult group does not tune, and is kept`() {
        assertNull(tune(reminder(1, kids, adultChannel)))
        assertNothingDeleted()
    }

    @Test fun `an allowed reminder still tunes`() {
        assertEquals(newsChannel.id, tune(reminder(1, kids, newsChannel)))
        activeProfile.value = parent
        assertEquals(adultChannel.id, tune(reminder(2, parent, adultChannel))) // the parent may watch it
    }

    @Test fun `a channel or group hidden after the reminder was set does not tune, on any profile`() {
        activeProfile.value = parent
        rules = { pid -> access(pid, SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(newsChannel) to "x"))) }
        assertNull(tune(reminder(1, parent, newsChannel)))
        rules = { pid -> access(pid, SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(news)))) }
        assertNull(tune(reminder(2, parent, newsChannel)))
        assertNothingDeleted()
    }

    @Test fun `unknown rules tune nothing`() {
        rules = { null }
        assertNull(tune(reminder(1, kids, newsChannel)))
        assertNothingDeleted()
    }

    @Test fun `rules for another profile (a switch in progress) tune nothing`() {
        rules = { access(parent) } // stale: still the parent's rules while Kids is on screen
        assertNull(tune(reminder(1, kids, newsChannel)))
    }

    @Test fun `a parent's reminder never tunes while the Kids profile is on screen`() {
        assertNull(tune(reminder(1, parent, adultChannel)))
        assertEquals("ownership refuses before any rules are read", 0, rulesAsked)
        assertNothingDeleted()
    }

    @Test fun `a switch to Kids after the reminder fired refuses the second check`() {
        activeProfile.value = parent
        val r = reminder(1, parent, adultChannel)
        assertEquals(adultChannel.id, tune(r))           // first check, as the start event arrives
        activeProfile.value = kids                        // profile switched before the tune ran
        assertNull(runBlocking { reminders.tuneChannelId(r) }) // the shell's check right before tuning
    }

    // ---- Setting a reminder ----

    @Test fun `a Kids profile cannot set a reminder on an adult channel`() = runBlocking {
        assertEquals(ProgramReminders.SetResult.RESTRICTED, reminders.set(adultChannel, "Show", 2_000_000L, 3_000_000L))
        assertTrue(stored.isEmpty())
        assertTrue(scheduled.isEmpty())
    }

    @Test fun `allowed reminders are set as before, and unknown rules refuse`() = runBlocking {
        assertEquals(ProgramReminders.SetResult.SET, reminders.set(newsChannel, "Show", 2_000_000L, 3_000_000L))
        assertEquals(1, scheduled.size)
        rules = { null }
        assertEquals(ProgramReminders.SetResult.RESTRICTED, reminders.set(newsChannel, "Later", 4_000_000L, 5_000_000L))
        assertEquals(1, stored.size)
    }
}
