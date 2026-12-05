package tv.own.owntv.core.content

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.content.ProfileManagementGuard.Decision
import tv.own.owntv.core.content.ProfileManagementGuard.Denial
import tv.own.owntv.core.content.ProfileManagementGuard.Operation
import tv.own.owntv.core.content.ProfileManagementGuard.UnlockResult
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.util.Pin
import tv.own.owntv.core.util.PinAttemptLimiter

/**
 * BUG-046: who may change profiles. Kids profiles manage nothing; a PIN-protected profile changes only
 * after its own PIN (rate-limited, shared with the gate), for one operation, by the profile that entered it,
 * for a few minutes; profiles cannot be added from the gate or restored around a parental lock.
 */
class ProfileManagementGuardTest {

    private val parentPin = "2468"
    private val parent = ProfileEntity(id = 1, name = "Parent", avatarColor = 0, isKids = false, pinHash = Pin.hash(parentPin))
    private val adult = ProfileEntity(id = 3, name = "Other adult", avatarColor = 0, isKids = false)
    private val kids = ProfileEntity(id = 2, name = "Kids", avatarColor = 0, isKids = true)

    private val rows = mutableMapOf(parent.id to parent, kids.id to kids, adult.id to adult)
    private var daoFails = false
    private val dao = mockk<ProfileDao>().also { d ->
        coEvery { d.getById(any()) } answers { if (daoFails) error("db") else rows[firstArg()] }
        coEvery { d.getAllOnce() } answers { if (daoFails) error("db") else rows.values.toList() }
    }

    private class MemoryStore : PinAttemptLimiter.Store {
        val entries = mutableMapOf<String, PinAttemptLimiter.Entry>()
        override fun read(key: String) = entries[key]
        override fun write(key: String, entry: PinAttemptLimiter.Entry?) { if (entry == null) entries.remove(key) else entries[key] = entry }
    }

    private var now = 1_000_000_000L
    private val store = MemoryStore()
    private val limiter = PinAttemptLimiter(store) { now }
    private val active = MutableStateFlow(parent.id)
    private val guard = ProfileManagementGuard(dao, active, limiter) { now }

    private fun <T> run(block: suspend () -> T): T = runBlocking { block() }

    // ---- Kids profiles manage nothing ----

    @Test fun `a Kids profile may not manage, create, edit or delete any profile`() = run {
        active.value = kids.id
        assertEquals(Decision.Denied(Denial.KIDS_PROFILE), guard.mayManage())
        assertEquals(Decision.Denied(Denial.KIDS_PROFILE), guard.authorize(null))                   // create
        assertEquals(Decision.Denied(Denial.KIDS_PROFILE), guard.authorize(kids))                   // own Kids flag
        assertEquals(Decision.Denied(Denial.KIDS_PROFILE), guard.authorize(parent))                 // parent's PIN
        assertEquals(Decision.Denied(Denial.KIDS_PROFILE), guard.authorize(parent, Operation.DELETE))
        assertEquals(Decision.Denied(Denial.KIDS_PROFILE), guard.authorize(adult))                  // even unprotected
    }

    @Test fun `a Kids profile cannot unlock a protected profile even with its PIN, and the PIN is not checked`() = run {
        active.value = kids.id
        assertEquals(UnlockResult.NotAllowed(Denial.KIDS_PROFILE), guard.unlock(parent, Operation.EDIT, parentPin))
        assertTrue("no PIN check was recorded", store.entries.isEmpty())
        assertEquals(Decision.Denied(Denial.KIDS_PROFILE), guard.authorize(parent))
    }

    @Test fun `no known active profile refuses everything`() = run {
        active.value = -1L
        assertEquals(Decision.Denied(Denial.NO_ACTIVE_PROFILE), guard.mayManage())
        assertEquals(Decision.Denied(Denial.NO_ACTIVE_PROFILE), guard.authorize(null))
        active.value = 99L // a deleted profile
        assertEquals(Decision.Denied(Denial.NO_ACTIVE_PROFILE), guard.authorize(adult))
        daoFails = true
        active.value = parent.id
        assertEquals(Decision.Denied(Denial.NO_ACTIVE_PROFILE), guard.mayManage())
    }

    // ---- Protected profiles need their own PIN ----

    @Test fun `a protected profile changes only after its PIN, and the PIN is good for one change`() = run {
        assertEquals(Decision.Allowed, guard.mayManage())
        assertTrue(guard.needsPin(parent, Operation.EDIT))
        assertEquals(Decision.Denied(Denial.PIN_REQUIRED), guard.authorize(parent))
        assertEquals(UnlockResult.Unlocked, guard.unlock(parent, Operation.EDIT, parentPin))
        assertFalse(guard.needsPin(parent, Operation.EDIT))
        assertEquals(Decision.Allowed, guard.authorize(parent))
        assertEquals("used up", Decision.Denied(Denial.PIN_REQUIRED), guard.authorize(parent))
    }

    @Test fun `a wrong PIN authorizes nothing`() = run {
        assertEquals(UnlockResult.Refused(PinAttemptLimiter.Result.Rejected(0L)), guard.unlock(parent, Operation.EDIT, "0000"))
        assertEquals(Decision.Denied(Denial.PIN_REQUIRED), guard.authorize(parent))
    }

    @Test fun `an unlock is for that operation and that profile only`() = run {
        guard.unlock(parent, Operation.EDIT, parentPin)
        assertEquals(Decision.Denied(Denial.PIN_REQUIRED), guard.authorize(parent, Operation.DELETE))
        val other = ProfileEntity(id = 4, name = "Other parent", avatarColor = 0, pinHash = Pin.hash("1357"))
        rows[other.id] = other
        assertEquals(Decision.Denied(Denial.PIN_REQUIRED), guard.authorize(other))
        assertEquals(UnlockResult.Refused(PinAttemptLimiter.Result.Rejected(0L)), guard.unlock(other, Operation.EDIT, parentPin))
    }

    @Test fun `an unlock lapses after five minutes`() = run {
        guard.unlock(parent, Operation.DELETE, parentPin)
        now += ProfileManagementGuard.GRANT_TTL_MS
        assertEquals(Decision.Denied(Denial.PIN_REQUIRED), guard.authorize(parent, Operation.DELETE))
    }

    @Test fun `a profile switch voids an earlier unlock`() = run {
        guard.unlock(parent, Operation.EDIT, parentPin)
        active.value = adult.id // someone switched to another (unprotected adult) profile
        assertEquals(Decision.Denied(Denial.PIN_REQUIRED), guard.authorize(parent))
        active.value = parent.id // and back: the old unlock does not come back either
        assertEquals(Decision.Denied(Denial.PIN_REQUIRED), guard.authorize(parent))
    }

    @Test fun `a PIN set after the screen loaded still counts`() = run {
        val stale = adult // the screen's copy: no PIN
        rows[adult.id] = adult.copy(pinHash = Pin.hash("9999"))
        assertEquals(Decision.Denied(Denial.PIN_REQUIRED), guard.authorize(stale))
    }

    @Test fun `the PIN cooldown applies, shared with the profile gate`() = run {
        // Two wrong PINs at the gate, three here: the fifth starts the cooldown.
        repeat(2) { limiter.verify(PinAttemptLimiter.profileKey(parent.id), "0000") { Pin.verify(it, parent.pinHash) } }
        repeat(2) { guard.unlock(parent, Operation.EDIT, "0000") }
        assertEquals(UnlockResult.Refused(PinAttemptLimiter.Result.Rejected(30_000L)), guard.unlock(parent, Operation.EDIT, "0000"))
        assertTrue(guard.unlock(parent, Operation.EDIT, parentPin).let { it is UnlockResult.Refused && it.pin is PinAttemptLimiter.Result.CoolingDown })
        now += 30_000L
        assertEquals(UnlockResult.Unlocked, guard.unlock(parent, Operation.EDIT, parentPin))
    }

    // ---- Ordinary adult management keeps working ----

    @Test fun `an adult manages unprotected profiles with no PIN`() = run {
        active.value = adult.id
        assertEquals(Decision.Allowed, guard.authorize(null))
        assertEquals(Decision.Allowed, guard.authorize(kids))
        assertEquals(Decision.Allowed, guard.authorize(adult, Operation.DELETE))
        assertFalse(guard.needsPin(kids, Operation.EDIT))
    }

    // ---- Gate and restore ----

    @Test fun `adding from the gate is allowed only without a parental lock`() = run {
        assertFalse("an adult profile has a PIN", guard.mayAddFromGate())
        rows.remove(parent.id)
        assertTrue("no adult PIN", guard.mayAddFromGate())
        rows.clear()
        assertTrue("fresh install", guard.mayAddFromGate())
        daoFails = true
        assertFalse("unreadable profiles refuse", guard.mayAddFromGate())
    }

    @Test fun `restore is refused from a Kids profile and from an unknown profile behind a lock`() = run {
        assertTrue(guard.mayRestore())               // parent active
        active.value = kids.id
        assertFalse(guard.mayRestore())
        active.value = -1L
        assertFalse(guard.mayRestore())              // lock on, nobody known
        rows.remove(parent.id)
        assertTrue(guard.mayRestore())               // no lock
        rows.clear()
        active.value = kids.id
        assertTrue("fresh install", guard.mayRestore())
    }
}
