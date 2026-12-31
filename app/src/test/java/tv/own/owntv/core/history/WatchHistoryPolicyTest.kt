package tv.own.owntv.core.history

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** WP-D (from OwnTV Core 437df4b8): the per-profile "Save watch history" switch. */
class WatchHistoryPolicyTest {
    @After fun reset() { WatchHistoryPolicy.historyOff = emptySet() }

    private val root = File("src/main/java").takeIf(File::exists) ?: File("app/src/main/java")

    @Test fun `on by default, off only for the profiles listed`() {
        assertTrue(WatchHistoryPolicy.records(1))
        WatchHistoryPolicy.historyOff = setOf(2)
        assertTrue(WatchHistoryPolicy.records(1))
        assertFalse(WatchHistoryPolicy.records(2))
    }

    @Test fun `every History writer goes through the one checked record`() {
        val src = root.resolve("tv/own/owntv/core/database/dao/HistoryDao.kt").readText()
        val record = src.substringAfter("suspend fun record(entry: WatchHistoryEntity)").substringBefore("if (touch(")
        assertTrue(record.contains("WatchHistoryPolicy.records(entry.profileId)"))
    }

    @Test fun `the edit applies the switch inside the same single-use authorization`() {
        val vm = root.resolve("tv/own/owntv/features/profiles/ProfilesViewModel.kt").readText()
        val edit = vm.substringAfter("fun edit(profile: ProfileEntity").substringBefore("\n    fun ")
        assertTrue(edit.contains("authorized(profile, ProfileManagementGuard.Operation.EDIT)"))
        assertTrue(edit.indexOf("setHistoryEnabled") > edit.indexOf("authorized("))
    }
}
