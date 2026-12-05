package tv.own.owntv.features.setup

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.content.ProfileManagementGuard
import tv.own.owntv.core.database.dao.ProfileDao

/**
 * BUG-046: onboarding ("add a profile" from the gate) cannot create a profile behind a parental lock, even
 * if it is reached without the gate's own check; without a lock it creates profiles as before.
 */
class SetupProfileGuardTest {

    private val profileDao = mockk<ProfileDao>(relaxed = true).also { coEvery { it.insert(any()) } returns 42L }
    private lateinit var vm: SetupViewModel

    private fun build(mayAdd: Boolean) {
        val guard = mockk<ProfileManagementGuard> { coEvery { mayAddFromGate() } returns mayAdd }
        vm = SetupViewModel(
            profileDao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), guard,
        )
    }

    @After fun tearDown() {
        if (::vm.isInitialized) vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun `behind a parental lock onboarding creates no profile`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        build(mayAdd = false)
        var created: Long? = null
        vm.createProfile("Grown-up", 0, isKids = false, pin = null) { created = it }
        advanceUntilIdle()
        coVerify(exactly = 0) { profileDao.insert(any()) }
        assertEquals(null, created)
    }

    @Test fun `without a lock onboarding creates the profile as before`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        build(mayAdd = true)
        var created: Long? = null
        vm.createProfile("Me", 0, isKids = true, pin = null) { created = it }
        advanceUntilIdle()
        coVerify(exactly = 1) { profileDao.insert(match { it.name == "Me" && it.isKids }) }
        assertTrue(created == 42L)
    }
}
