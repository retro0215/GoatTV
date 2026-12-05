package tv.own.owntv.core.content

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.content.ParentAccessGuard.Action
import tv.own.owntv.core.content.ParentAccessGuard.Decision
import tv.own.owntv.core.content.ParentAccessGuard.Denial
import tv.own.owntv.core.content.ParentAccessGuard.UnlockResult
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.util.Pin
import tv.own.owntv.core.util.PinAttemptLimiter

/**
 * Phase 10O Stage 6A (KIDS-SETTINGS-ACCESS-001): the parent-only policy for shared and administrative actions,
 * enforced in the action handlers (SettingsViewModel, EpgSourcesViewModel, BackupViewModel, CustomizeViewModel).
 */
class ParentAccessGuardTest {
    private val parent = ProfileEntity(id = 1, name = "Parent", avatarColor = 0, pinHash = Pin.hash("4826"))
    private val kids = ProfileEntity(id = 2, name = "Kid", avatarColor = 0, isKids = true)
    private val kids2 = ProfileEntity(id = 3, name = "Kid 2", avatarColor = 0, isKids = true)
    private val openParent = ProfileEntity(id = 4, name = "Other adult", avatarColor = 0)

    private val profiles = mutableListOf(parent, kids, kids2, openParent)
    private val active = MutableStateFlow(kids.id)
    private var now = 1_000_000L
    private val dao = mockk<ProfileDao>().also { d ->
        coEvery { d.getById(any()) } answers { profiles.firstOrNull { it.id == firstArg<Long>() } }
        coEvery { d.getAllOnce() } answers { profiles.toList() }
    }
    private val store = object : PinAttemptLimiter.Store {
        val entries = mutableMapOf<String, PinAttemptLimiter.Entry>()
        override fun read(key: String) = entries[key]
        override fun write(key: String, entry: PinAttemptLimiter.Entry?) { if (entry == null) entries.remove(key) else entries[key] = entry }
    }
    private val guard = ParentAccessGuard(dao, active, PinAttemptLimiter(store) { now }) { now }

    @Test fun `a Kids profile is refused every shared action`() = runBlocking {
        for (action in Action.entries.filter { it != Action.CUSTOMIZE_PIN }) {
            assertEquals(action.name, Decision.Denied(Denial.KIDS_PROFILE), guard.authorize(action))
            assertEquals(action.name, Decision.Denied(Denial.KIDS_PROFILE), guard.check(action))
        }
    }

    @Test fun `a parent profile may run every action, PIN or not`() = runBlocking {
        for (id in listOf(parent.id, openParent.id)) {
            active.value = id
            Action.entries.forEach { assertEquals("$id ${it.name}", Decision.Allowed, guard.authorize(it)) }
        }
    }

    @Test fun `an unknown, deleted or unreadable active profile is refused`() = runBlocking {
        active.value = -1
        assertEquals(Decision.Denied(Denial.NO_ACTIVE_PROFILE), guard.authorize(Action.PLAYLISTS))
        active.value = 99
        assertEquals(Decision.Denied(Denial.NO_ACTIVE_PROFILE), guard.authorize(Action.BACKUP))
        coEvery { dao.getById(any()) } throws IllegalStateException("database closed")
        active.value = parent.id
        assertEquals(Decision.Denied(Denial.NO_ACTIVE_PROFILE), guard.authorize(Action.GLOBAL_RESET))
    }

    @Test fun `a Kids profile changes its Customize lock only after a parent PIN, once`() = runBlocking {
        assertEquals(Decision.Denied(Denial.PARENT_PIN_REQUIRED), guard.check(Action.CUSTOMIZE_PIN))
        assertEquals(UnlockResult.Unlocked, guard.unlockWithParentPin(Action.CUSTOMIZE_PIN, "4826"))
        assertEquals("checking uses nothing up", Decision.Allowed, guard.check(Action.CUSTOMIZE_PIN))
        assertEquals(Decision.Allowed, guard.authorize(Action.CUSTOMIZE_PIN))
        assertEquals("one PIN entry authorizes one change", Decision.Denied(Denial.PARENT_PIN_REQUIRED), guard.authorize(Action.CUSTOMIZE_PIN))
    }

    @Test fun `a parent PIN unlocks nothing but the Customize lock`() = runBlocking {
        assertEquals(UnlockResult.NotAvailable(Denial.KIDS_PROFILE), guard.unlockWithParentPin(Action.PLAYLISTS, "4826"))
        assertEquals(Decision.Denied(Denial.KIDS_PROFILE), guard.authorize(Action.PLAYLISTS))
    }

    @Test fun `the grant is void after a profile switch and after it lapses`() = runBlocking {
        guard.unlockWithParentPin(Action.CUSTOMIZE_PIN, "4826")
        active.value = kids2.id
        assertEquals(Decision.Denied(Denial.PARENT_PIN_REQUIRED), guard.authorize(Action.CUSTOMIZE_PIN))
        active.value = kids.id
        assertEquals("switching back does not revive it", Decision.Denied(Denial.PARENT_PIN_REQUIRED), guard.authorize(Action.CUSTOMIZE_PIN))
        guard.unlockWithParentPin(Action.CUSTOMIZE_PIN, "4826")
        now += ParentAccessGuard.GRANT_TTL_MS
        assertEquals(Decision.Denied(Denial.PARENT_PIN_REQUIRED), guard.authorize(Action.CUSTOMIZE_PIN))
    }

    @Test fun `a wrong parent PIN is refused and rate-limited like every other PIN`() = runBlocking {
        repeat(PinAttemptLimiter.FREE_FAILURES) {
            assertEquals(UnlockResult.Refused(PinAttemptLimiter.Result.Rejected(0L)), guard.unlockWithParentPin(Action.CUSTOMIZE_PIN, "0000"))
        }
        val fifth = guard.unlockWithParentPin(Action.CUSTOMIZE_PIN, "0000")
        assertEquals(UnlockResult.Refused(PinAttemptLimiter.Result.Rejected(30_000L)), fifth)
        val right = guard.unlockWithParentPin(Action.CUSTOMIZE_PIN, "4826")
        assertTrue("the right PIN is not even checked while cooling down", right is UnlockResult.Refused)
        assertTrue(guard.parentPinCooldownMs() > 0)
        assertEquals(Decision.Denied(Denial.PARENT_PIN_REQUIRED), guard.authorize(Action.CUSTOMIZE_PIN))
    }

    @Test fun `a Kids profile's own PIN or another Kids PIN is not a parent's`() = runBlocking {
        profiles.replaceAll { if (it.id == kids2.id) it.copy(pinHash = Pin.hash("1111")) else it }
        assertTrue(guard.unlockWithParentPin(Action.CUSTOMIZE_PIN, "1111") is UnlockResult.Refused)
    }

    @Test fun `without any parent PIN a Kids profile cannot change its Customize lock at all`() = runBlocking {
        profiles.replaceAll { if (it.id == parent.id) it.copy(pinHash = null) else it }
        assertEquals(Decision.Denied(Denial.NO_PARENT_PIN), guard.check(Action.CUSTOMIZE_PIN))
        assertEquals(UnlockResult.NotAvailable(Denial.NO_PARENT_PIN), guard.unlockWithParentPin(Action.CUSTOMIZE_PIN, "4826"))
    }
}
