package tv.own.owntv.core.download

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.database.dao.DownloadDao
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.model.DownloadStatus
import tv.own.owntv.core.model.MediaType
import java.io.File

/**
 * STORAGE-004: a deleted profile's download files, with temporary synthetic files only. The `downloads` rows are
 * an in-memory table that cascades like the real foreign key.
 */
class DownloadFileCleanupTest {

    @get:Rule val tmp = TemporaryFolder()

    private val rows = mutableListOf<DownloadEntity>()
    private val dao = mockk<DownloadDao>(relaxed = true)
    private val stopped = mutableListOf<Long>()
    private val released = mutableListOf<Long>()
    private val transfers = object : DownloadFileCleanup.Transfers {
        override suspend fun stop(id: Long) { stopped += id }
        override fun release(id: Long) { released += id }
    }
    private val ledgerSet = linkedSetOf<String>()
    private val ledger = object : DownloadFileCleanup.Ledger {
        override fun add(paths: Collection<String>) { ledgerSet += paths }
        override fun all(): Set<String> = ledgerSet.toSet()
        override fun remove(path: String) { ledgerSet -= path }
    }
    private lateinit var appRoot: File
    private lateinit var customRoot: File
    private var now = 10L * DownloadFileCleanup.MIN_ORPHAN_AGE_MS
    private lateinit var cleanup: DownloadFileCleanup

    @Before fun setUp() {
        appRoot = tmp.newFolder("Android", "data", "pkg", "files", "OwnTV")
        customRoot = tmp.newFolder("USB", "MyFolder")
        coEvery { dao.forProfile(any()) } answers { rows.filter { it.profileId == firstArg() } }
        coEvery { dao.ownedFilePaths() } answers { rows.mapNotNull { it.filePath } }
        cleanup = DownloadFileCleanup(dao, transfers, ledger, { appRoot }, { now })
    }

    private var nextId = 1L
    private fun download(profile: Long, file: File, status: DownloadStatus = DownloadStatus.COMPLETED, write: Boolean = true): DownloadEntity {
        if (write) { file.parentFile.mkdirs(); file.writeText("synthetic video bytes"); file.setLastModified(0) }
        return DownloadEntity(id = nextId++, profileId = profile, mediaType = MediaType.MOVIE, itemId = nextId, title = "t", streamUrl = "http://x.invalid/s", filePath = file.absolutePath, status = status)
            .also { rows += it }
    }

    /** The profile row is deleted: the FK cascade removes its downloads. */
    private fun cascade(profile: Long) { rows.removeAll { it.profileId == profile } }

    private fun deleteProfile(profile: Long) = runBlocking {
        val ids = cleanup.beforeProfileDeleted(profile)
        cascade(profile)
        cleanup.afterProfileDeleted(ids)
    }

    @Test fun `deleting a profile removes its download files`() {
        val a = download(1, File(appRoot, "Movies/A.mp4"))
        val b = download(1, File(appRoot, "Series/Show/Season 1/E1.mkv"))
        assertEquals(2, deleteProfile(1))
        assertFalse(File(a.filePath!!).exists()); assertFalse(File(b.filePath!!).exists())
        assertTrue("ledger finished", ledgerSet.isEmpty())
    }

    @Test fun `files of other profiles stay, and a file shared with another profile stays`() {
        val shared = File(appRoot, "Movies/Shared.mp4")
        download(1, shared)
        download(2, shared, write = false) // same title downloaded by profile 2: the same path
        val mine = download(1, File(appRoot, "Movies/Mine.mp4"))
        val theirs = download(2, File(appRoot, "Movies/Theirs.mp4"))
        assertEquals(1, deleteProfile(1))
        assertTrue(shared.exists())
        assertFalse(File(mine.filePath!!).exists())
        assertTrue(File(theirs.filePath!!).exists())
    }

    @Test fun `an active transfer is stopped before its file goes and released afterwards`() {
        val running = download(1, File(appRoot, "Movies/Running.mp4"), status = DownloadStatus.RUNNING)
        deleteProfile(1)
        assertEquals(listOf(running.id), stopped)
        assertEquals(listOf(running.id), released)
        assertFalse(File(running.filePath!!).exists())
    }

    @Test fun `a user-chosen download folder is cleaned for the deleted profile through the ledger`() {
        val f = download(1, File(customRoot, "Movies/Custom.mp4"))
        val stranger = File(customRoot, "Movies/HomeVideo.mp4").apply { writeText("customer's own file"); setLastModified(0) }
        deleteProfile(1)
        assertFalse(File(f.filePath!!).exists())
        assertTrue("never swept: not a download", stranger.exists())
        runBlocking { cleanup.sweepOrphans() }
        assertTrue("the sweep never touches a user-chosen folder", stranger.exists())
    }

    @Test fun `interrupted between the profile delete and the file delete - the next run finishes, idempotently`() = runBlocking {
        val f = download(1, File(customRoot, "Movies/Interrupted.mp4"))
        cleanup.beforeProfileDeleted(1)
        cascade(1) // ...and the process dies here
        assertTrue(File(f.filePath!!).exists())
        assertEquals(1, cleanup.processLedger()) // next maintenance run
        assertFalse(File(f.filePath!!).exists())
        assertEquals(0, cleanup.processLedger())
        assertTrue(ledgerSet.isEmpty())
    }

    @Test fun `if the profile delete failed the files stay`() = runBlocking {
        val f = download(1, File(appRoot, "Movies/Kept.mp4"))
        val ids = cleanup.beforeProfileDeleted(1)
        // profileDao.delete threw: rows still there
        cleanup.afterProfileDeleted(ids)
        assertTrue(File(f.filePath!!).exists())
        assertTrue(ledgerSet.isEmpty())
    }

    @Test fun `the orphan sweep removes only unreferenced, settled files in the app's own download folders`() = runBlocking {
        val owned = download(2, File(appRoot, "Movies/Owned.mp4"))
        val queued = download(2, File(appRoot, "Movies/Queued.mp4"), status = DownloadStatus.QUEUED)
        val orphan = File(appRoot, "Series/Gone/Season 1/E1.mkv").apply { parentFile.mkdirs(); writeText("x"); setLastModified(0) }
        val fresh = File(appRoot, "Movies/JustWritten.mp4").apply { writeText("x"); setLastModified(now - 60_000) }
        val outside = File(appRoot, "Backups/backup.json").apply { parentFile.mkdirs(); writeText("{}"); setLastModified(0) }
        val atRoot = File(appRoot, "notes.txt").apply { writeText("x"); setLastModified(0) }
        assertEquals(1, cleanup.sweepOrphans())
        assertFalse(orphan.exists())
        assertFalse("its empty folders too", File(appRoot, "Series/Gone").exists())
        assertTrue(File(appRoot, "Series").exists())
        assertTrue(File(owned.filePath!!).exists()); assertTrue(File(queued.filePath!!).exists())
        assertTrue("recent: may still be in flight", fresh.exists())
        assertTrue("not a download folder", outside.exists()); assertTrue(atRoot.exists())
        assertEquals("idempotent", 0, cleanup.sweepOrphans())
    }

    @Test fun `no app folder - nothing happens`() = runBlocking {
        val c = DownloadFileCleanup(dao, transfers, ledger, { null }, { now })
        assertEquals(0, c.sweepOrphans())
    }

    @Test fun `deleting one profile's download keeps a file another profile still uses`() {
        val path = File(appRoot, "Movies/Shared.mp4").absolutePath
        assertTrue(DownloadFileCleanup.isShared(listOf(path, path), path))
        assertFalse(DownloadFileCleanup.isShared(listOf(path), path))
        assertFalse(DownloadFileCleanup.isShared(listOf(path, File(appRoot, "Movies/Other.mp4").absolutePath), path))
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `profile deletion and single deletes are wired to the shared-file rule`() {
        val vm = source("features/profiles/ProfilesViewModel.kt")
        val del = vm.substringAfter("    fun delete(profile: ProfileEntity) {")
        assertTrue(del.indexOf("downloadCleanup.beforeProfileDeleted(profile.id)") in 0 until del.indexOf("profileDao.delete(profile)"))
        assertTrue(del.contains("downloadCleanup.afterProfileDeleted(stopped)"))
        assertTrue(source("core/download/DownloadManager.kt").contains("if (!DownloadFileCleanup.isShared(downloadDao.ownedFilePaths(), path))"))
    }
}
