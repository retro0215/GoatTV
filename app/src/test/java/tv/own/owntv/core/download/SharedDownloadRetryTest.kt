package tv.own.owntv.core.download

import android.content.Context
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * STORAGE-009: two profiles that download the same title share one file. Retrying (or newly downloading) it for one
 * profile deleted or rewrote the completed file the other profile owns and may be watching. Temporary synthetic
 * files; the download table is an in-memory list, the network a client that must never be called.
 */
class SharedDownloadRetryTest {

    @get:Rule val tmp = TemporaryFolder()

    private val rows = mutableListOf<DownloadEntity>()
    private val dao = mockk<DownloadDao>(relaxed = true)
    private val client = mockk<OkHttpClient>() // strict: any request fails the test
    private lateinit var file: File
    private val content = "complete synthetic movie bytes"

    @Before fun setUp() {
        file = File(tmp.newFolder("OwnTV", "Movies"), "Shared.mp4").apply { writeText(content) }
        coEvery { dao.getById(any()) } answers { rows.firstOrNull { it.id == firstArg() } }
        coEvery { dao.othersAtPath(any(), any()) } answers { rows.filter { it.filePath == firstArg<String>() && it.id != secondArg<Long>() } }
        coEvery { dao.pending() } answers { rows.filter { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING } }
        coEvery { dao.upsert(any()) } answers { val e = firstArg<DownloadEntity>(); rows.replaceAll { if (it.id == e.id) e else it }; e.id }
        coEvery { dao.updateProgress(any(), any(), any(), any(), any()) } answers {
            val id = firstArg<Long>()
            rows.replaceAll { if (it.id == id) it.copy(status = secondArg(), downloadedBytes = thirdArg(), totalBytes = arg(3)) else it }
        }
        mockkObject(DownloadWorker.Companion)
        every { DownloadWorker.kick(any()) } just runs
    }

    @After fun tearDown() = unmockkObject(DownloadWorker.Companion)

    private fun row(id: Long, profile: Long, status: DownloadStatus, path: File = file) = DownloadEntity(
        id = id, profileId = profile, mediaType = MediaType.MOVIE, itemId = 10, title = "Shared", streamUrl = "http://x.invalid/s",
        filePath = path.absolutePath, status = status, downloadedBytes = path.length(), totalBytes = path.length(),
    ).also { rows += it }

    private fun engine() = DownloadEngine(dao, client, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

    @Test fun `a second profile's download of a completed shared file adopts it - no request, file untouched`() = runBlocking {
        row(1, profile = 1, status = DownloadStatus.COMPLETED)
        row(2, profile = 2, status = DownloadStatus.QUEUED)
        engine().drainQueue { }
        assertEquals(DownloadStatus.COMPLETED, rows.single { it.id == 2L }.status)
        assertEquals(file.length(), rows.single { it.id == 2L }.downloadedBytes)
        assertEquals(content, file.readText())
        verify(exactly = 0) { client.newCall(any()) }
    }

    @Test fun `retrying one profile's download never deletes the file another profile completed`() {
        row(1, profile = 1, status = DownloadStatus.COMPLETED)
        val failed = row(2, profile = 2, status = DownloadStatus.FAILED)
        val engine = mockk<DownloadEngine>(relaxed = true)
        val manager = DownloadManager(mockk<Context>(relaxed = true), dao, mockk(relaxed = true), engine)
        manager.retry(failed)
        manager.awaitBackgroundWork()
        coVerify(timeout = 5_000) { dao.updateProgress(2, DownloadStatus.COMPLETED, file.length(), file.length(), any()) }
        coVerify(timeout = 5_000) { engine.release(2) }
        verify(exactly = 2) { DownloadWorker.kick(any()) } // at startup, and by the retry
        assertEquals(content, file.readText())
        assertEquals(DownloadStatus.COMPLETED, rows.single { it.id == 1L }.status)
    }

    @Test fun `retrying a download shared with another unfinished one resumes instead of wiping both`() {
        file.writeText("partial")
        row(1, profile = 1, status = DownloadStatus.PAUSED)
        val failed = row(2, profile = 2, status = DownloadStatus.FAILED)
        val engine = mockk<DownloadEngine>(relaxed = true)
        val manager = DownloadManager(mockk<Context>(relaxed = true), dao, mockk(relaxed = true), engine)
        manager.retry(failed)
        manager.awaitBackgroundWork()
        coVerify(timeout = 5_000) { dao.updateProgress(2, DownloadStatus.QUEUED, "partial".length.toLong(), any(), any()) }
        verify(exactly = 2) { DownloadWorker.kick(any()) } // at startup, and by the retry
        assertEquals("partial", file.readText())
    }

    @Test fun `an unshared retry still starts fresh (unchanged behaviour)`() {
        val own = File(file.parentFile, "Own.mp4").apply { writeText("corrupt") }
        val failed = row(3, profile = 1, status = DownloadStatus.FAILED, path = own)
        val engine = mockk<DownloadEngine>(relaxed = true)
        val manager = DownloadManager(mockk<Context>(relaxed = true), dao, mockk(relaxed = true), engine)
        manager.retry(failed)
        manager.awaitBackgroundWork()
        coVerify(timeout = 5_000) { dao.updateProgress(3, DownloadStatus.QUEUED, 0, any(), any()) }
        verify(exactly = 2) { DownloadWorker.kick(any()) } // at startup, and by the retry
        assertEquals(false, own.exists())
    }

    @Test fun `the sibling rule - completed and present only`() {
        val done = row(1, 1, DownloadStatus.COMPLETED)
        assertNotNull(DownloadFileCleanup.completedSibling(listOf(done), file))
        assertNull(DownloadFileCleanup.completedSibling(listOf(done.copy(status = DownloadStatus.RUNNING)), file))
        assertNull("file gone: download it again", DownloadFileCleanup.completedSibling(listOf(done), File(file.parentFile, "missing.mp4")))
        assertNull(DownloadFileCleanup.completedSibling(emptyList(), file))
    }
}

/**
 * Waits until everything this manager has started has finished. A retry ends by kicking the worker, after the status a
 * test checks, so a test could end first: the kick then ran after the test had removed its [DownloadWorker] mock, and
 * its error was reported against whichever coroutine test ran next. Waiting for "a kick" is not enough: the manager
 * also kicks the worker when it is created, so that wait ended before the retry's own kick.
 */
internal fun DownloadManager.awaitBackgroundWork() {
    val scope = DownloadManager::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(this) as CoroutineScope
    runBlocking { withTimeout(5_000) { scope.coroutineContext.job.children.toList().joinAll() } }
}
