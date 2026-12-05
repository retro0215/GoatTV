package tv.own.owntv.core.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 10E review of NET-001: Android losing its own internet validation (a VPN, a custom DNS or proxy, a blocked
 * check endpoint, a provider on the local network) still shows the offline banner, but never stops a playback start,
 * a reconnect or an import from being tried: the request's own outcome decides. No network, no internet capability
 * or a captive portal still stop them. Pure rule plus the call sites.
 */
class NetworkAttemptGateTest {

    private val r = InternetReachability()

    @Test fun `validated then lost - banner says offline, attempts still go ahead`() {
        assertTrue(r.isOnline(7, hasInternet = true, validated = true, captivePortal = false))
        assertFalse("the banner rule (Phase 10D) is unchanged", r.isOnline(7, hasInternet = true, validated = false, captivePortal = false))
        assertTrue(r.canAttempt(7, hasInternet = true, captivePortal = false))
    }

    @Test fun `genuine outages still stop attempts - no network, no internet, a sign-in page`() {
        assertFalse(r.canAttempt(null, hasInternet = true, captivePortal = false))
        assertFalse(r.canAttempt(7, hasInternet = false, captivePortal = false))
        assertFalse(r.canAttempt(7, hasInternet = true, captivePortal = true))
    }

    private fun src(path: String) =
        (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path")).readText()

    @Test fun `every gate that skipped a real attempt asks canAttemptNow, not the validation-based isOnlineNow`() {
        val player = src("player/OwnTVPlayer.kt")
        assertFalse("mpv stall wait, failed start and mid-play death", player.contains("connectivity.isOnlineNow()"))
        assertTrue(Regex("""connectivity\.canAttemptNow\(\)""").findAll(player).count() >= 3)
        for (vm in listOf("features/settings/SettingsViewModel.kt", "features/setup/SetupViewModel.kt")) {
            val s = src(vm)
            assertFalse(vm, Regex("""requiresNetwork && !connectivity\.isOnlineNow\(\)""").containsMatchIn(s))
            assertTrue(vm, s.contains("requiresNetwork && !connectivity.canAttemptNow()"))
        }
        assertTrue(src("features/settings/SettingsViewModel.kt").contains("if (!connectivity.canAttemptNow()) { // NET-001 review: try unless there is no usable network"))
        assertTrue("Live TV still resumes when the internet comes back", src("player/LivePreviewEngine.kt").contains("connectivity.isOnline\n            .onEach { online -> if (online) onNetworkRestored() }"))
    }
}
