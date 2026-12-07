package tv.own.owntv.features.settings

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.companion.CompanionController
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.entity.ProfileEntity
import java.io.File

/**
 * Phase 10O Stage 6B: on a Kids profile, Backup is refused when Export or Restore is pressed, before a step shows
 * household profile names, a companion PIN or a backup's contents (BACKUP-EXPORT-LATE-AUTH-001). Guide feeds and the
 * Add Source / phone-import step are not shown or started (KIDS-EPG-SOURCE-VISIBLE-001). A parent keeps all of it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KidsPrivacyEntryTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val parent = ProfileEntity(id = 1, name = "Parent", avatarColor = 0)
    private val kids = ProfileEntity(id = 2, name = "Kid", avatarColor = 0, isKids = true)
    private val active = MutableStateFlow(kids.id)
    private val profileDao = mockk<ProfileDao>(relaxed = true)
    private val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true)
    private val backup = mockk<BackupManager>(relaxed = true)
    private val companion = mockk<CompanionController>(relaxed = true)
    private lateinit var vm: BackupViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { settings.activeProfileId } returns active
        coEvery { profileDao.getById(any()) } answers { listOf(parent, kids).firstOrNull { it.id == firstArg<Long>() } }
        coEvery { profileDao.getAllOnce() } returns listOf(parent, kids)
        vm = BackupViewModel(backup, profileDao, settings, companion, mockk(relaxed = true))
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun opened(): Boolean {
        var opened = false
        vm.beginBackupAction { opened = true }
        scope.runCurrent()
        return opened
    }

    @Test fun `Kids - Export and Restore are refused on the press, and no step reveals anything`() {
        assertFalse(opened())
        assertEquals(BackupViewModel.State.Error(BackupError.EXPORT_NOT_ALLOWED), vm.state.value)
        vm.loadProfiles(); scope.runCurrent()
        assertNull("no household profile names", vm.profileChoices.value)
        vm.startRemoteRestore(); scope.runCurrent()
        verify(exactly = 0) { companion.startForBackupRestore(any()) }
        vm.inspect(File("backup.own")); scope.runCurrent()
        coVerify(exactly = 0) { backup.sectionsIn(any()) }
        coVerify(exactly = 0) { backup.isSealed(any()) }
    }

    @Test fun `a parent keeps Backup unchanged`() {
        active.value = parent.id
        assertTrue(opened())
        vm.loadProfiles(); scope.runCurrent()
        assertEquals(listOf("Parent", "Kid"), vm.profileChoices.value?.profiles?.map { it.name })
        vm.startRemoteRestore(); scope.runCurrent()
        verify(exactly = 1) { companion.startForBackupRestore(any()) }
    }

    @Test fun `wiring - the Backup buttons, Add Source and EPG Sources check before they show anything`() {
        fun src(path: String) = (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path")).readText()
        val backupScreen = src("features/settings/BackupScreen.kt")
        assertTrue(backupScreen.contains("vm.beginBackupAction { showExportChooser = true }"))
        assertTrue(backupScreen.contains("vm.beginBackupAction { showRestoreChooser = true }"))
        assertFalse(backupScreen.contains("showExportChooser = true }, enabled"))
        val sources = src("features/settings/ManageSourcesScreen.kt")
        assertTrue(sources.contains("vm.beginParentOnly(tv.own.owntv.core.content.ParentAccessGuard.Action.PLAYLISTS) { showAdd = true }"))
        val epg = src("features/settings/EpgSourcesScreen.kt")
        assertTrue("the feeds are read only after the check", epg.indexOf("if (mayManage != true)") in 0 until epg.indexOf("vm.sources.collectAsStateWithLifecycle()"))
        val settingsVm = src("features/settings/SettingsViewModel.kt")
        val resync = settingsVm.substringAfter("    fun resync(source: SourceEntity").substringBefore("catalogSyncScheduler.enqueueSync(")
        assertTrue("RESYNC-LOG-BEFORE-GUARD-001", resync.indexOf("parentOnly(") in 0 until resync.indexOf("resync enqueue"))
        val listener = settingsVm.substringAfter("fun startRemoteListener(").substringBefore("\n")
        assertTrue(listener.contains("parentOnly(") && listener.contains("companion.start(port)"))
    }
}
