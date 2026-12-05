package tv.own.owntv.core.backup

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.content.ProfileManagementGuard
import tv.own.owntv.core.database.dao.ProfileDao
import java.io.File

/**
 * BUG-046: a restore the guard refuses (a Kids profile, or an unknown profile behind a parental lock) fails
 * before the backup is read and before any profile, source or setting is written.
 */
class RestoreGuardTest {

    @Test fun `a refused restore writes nothing`() = runBlocking {
        val profileDao = mockk<ProfileDao>(relaxed = true)
        val guard = mockk<ProfileManagementGuard> { coEvery { mayRestore() } returns false }
        val manager = BackupManager(
            profileDao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), File("unused-backgrounds"), File("unused-subtitles"), guard,
        )
        val result = manager.import(File("does-not-exist.own"))
        assertTrue(result.exceptionOrNull() is BackupManager.RestoreNotAllowedException)
        coVerify(exactly = 0) { profileDao.getAllOnce() }
        coVerify(exactly = 0) { profileDao.insert(any()) }
        coVerify(exactly = 0) { profileDao.update(any()) }
    }
}
