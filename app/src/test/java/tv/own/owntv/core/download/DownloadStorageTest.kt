package tv.own.owntv.core.download

import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import org.junit.After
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
import tv.own.owntv.core.model.MediaType as ContentType
import java.io.File
import java.io.IOException

/**
 * BUG-044: downloads check the free space of the volume they are written to (with a reserve), stop cleanly on a full
 * disk without retrying, keep the partial file for Retry (which then resumes), and never mark a body that ended
 * before its declared length as complete. BEHAVIOURAL: the real DownloadEngine with a fake volume, synthetic HTTP
 * answers and a temporary folder (the computer's disk is never filled), plus the pure guard.
 */
class DownloadStorageTest {

    @get:Rule val tmp = TemporaryFolder()

    private val mb = 1024L * 1024
    private val rows = mutableListOf<DownloadEntity>()
    private val dao = mockk<DownloadDao>(relaxed = true)
    private lateinit var file: File

    /** Fake volume: [usable] can change while a transfer runs; [volume] = 0 means "cannot report". */
    private var usable = 10_000 * mb
    private var volume = 32_000 * mb
    private var usableAfterReads: (() -> Long)? = null
    private val space = object : DownloadSpace {
        override fun usableBytes(dir: File) = usableAfterReads?.invoke() ?: usable
        override fun totalBytes(dir: File) = volume
    }

    private var requests = 0
    private var serve: (Long) -> Response.Builder = { _ -> error("no response set") }
    private val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        requests++
        val range = chain.request().header("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toLongOrNull() ?: 0L
        serve(range).request(chain.request()).protocol(Protocol.HTTP_1_1).message("synthetic").build()
    }).build()

    private fun body(bytes: Int, declared: Long = bytes.toLong(), failWith: IOException? = null): ResponseBody = object : ResponseBody() {
        override fun contentType(): MediaType = "video/mp4".toMediaType()
        override fun contentLength(): Long = declared
        override fun source(): BufferedSource {
            if (failWith != null) {
                val buf = Buffer().write(ByteArray(bytes / 2))
                return object : okio.ForwardingSource(buf) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val n = super.read(sink, byteCount)
                        if (n == -1L) throw failWith
                        return n
                    }
                }.buffer()
            }
            return Buffer().write(ByteArray(bytes) { 7 })
        }
    }

    @Before fun setUp() {
        file = File(tmp.newFolder("OwnTV", "Movies"), "Film.mp4")
        coEvery { dao.getById(any()) } answers { rows.firstOrNull { it.id == firstArg() } }
        coEvery { dao.othersAtPath(any(), any()) } returns emptyList()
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

    private fun queue(id: Long = 1) = DownloadEntity(
        id = id, profileId = 1, mediaType = ContentType.MOVIE, itemId = 10, title = "Film", streamUrl = "http://dl.example.invalid/film.mp4",
        filePath = file.absolutePath, status = DownloadStatus.QUEUED,
    ).also { rows += it }

    private val failures = DownloadFailureReasons()
    private fun engine() = DownloadEngine(dao, client, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), space, failures)

    private fun status() = rows.single().status

    // ---- the guard ----

    @Test fun `guard - remainder plus reserve must fit, unknown size needs the reserve, an unreadable volume is unknown`() {
        val r = DownloadSpaceGuard.RESERVE_BYTES
        assertEquals(DownloadSpaceGuard.Verdict.OK, DownloadSpaceGuard.check(r + 100, 10_000, remainingBytes = 100))
        assertEquals(DownloadSpaceGuard.Verdict.INSUFFICIENT, DownloadSpaceGuard.check(r + 99, 10_000, remainingBytes = 100))
        assertEquals(DownloadSpaceGuard.Verdict.OK, DownloadSpaceGuard.check(r, 10_000, remainingBytes = null))
        assertEquals(DownloadSpaceGuard.Verdict.INSUFFICIENT, DownloadSpaceGuard.check(r - 1, 10_000, remainingBytes = null))
        assertEquals("no figure, no guess", DownloadSpaceGuard.Verdict.UNKNOWN, DownloadSpaceGuard.check(0, 0, remainingBytes = 100))
        assertTrue(DownloadSpaceGuard.isDiskFull(IOException("write failed: ENOSPC (No space left on device)")))
        assertFalse(DownloadSpaceGuard.isDiskFull(IOException("unexpected end of stream")))
    }

    // ---- the engine ----

    @Test fun `a film bigger than the free space minus the reserve is refused - nothing written, storage reason, no retries`() = runTest {
        queue()
        usable = DownloadSpaceGuard.RESERVE_BYTES + 1_000
        serve = { Response.Builder().code(200).body(body(4_000)) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.FAILED, status())
        assertTrue(failures.isStorage(1))
        assertFalse("nothing was written into a full volume", file.exists() && file.length() > 0)
        assertEquals("not retried like a network error", 1, requests)
    }

    @Test fun `with only the reserve left, an unknown-size download never even asks the server`() = runTest {
        queue()
        usable = DownloadSpaceGuard.RESERVE_BYTES - 1
        serve = { Response.Builder().code(200).body(body(4_000, declared = -1)) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.FAILED, status())
        assertEquals(0, requests)
        assertTrue(failures.isStorage(1))
    }

    @Test fun `a resume only needs room for the remainder`() = runTest {
        queue()
        file.writeBytes(ByteArray(3_000))
        usable = DownloadSpaceGuard.RESERVE_BYTES + 1_500 // too little for the whole 4,000, enough for the last 1,000
        serve = { from -> Response.Builder().code(206).body(body((4_000 - from).toInt())) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.COMPLETED, status())
        assertEquals(4_000L, file.length())
    }

    @Test fun `the disk filling up mid-transfer stops it with the partial file kept`() = runTest {
        queue()
        var calls = 0
        usableAfterReads = { if (++calls <= 2) 10_000 * mb else DownloadSpaceGuard.RESERVE_BYTES / 2 } // before + at the start; then full
        serve = { Response.Builder().code(200).body(body((20 * mb).toInt())) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.FAILED, status())
        assertTrue(failures.isStorage(1))
        assertTrue("partial bytes kept for Retry", file.length() >= DownloadSpaceGuard.CHECK_EVERY_BYTES)
        assertEquals(1, requests)
    }

    @Test fun `a disk-full write error is not retried like a network error`() = runTest {
        queue()
        serve = { Response.Builder().code(200).body(body(8_000, failWith = IOException("write failed: ENOSPC (No space left on device)"))) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.FAILED, status())
        assertTrue(failures.isStorage(1))
        assertEquals(1, requests)
    }

    @Test fun `a body that ends before its declared length is not complete - resumed, and failed if it never arrives`() = runTest {
        queue()
        serve = { _ -> Response.Builder().code(200).body(body(500, declared = 1_000)) }
        engine().drainQueue { }
        assertEquals("was shown as complete before", DownloadStatus.FAILED, status())
        assertFalse(failures.isStorage(1))
        assertEquals(3, requests)
    }

    @Test fun `an unknown-size download with room completes, and a volume that cannot report never blocks`() = runTest {
        queue()
        volume = 0
        usable = 0
        serve = { Response.Builder().code(200).body(body(5_000, declared = -1)) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.COMPLETED, status())
        assertEquals(5_000L, file.length())
    }

    @Test fun `queued downloads are checked one at a time, each against the space left when its turn comes`() = runTest {
        val second = File(file.parentFile, "Second.mp4")
        queue(1)
        DownloadEntity(id = 2, profileId = 1, mediaType = ContentType.MOVIE, itemId = 11, title = "Second", streamUrl = "http://dl.example.invalid/2.mp4",
            filePath = second.absolutePath, status = DownloadStatus.QUEUED).also { rows += it }
        var free = DownloadSpaceGuard.RESERVE_BYTES + 6_000
        usableAfterReads = { free - file.length() - second.length() }
        serve = { Response.Builder().code(200).body(body(4_000)) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.COMPLETED, rows.first { it.id == 1L }.status)
        assertEquals("the second no longer fits after the first", DownloadStatus.FAILED, rows.first { it.id == 2L }.status)
        assertTrue(failures.isStorage(2))
    }

    // ---- Phase 10J review ----

    @Test fun `a film another profile already finished is adopted even when the drive is full - no false storage refusal`() = runTest {
        file.writeBytes(ByteArray(4_000))
        val sibling = DownloadEntity(
            id = 9, profileId = 2, mediaType = ContentType.MOVIE, itemId = 10, title = "Film", streamUrl = "http://dl.example.invalid/film.mp4",
            filePath = file.absolutePath, status = DownloadStatus.COMPLETED, downloadedBytes = 4_000, totalBytes = 4_000,
        )
        coEvery { dao.othersAtPath(any(), any()) } returns listOf(sibling)
        queue()
        usable = 0
        failures.markStorage(1)
        engine().drainQueue { }
        assertEquals(DownloadStatus.COMPLETED, status())
        assertEquals(0, requests)
        assertFalse(failures.isStorage(1))
        assertEquals(4_000L, file.length())
    }

    @Test fun `a 206 answer from another offset is never appended - the partial file is left exactly as it was`() = runTest {
        queue()
        val partial = ByteArray(3_000) { 1 }
        file.writeBytes(partial)
        serve = { _ -> Response.Builder().code(206).header("Content-Range", "bytes 0-3999/4000").body(body(4_000)) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.FAILED, status())
        assertTrue(file.readBytes().contentEquals(partial))
        assertFalse(failures.isStorage(1))
    }

    @Test fun `a 206 answer from the right offset is appended`() = runTest {
        queue()
        file.writeBytes(ByteArray(3_000) { 1 })
        serve = { from -> Response.Builder().code(206).header("Content-Range", "bytes $from-3999/4000").body(body((4_000 - from).toInt())) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.COMPLETED, status())
        assertEquals(4_000L, file.length())
        assertEquals(1, requests)
    }

    @Test fun `a server that ignores Range restarts only if the whole film fits - otherwise the partial is kept`() = runTest {
        queue()
        val partial = ByteArray(3_000) { 1 }
        file.writeBytes(partial)
        usable = DownloadSpaceGuard.RESERVE_BYTES + 2_000 // room for the remaining 1,000, not for all 4,000 again
        serve = { _ -> Response.Builder().code(200).body(body(4_000)) }
        engine().drainQueue { }
        assertEquals(DownloadStatus.FAILED, status())
        assertTrue(failures.isStorage(1))
        assertTrue("not truncated", file.readBytes().contentEquals(partial))
    }

    @Test fun `Content-Range parsing`() {
        assertEquals(3_000L, DownloadResume.rangeStart("bytes 3000-3999/4000"))
        assertEquals(0L, DownloadResume.rangeStart("bytes 0-99/*"))
        assertEquals(null, DownloadResume.rangeStart(null))
        assertEquals(null, DownloadResume.rangeStart("bytes */4000"))
        assertEquals(null, DownloadResume.rangeStart("items 1-2/3"))
    }

    @Test fun `wiring - the Downloads screen says not enough storage for those downloads (source check)`() {
        val screen = (File("src/main/java/tv/own/owntv/features/downloads/DownloadsScreen.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/downloads/DownloadsScreen.kt")).readText()
        assertTrue(screen.contains("noStorage = d.id in storageFailures,"))
        assertTrue(screen.contains("if (noStorage) R.string.content_downloads_no_storage_message else R.string.content_downloads_failure_message"))
    }

    @Test fun `Retry after a storage failure resumes the partial file instead of deleting it`() = kotlinx.coroutines.runBlocking {
        val d = queue()
        file.writeBytes(ByteArray(2_000))
        failures.markStorage(1)
        rows.replaceAll { it.copy(status = DownloadStatus.FAILED) }
        val engine = mockk<DownloadEngine>(relaxed = true)
        every { engine.failures } returns failures
        val manager = DownloadManager(mockk(relaxed = true), dao, mockk(relaxed = true), engine)
        manager.retry(d.copy(status = DownloadStatus.FAILED))
        kotlinx.coroutines.withTimeout(5_000) { while (status() != DownloadStatus.QUEUED) kotlinx.coroutines.delay(10) }
        // Until the manager has finished, its last step (the kick) could still run after tearDown has removed the mock.
        manager.awaitBackgroundWork()
        io.mockk.verify(exactly = 2) { DownloadWorker.kick(any()) } // at startup, and by the retry
        assertEquals(2_000L, file.length())
        assertEquals(2_000L, rows.single().downloadedBytes)
        assertFalse("the reason is cleared once retried", failures.isStorage(1))
    }
}
