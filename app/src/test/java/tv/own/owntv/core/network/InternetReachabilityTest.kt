package tv.own.owntv.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * NET-001 (Phase 10D): "the network claims internet" is no longer "online" once the internet was confirmed and has
 * gone; captive portals are offline; a network that never validates (TV firmwares, a blocked check endpoint, a LAN
 * provider, a network still validating) keeps working. And DEP-001: the Ktor engine matches the core supabase-kt uses.
 */
class InternetReachabilityTest {

    private val wifi = 100L
    private val ethernet = 200L

    @Test fun `router up, internet down - offline once validation is lost (the original stayed online)`() {
        val r = InternetReachability()
        assertTrue(r.isOnline(wifi, hasInternet = true, validated = true, captivePortal = false))
        assertFalse("INTERNET alone, after VALIDATED went away", r.isOnline(wifi, hasInternet = true, validated = false, captivePortal = false))
        assertTrue("back online when it validates again: Live TV resumes", r.isOnline(wifi, hasInternet = true, validated = true, captivePortal = false))
    }

    @Test fun `a network that never validates keeps a working provider online`() {
        val r = InternetReachability()
        repeat(10) { assertTrue(r.isOnline(ethernet, hasInternet = true, validated = false, captivePortal = false)) }
    }

    @Test fun `captive portals and networks without internet are offline`() {
        val r = InternetReachability()
        assertFalse(r.isOnline(wifi, hasInternet = true, validated = false, captivePortal = true))
        assertFalse(r.isOnline(wifi, hasInternet = true, validated = true, captivePortal = true))
        assertFalse(r.isOnline(wifi, hasInternet = false, validated = false, captivePortal = false))
        assertFalse("no default network", r.isOnline(null, hasInternet = true, validated = true, captivePortal = false))
    }

    @Test fun `Wi-Fi to Ethernet - each network is judged on its own history, a lost network is forgotten`() {
        val r = InternetReachability()
        r.isOnline(wifi, true, true, false)
        assertTrue("a newly joined Ethernet still validating is not reported offline", r.isOnline(ethernet, true, false, false))
        assertFalse(r.isOnline(wifi, true, false, false))
        r.forget(wifi)
        assertTrue("the same id later is a new network", r.isOnline(wifi, true, false, false))
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `wiring - the observer reads VALIDATED and CAPTIVE_PORTAL and follows the default network only`() {
        val o = source("core/network/ConnectivityObserver.kt")
        assertTrue(o.contains("NetworkCapabilities.NET_CAPABILITY_VALIDATED"))
        assertTrue(o.contains("NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL"))
        assertTrue(o.contains("registerDefaultNetworkCallback(callback)"))
        assertFalse("no longer every network", o.contains("registerNetworkCallback(request, callback)"))
        assertFalse("onAvailable no longer means online", o.contains("override fun onAvailable(network: Network) { trySend(true) }"))
        assertFalse("no probes of our own", Regex("""\b(Socket|URL|HttpURLConnection|newCall)\(""").containsMatchIn(o))
    }

    // ---- DEP-001 ----

    private fun catalog(): String =
        (File("../gradle/libs.versions.toml").takeIf(File::exists) ?: File("gradle/libs.versions.toml")).readText()

    private fun version(key: String): String =
        Regex("""(?m)^$key\s*=\s*"([^"]+)"""").find(catalog())?.groupValues?.get(1) ?: error("no $key")

    /** The Ktor core each supabase-kt release depends on (from its published POM). Extend when Supabase moves. */
    private val ktorForSupabase = mapOf("3.8.0" to "3.5.1")

    @Test fun `DEP-001 - the Ktor OkHttp engine matches the Ktor core supabase-kt brings`() {
        val supabase = version("supabase")
        val expected = ktorForSupabase[supabase] ?: error("supabase $supabase: add its Ktor version here and align ktor with it")
        assertEquals(expected, version("ktor"))
        assertTrue(catalog().contains("""ktor-client-okhttp = { group = "io.ktor", name = "ktor-client-okhttp", version.ref = "ktor" }"""))
    }
}
