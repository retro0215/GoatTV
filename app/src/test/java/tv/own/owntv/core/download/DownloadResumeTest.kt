package tv.own.owntv.core.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Phase 6 / DL2: the resume offset and the paused byte count must come from the file on disk, never
 * from the in-memory progress counter, so that a pause-resume cycle reassembles the file exactly.
 */
class DownloadResumeTest {

    /**
     * AND-REL-001: every test gets its own new, empty directory, deleted afterwards. The fixed shared
     * `java.io.tmpdir/owntv-dl-test` let parallel brand test JVMs (and runs in two worktrees at once) append to the
     * same `movie.mp4` (4000 + 2500 = 6500 bytes).
     */
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `resume offset is the file length, not the recorded counter`() {
        val file = tempFile(ByteArray(1_500))
        assertEquals(1_500L, DownloadResume.resumeOffset(file))
    }

    @Test
    fun `resume offset of a file that does not exist is zero`() {
        val file = File(tempDir(), "absent.mp4")
        assertEquals(0L, DownloadResume.resumeOffset(file))
    }

    @Test
    fun `paused bytes ignore a stale in-memory counter`() {
        // The writer had appended 1500 bytes when the counter last flushed at 1000.
        val file = tempFile(ByteArray(1_500))
        assertEquals(1_500L, DownloadResume.bytesOnDisk(file, recorded = 1_000))
    }

    @Test
    fun `paused bytes fall back to the counter when the file is gone`() {
        val file = File(tempDir(), "unmounted.mp4")
        assertEquals(1_000L, DownloadResume.bytesOnDisk(file, recorded = 1_000))
        assertEquals(0L, DownloadResume.bytesOnDisk(null, recorded = -5))
    }

    /**
     * A pause-resume cycle over a 4000-byte resource: the second request asks for `bytes=1500-`, the
     * server replies 206 with the remaining 2500, and the reassembled file is exactly Content-Length
     * of the whole resource — no truncation, no duplicated prefix.
     */
    @Test
    fun `pause then resume reassembles a file of exactly the full content length`() {
        val fullLength = 4_000L
        val body = ByteArray(fullLength.toInt()) { (it % 251).toByte() }

        // First attempt: fresh start, interrupted after 1500 bytes (this test's own, empty directory).
        val file = File(tempDir(), "movie.mp4")
        assertEquals(0L, DownloadResume.resumeOffset(file))
        file.writeBytes(body.copyOfRange(0, 1_500))
        val pausedAt = DownloadResume.bytesOnDisk(file, recorded = 900) // counter deliberately stale

        // Second attempt: Range starts where the file really ends.
        assertEquals(1_500L, pausedAt)
        val offset = DownloadResume.resumeOffset(file)
        assertEquals(pausedAt, offset)
        val remainder = body.copyOfRange(offset.toInt(), body.size)
        assertEquals(
            fullLength,
            DownloadResume.expectedTotal(append = true, existing = offset, bodyLength = remainder.size.toLong()),
        )
        file.appendBytes(remainder)

        assertEquals(fullLength, file.length())
        assertEquals(body.toList(), file.readBytes().toList())
    }

    /**
     * AND-REL-001: many runs at once in the same `java.io.tmpdir` (what two brands' test JVMs, or two worktrees, share)
     * each reassemble their own file. With one fixed shared directory they appended to each other's `movie.mp4`.
     */
    @Test
    fun `concurrent runs in the same temp root never share a file`() {
        val runs = 16
        val pool = Executors.newFixedThreadPool(runs)
        val start = CyclicBarrier(runs)
        val roots = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        try {
            val results = (1..runs).map {
                pool.submit<Unit> {
                    val run = DownloadResumeTest()
                    run.temp.create()
                    try {
                        roots += run.temp.root.canonicalPath
                        start.await(10, TimeUnit.SECONDS)
                        repeat(20) {
                            File(run.tempDir(), "movie.mp4").delete()
                            run.`pause then resume reassembles a file of exactly the full content length`()
                        }
                    } finally {
                        run.temp.delete()
                    }
                }
            }
            results.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals("every run had its own directory", runs, roots.size)
        assertTrue("and every one is gone afterwards", roots.none { File(it).exists() })
    }

    @Test
    fun `a server that ignores Range restarts the total from zero`() {
        assertEquals(4_000L, DownloadResume.expectedTotal(append = false, existing = 1_500, bodyLength = 4_000))
        // An unknown body length (-1) must not make the total negative.
        assertEquals(1_500L, DownloadResume.expectedTotal(append = true, existing = 1_500, bodyLength = -1))
    }

    internal fun tempDir(): File = temp.root

    private fun tempFile(bytes: ByteArray): File =
        File.createTempFile("download", ".part", tempDir()).apply { writeBytes(bytes) }
}
