package tv.own.owntv.core.content

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType

/**
 * The shared rules behind Sports and Rooms (BUG-025 / ROOMS-008): always the ACTIVE profile's rules, never
 * the previous profile's after a switch, and null (= nothing may play) when they cannot be read.
 */
class LiveChannelAccessReaderTest {

    private val adult = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "XXX | Adults", remoteId = "x")
    private val adultChannel = ChannelEntity(id = 2, sourceId = 1, categoryId = adult.id, name = "X", streamUrl = "s", remoteId = "2")

    private val activeProfile = MutableStateFlow(1L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun reader(): LiveChannelAccessReader {
        val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns activeProfile
        every { settings.defaultSourceId } returns flowOf(-1L)
        val sourceDao = mockk<tv.own.owntv.core.database.dao.SourceDao>(relaxed = true)
        every { sourceDao.observeForProfile(any()) } returns flowOf(listOf(SourceEntity(id = 1, name = "P", type = SourceType.XTREAM, url = "x")))
        val categoryDao = mockk<tv.own.owntv.core.database.dao.CategoryDao>(relaxed = true)
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(listOf(adult))
        val profileDao = mockk<tv.own.owntv.core.database.dao.ProfileDao>(relaxed = true)
        every { profileDao.observeById(1L) } returns flowOf(ProfileEntity(id = 1, name = "Parent", avatarColor = 0, isKids = false))
        every { profileDao.observeById(2L) } returns flowOf(ProfileEntity(id = 2, name = "Kids", avatarColor = 0, isKids = true))
        every { profileDao.observeById(3L) } returns flowOf(ProfileEntity(id = 3, name = "Broken", avatarColor = 0, isKids = false))
        val customize = mockk<tv.own.owntv.core.customize.CustomizationStore>(relaxed = true)
        every { customize.observe(any(), MediaType.LIVE) } answers {
            if (firstArg<Long>() == 3L) flow { throw java.io.IOException("unreadable") } else flowOf(SectionCustomizations())
        }
        return LiveChannelAccessReader(settings, sourceDao, categoryDao, profileDao, customize, scope)
    }

    @After fun tearDown() = scope.cancel()

    private suspend fun eventually(what: String, check: suspend () -> Boolean) {
        runCatching { withTimeout(5_000) { while (!check()) delay(10) } }
            .onFailure { throw AssertionError("timed out waiting for: $what") }
    }

    @Test fun `current returns the active profile's rules`() = runBlocking {
        val r = reader()
        val parent = r.current()!!
        assertEquals(1L, parent.profileId)
        assertTrue(parent.allows(adultChannel))
    }

    @Test fun `after a switch to Kids the rules are the Kids profile's, never the parent's`() = runBlocking {
        val r = reader()
        assertEquals(1L, r.current()!!.profileId)
        activeProfile.value = 2L
        // Even before the shared state has caught up, current() only ever answers for the active profile.
        val kids = r.current()!!
        assertEquals(2L, kids.profileId)
        assertFalse(kids.allows(adultChannel))
        eventually("state follows the switch") { r.state.value?.profileId == 2L }
    }

    @Test fun `rules that cannot be read fail closed`() = runBlocking {
        val r = reader()
        activeProfile.value = 3L
        assertNull(r.current(timeoutMs = 500))
        eventually("state cleared") { r.state.value == null }
        // A later switch recovers.
        activeProfile.value = 1L
        assertEquals(1L, r.current()!!.profileId)
    }

    @Test fun `no profile means no rules`() = runBlocking {
        val r = reader()
        activeProfile.value = -1L
        assertNull(r.current(timeoutMs = 500))
    }
}
