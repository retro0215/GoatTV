package tv.own.owntv.core.repository

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tv.own.owntv.core.backup.UserDataResolver
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.sync.SyncManager
import tv.own.owntv.core.sync.work.ReminderRelinker
import java.io.File

/**
 * D4 (Phase 10O): a cancelled sync used to skip the user-data relink (the cancellation passed straight through), although
 * the code said it always runs. It now re-attaches the snapshot before the cancellation goes on, and never purges.
 */
class SyncRelinkCancellationTest {

    private val source = SourceEntity(id = 3, name = "Synthetic", type = SourceType.XTREAM, url = "https://example.invalid")

    @Test(timeout = 5_000)
    fun `a cancelled sync still relinks the snapshot, without a purge, and stays cancelled`() = runBlocking {
        val snapshot = JSONArray().put(org.json.JSONObject().put("kind", "his"))
        val userData = mockk<UserDataResolver>(relaxed = true)
        coEvery { userData.exportForSource(3) } returns snapshot
        val syncManager = mockk<SyncManager>()
        coEvery { syncManager.sync(any(), any(), any(), any()) } throws CancellationException("the customer cancelled")
        val repo = SourceRepository(
            mockk(relaxed = true), syncManager, userData, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk<ReminderRelinker>(relaxed = true),
        )
        try {
            repo.sync(source, onProgress = {})
            fail("the cancellation must not be swallowed")
        } catch (e: CancellationException) {
            assertTrue(e.message == "the customer cancelled")
        }
        coVerify(exactly = 1) { userData.relinkAfterSync(snapshot, purge = false) }
        coVerify(exactly = 0) { userData.relinkAfterSync(any(), purge = true) }
    }

    @Test fun `the cancellation path runs the relink outside the cancelled job`() {
        val src = (File("src/main/java/tv/own/owntv/core/repository/SourceRepository.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/core/repository/SourceRepository.kt")).readText()
        val catch = src.substringAfter("} catch (e: kotlinx.coroutines.CancellationException) {").substringBefore("throw e")
        assertTrue(catch.contains("withContext(kotlinx.coroutines.NonCancellable) { relink(purge = false) }"))
    }

    @Test fun `Settings' clear also drops the automatic records of the same rows`() {
        fun read(p: String) = (File("src/main/java/tv/own/owntv/$p").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$p")).readText()
        val vm = read("features/settings/SettingsViewModel.kt").substringAfter("fun clearWatchHistory(").substringBefore("runCatching { launcherIntegrationRepository.refreshProfile(pid) }")
        assertTrue(vm.contains("userData?.forgetAutomaticWatchState(pid, historyTypes = null, progressTypes = null)"))
        assertTrue(vm.contains("userData?.forgetAutomaticWatchState(pid, historyTypes = setOf(type), progressTypes = setOfNotNull(progressType))"))
        assertTrue("series progress is stored under EPISODE", vm.contains("tv.own.owntv.core.model.MediaType.SERIES -> tv.own.owntv.core.model.MediaType.EPISODE"))
        assertTrue(read("di/AppModule.kt").substringAfter("SettingsViewModel(").substringBefore("\n        )").contains("userData = get(),"))
    }
}
