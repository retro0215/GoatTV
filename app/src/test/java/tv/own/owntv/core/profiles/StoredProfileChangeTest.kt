package tv.own.owntv.core.profiles

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * Phase 10N: the real [SettingsRepository] and its real storage, in a temporary folder. "Who's watching?", deleting the
 * active profile, a backup restore and finishing setup all change the profile with this one call.
 *
 * One real write only: on Windows, DataStore cannot replace its file a second time (Android can). Repeated changes are
 * covered by [ProfileTransitionsContractTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoredProfileChangeTest {
    @get:Rule val folder = TemporaryFolder()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() { appScope.cancel(); Dispatchers.resetMain() }

    @Test fun `what was playing ends while the old profile is still stored, and again once the new one is`() = runBlocking {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every { context.filesDir } returns folder.root
        val transitions = ProfileTransitions()
        val settings = SettingsRepository(context, mockk(relaxed = true), transitions)
        val seen = mutableListOf<Long>()
        transitions.onChange(scope = null) { seen += runBlocking { settings.activeProfileId.first() } }

        settings.setActiveProfile(1)
        assertEquals("finishing setup: from no profile", listOf(-1L, 1L), seen)
        seen.clear()
        settings.setActiveProfile(1)
        assertEquals("the same profile again is not a change", emptyList<Long>(), seen)
        assertEquals(1L, settings.activeProfileId.first())
        assertEquals(2, transitions.epoch)
    }
}
