package tv.own.owntv.features.profiles

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.content.ProfileManagementGuard
import tv.own.owntv.core.content.ProfileManagementGuard.Denial
import tv.own.owntv.core.content.ProfileManagementGuard.Operation
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.util.Pin
import tv.own.owntv.core.util.PinAttemptLimiter

/**
 * BUG-046 through the real [ProfilesViewModel]: every profile mutation (create, edit, rename, Kids flag, PIN,
 * delete) is refused for a Kids profile and, on a protected profile, without that profile's PIN — whichever
 * screen or direct call asks. Parents keep managing profiles as before. Plus the restore merge rule.
 */
class ProfileManagementTest {

    private val parentPin = "2468"
    private val parent = ProfileEntity(id = 1, name = "Parent", avatarColor = 0, isKids = false, pinHash = Pin.hash(parentPin))
    private val kids = ProfileEntity(id = 2, name = "Kids", avatarColor = 0, isKids = true)
    private val adult = ProfileEntity(id = 3, name = "Adult", avatarColor = 0, isKids = false)

    private val rows = linkedMapOf(parent.id to parent, kids.id to kids, adult.id to adult)
    private var writes = 0
    private val dao = mockk<ProfileDao>(relaxed = true).also { d ->
        coEvery { d.getById(any()) } answers { rows[firstArg()] }
        coEvery { d.getAllOnce() } answers { rows.values.toList() }
        coEvery { d.count() } answers { rows.size }
        every { d.observeAll() } returns kotlinx.coroutines.flow.flowOf(rows.values.toList())
        coEvery { d.update(any()) } answers { writes++; val p = firstArg<ProfileEntity>(); rows[p.id] = p }
        coEvery { d.setPin(any(), any()) } answers { writes++; rows[firstArg()] = rows.getValue(firstArg()).copy(pinHash = secondArg()) }
        coEvery { d.delete(any()) } answers { writes++; rows.remove(firstArg<ProfileEntity>().id) }
        coEvery { d.insert(any()) } answers { writes++; val id = 10L + rows.size; rows[id] = firstArg<ProfileEntity>().copy(id = id); id }
    }

    private class MemoryStore : PinAttemptLimiter.Store {
        val entries = mutableMapOf<String, PinAttemptLimiter.Entry>()
        override fun read(key: String) = entries[key]
        override fun write(key: String, entry: PinAttemptLimiter.Entry?) { if (entry == null) entries.remove(key) else entries[key] = entry }
    }

    private val active = MutableStateFlow(kids.id)
    private val limiter = PinAttemptLimiter(MemoryStore())
    private val guard = ProfileManagementGuard(dao, active, limiter)
    private lateinit var vm: ProfilesViewModel
    private val transitions = tv.own.owntv.core.profiles.ProfileTransitions()

    private fun TestScope.setUp(): List<Denial> {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns active
        vm = ProfilesViewModel(dao, mockk(relaxed = true), settings, mockk(relaxed = true), mockk(relaxed = true), limiter, guard, mockk(relaxed = true), transitions)
        val denials = mutableListOf<Denial>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.denials.toList(denials) } // subscribed before any call
        return denials
    }

    @After fun tearDown() {
        if (::vm.isInitialized) vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    // ---- Kids: nothing goes through, whatever calls it ----

    @Test fun `a Kids profile cannot remove the parent's PIN, clear its own Kids flag, create or delete`() = runTest {
        val denials = setUp()
        vm.edit(parent, "Parent", 0, isKids = false, pin = "")        // remove the parent's PIN
        vm.setPin(parent, null)
        vm.edit(kids, "Kids", 0, isKids = false, pin = null)          // clear its own Kids flag
        vm.setKids(kids, false)
        vm.create("Grown-up", 0, isKids = false, pin = null, defaultName = "x")
        vm.delete(parent)
        vm.rename(adult, "Mine")
        advanceUntilIdle()
        assertEquals("nothing was written", 0, writes)
        assertEquals(parent.pinHash, rows.getValue(parent.id).pinHash)
        assertTrue(rows.getValue(kids.id).isKids)
        assertTrue("refusals are reported as Kids-profile refusals", denials.isNotEmpty() && denials.all { it == Denial.KIDS_PROFILE })
    }

    // ---- Adults: protected profiles need their PIN ----

    @Test fun `an adult cannot change or delete the protected parent profile without its PIN`() = runTest {
        val denials = setUp()
        active.value = adult.id
        vm.edit(parent, "Parent", 0, isKids = false, pin = "")
        vm.delete(parent)
        advanceUntilIdle()
        assertEquals(0, writes)
        assertEquals(listOf(Denial.PIN_REQUIRED, Denial.PIN_REQUIRED), denials)
    }

    @Test fun `a wrong PIN changes nothing, the right PIN allows exactly that change`() = runTest {
        setUp()
        active.value = parent.id
        assertEquals(ProfileManagementGuard.UnlockResult.Refused(PinAttemptLimiter.Result.Rejected(0L)), vm.unlock(parent, Operation.EDIT, "0000"))
        vm.edit(parent, "Parent", 0, isKids = false, pin = "")
        advanceUntilIdle()
        assertEquals(0, writes)

        assertEquals(ProfileManagementGuard.UnlockResult.Unlocked, vm.unlock(parent, Operation.EDIT, parentPin))
        vm.edit(parent, "Parent", 0, isKids = false, pin = "") // remove its own PIN, legitimately
        advanceUntilIdle()
        assertNull(rows.getValue(parent.id).pinHash)
    }

    @Test fun `a profile switch after unlocking voids the authorization`() = runTest {
        setUp()
        active.value = parent.id
        vm.unlock(parent, Operation.DELETE, parentPin)
        active.value = kids.id
        vm.delete(parent)
        advanceUntilIdle()
        assertEquals(0, writes)
        assertTrue(parent.id in rows)
    }

    @Test fun `ordinary profile management by an adult still works`() = runTest {
        val denials = setUp()
        active.value = adult.id
        vm.create("Second Kids", 0, isKids = true, pin = null, defaultName = "x")
        vm.edit(kids, "Kids", 4, isKids = true, pin = "1234")  // set a PIN on the Kids profile
        vm.rename(adult, "Me")
        advanceUntilIdle()
        assertEquals(3, writes)
        assertTrue(rows.values.any { it.name == "Second Kids" && it.isKids })
        assertTrue(Pin.verify("1234", rows.getValue(kids.id).pinHash))
        assertEquals("Me", rows.getValue(adult.id).name)
        assertTrue(denials.isEmpty())
        // Deleting a now-protected profile needs its PIN too.
        vm.delete(rows.getValue(kids.id))
        advanceUntilIdle()
        assertTrue(kids.id in rows)
        vm.unlock(rows.getValue(kids.id), Operation.DELETE, "1234")
        vm.delete(rows.getValue(kids.id))
        advanceUntilIdle()
        assertTrue(kids.id !in rows)
    }

    // ---- Restore never loosens a device profile ----

    @Test fun `a restore cannot clear a Kids flag or replace or remove a device PIN`() {
        val deviceKids = kids.copy(pinHash = null)
        val fromBackup = kids.copy(isKids = false, pinHash = null, avatarId = 7)
        val merged = BackupManager.restoredProfile(deviceKids, fromBackup)
        assertTrue(merged.isKids)
        assertEquals(7, merged.avatarId)

        val withPin = BackupManager.restoredProfile(parent, parent.copy(pinHash = Pin.hash("0000")))
        assertEquals("the device PIN is kept", parent.pinHash, withPin.pinHash)
        assertEquals(parent.pinHash, BackupManager.restoredProfile(parent, parent.copy(pinHash = null)).pinHash)

        // A restore may add restrictions: a Kids flag, or a PIN on a profile that has none.
        val added = BackupManager.restoredProfile(adult, adult.copy(isKids = true, pinHash = Pin.hash("5555")))
        assertTrue(added.isKids)
        assertTrue(Pin.verify("5555", added.pinHash))
    }
}
