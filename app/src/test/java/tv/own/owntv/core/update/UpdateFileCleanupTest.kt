package tv.own.owntv.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * STORAGE-006: update APKs in the app's own update folder, with temporary synthetic files. The version an APK
 * carries comes from a stand-in for the package manager's archive parser (synthetic "APKs" are text files).
 */
class UpdateFileCleanupTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var dir: File
    private val installed = "4.6.2"
    /** file name -> versionName inside it; absent = does not parse as a package. */
    private val versions = HashMap<String, String>()
    private val archive: (File) -> String? = { versions[it.name] }

    @Before fun setUp() {
        filesDir = tmp.newFolder("files")
        dir = File(filesDir, UpdateFileCleanup.DIR).apply { mkdirs() }
    }

    private fun apk(name: String, version: String?) = File(dir, name).apply {
        writeText("synthetic apk bytes")
        if (version != null) versions[name] = version
    }

    @Test fun `the APK of the version now installed is deleted`() {
        val f = apk(UpdateFileCleanup.APK, "4.6.2")
        assertEquals(1, UpdateFileCleanup.sweep(dir, busy = false, currentVersion = installed, archiveVersion = archive))
        assertFalse(f.exists())
    }

    @Test fun `an older APK (superseded by a later install) is deleted`() {
        val f = apk(UpdateFileCleanup.APK, "4.5.9")
        UpdateFileCleanup.sweep(dir, false, installed, archive)
        assertFalse(f.exists())
    }

    @Test fun `a pending update the customer has not installed yet is kept`() {
        val f = apk(UpdateFileCleanup.APK, "4.7.0")
        assertEquals(0, UpdateFileCleanup.sweep(dir, false, installed, archive))
        assertTrue(f.exists())
        assertEquals(UpdateFileCleanup.Verdict.KEEP_PENDING, UpdateFileCleanup.verdict(f, installed, archive))
    }

    @Test fun `an interrupted download is deleted - a partial file, and a truncated APK from older versions`() {
        val part = apk(UpdateFileCleanup.APK + UpdateFileCleanup.PART_SUFFIX, null)
        val truncated = apk(UpdateFileCleanup.APK, null) // written in place by versions before this fix
        assertEquals(2, UpdateFileCleanup.sweep(dir, false, installed, archive))
        assertFalse(part.exists()); assertFalse(truncated.exists())
    }

    @Test fun `nothing is touched while a download runs`() {
        val part = apk(UpdateFileCleanup.APK + UpdateFileCleanup.PART_SUFFIX, null)
        val done = apk(UpdateFileCleanup.APK, "4.6.2")
        assertEquals(0, UpdateFileCleanup.sweep(dir, busy = true, currentVersion = installed, archiveVersion = archive))
        assertTrue(part.exists()); assertTrue(done.exists())
    }

    @Test fun `only the update folder, only its own file names - never anything else`() {
        val other = File(dir, "notes.txt").apply { writeText("x") }
        val sub = File(dir, "nested").apply { mkdirs() }
        val nestedApk = File(sub, "update.apk").apply { writeText("x") }
        val outside = File(filesDir, "update.apk").apply { writeText("x") }
        versions["update.apk"] = "4.6.2"
        UpdateFileCleanup.sweep(dir, false, installed, archive)
        assertTrue(other.exists()); assertTrue(sub.exists()); assertTrue(nestedApk.exists()); assertTrue(outside.exists())
        assertEquals("idempotent and missing folder safe", 0, UpdateFileCleanup.sweep(File(filesDir, "absent"), false, installed, archive))
    }

    @Test fun `a parser failure counts as unreadable, never as pending`() {
        val f = apk(UpdateFileCleanup.APK, null)
        assertEquals(UpdateFileCleanup.Verdict.DELETE_UNREADABLE, UpdateFileCleanup.verdict(f, installed) { error("parser crashed") })
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `downloads go to a part file renamed only when complete, failures leave none, cleanup runs at start and daily`() {
        val um = source("core/update/UpdateManager.kt")
        val dl = um.substringAfter("fun downloadAndInstall()").substringBefore("private val fileLock")
        // UPD-001 moved the transfer into UpdateDownloader; it still writes only the .part file.
        assertTrue(dl.contains("UpdateDownloader(") && dl.contains("info, part,")); assertFalse(dl.contains("out.outputStream()"))
        val downloader = source("core/update/UpdateVerification.kt")
        assertTrue(downloader.contains("part.outputStream()")); assertFalse(downloader.contains("out.outputStream()"))
        assertTrue(dl.indexOf("part.renameTo(out)") in 0 until dl.indexOf("installVerified(out"))
        assertTrue(dl.substringAfter(".onFailure").contains("part.delete()"))
        assertTrue(um.contains("synchronized(fileLock) { downloading = true }"))
        assertTrue(source("OwnTVApp.kt").contains("UpdateManager>().cleanUpDownloadedUpdates()"))
        assertTrue(source("di/DataModule.kt").contains("updateFiles = { get<UpdateManager>().cleanUpDownloadedUpdates() }"))
    }
}
