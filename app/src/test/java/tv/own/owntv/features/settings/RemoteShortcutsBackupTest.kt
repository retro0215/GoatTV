package tv.own.owntv.features.settings

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P2-D: remote shortcuts travel with a settings backup, and a restore goes through RemoteShortcuts.decode (which
 * drops conflicts, reserved buttons and unknown actions: RemoteShortcutsTest). Checked on the source because the
 * settings store is one file per test process and, on Windows, cannot be rewritten in one run.
 */
class RemoteShortcutsBackupTest {
    private val repo = File("src/main/java/tv/own/owntv/features/settings/data/SettingsRepository.kt").readText().replace("\r\n", "\n")

    @Test fun `the shortcuts key is in the backed-up string sets`() {
        val list = Regex("""private val backupStringSetKeys = listOf\((.*?)\n    \)""", RegexOption.DOT_MATCHES_ALL).find(repo)
        assertTrue("backupStringSetKeys found", list != null)
        assertTrue(Regex("""\bKeys\.REMOTE_SHORTCUTS\b""").containsMatchIn(list!!.groupValues[1]))
    }

    @Test fun `stored and restored values are read only through decode, and restoring defaults removes them`() {
        assertTrue(repo.contains("RemoteShortcuts.decode(it[Keys.REMOTE_SHORTCUTS])"))
        assertTrue(Regex("""fun resetRemoteShortcuts\(\)[^\n]*\n?[^\n]*remove\(Keys\.REMOTE_SHORTCUTS\)""").containsMatchIn(repo))
    }
}
