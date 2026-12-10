package tv.own.owntv.player

import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 4.6.5 libmpv 1.1.0 upgrade: CA bundle for mpv's TLS verification, Fix A wiring, Fix C classification. */
class LibmpvUpgradeTest {

    private fun file(rel: String): File =
        listOf(File(rel), File("app/$rel")).first { it.exists() }

    private fun source(rel: String) = file("src/main/java/tv/own/owntv/$rel").readText()

    private fun bundledRoots(): List<X509Certificate> = file("src/main/res/raw/isrg_extra_roots.pem").inputStream().use {
        CertificateFactory.getInstance("X.509").generateCertificates(it).map { c -> c as X509Certificate }
    }

    // ---------- CA bundle ----------

    @Test
    fun `the bundled Let's Encrypt roots all pass the Mbed TLS filter`() {
        val roots = bundledRoots()
        assertEquals(4, roots.size)
        val sel = MpvCaFilter.select(roots)
        assertEquals(emptyList<String>(), sel.skipped)
        assertEquals(4, sel.accepted.size)
    }

    @Test
    fun `duplicates are written once`() {
        val roots = bundledRoots()
        val sel = MpvCaFilter.select(roots + roots)
        assertEquals(4, sel.accepted.size)
        assertEquals(4, sel.duplicates)
    }

    @Test
    fun `the PEM round-trips to the same certificates`() {
        val roots = bundledRoots()
        val pem = MpvCaFilter.toPem(roots)
        val back = CertificateFactory.getInstance("X.509").generateCertificates(pem.byteInputStream()).map { it as X509Certificate }
        assertEquals(roots.map { it.encoded.toList() }, back.map { it.encoded.toList() })
        assertTrue(pem.lines().filter { it.isNotEmpty() && !it.startsWith("-----") }.all { it.length <= 64 })
    }

    @Test
    fun `base64 matches the JDK encoder for every padding length`() {
        val rnd = java.util.Random(46_5)
        for (n in 0..70) {
            val data = ByteArray(n).also(rnd::nextBytes)
            assertEquals(java.util.Base64.getEncoder().encodeToString(data), MpvCaFilter.base64(data))
        }
    }

    private fun fakeCert(keyAlg: String = "RSA", sigOid: String = "1.2.840.113549.1.1.11", critical: Set<String> = setOf("2.5.29.19")): X509Certificate {
        val key = mockk<PublicKey> { every { algorithm } returns keyAlg }
        return mockk {
            every { publicKey } returns key
            every { sigAlgOID } returns sigOid
            every { criticalExtensionOIDs } returns critical
        }
    }

    @Test
    fun `certificates Mbed TLS cannot parse are left out, so one bad root cannot break every HTTPS open`() {
        assertNull(MpvCaFilter.reasonToSkip(fakeCert()))
        assertNull(MpvCaFilter.reasonToSkip(fakeCert(keyAlg = "EC", sigOid = "1.2.840.10045.4.3.3")))
        assertNull(MpvCaFilter.reasonToSkip(fakeCert(critical = setOf("2.5.29.19", "2.5.29.15"))))
        assertEquals("key:EdDSA", MpvCaFilter.reasonToSkip(fakeCert(keyAlg = "EdDSA")))
        assertEquals("sig:1.3.101.112", MpvCaFilter.reasonToSkip(fakeCert(sigOid = "1.3.101.112")))
        assertEquals("critical:2.5.29.30", MpvCaFilter.reasonToSkip(fakeCert(critical = setOf("2.5.29.19", "2.5.29.30"))))
    }

    @Test
    fun `mpv keeps TLS verification on with the app's CA file and curl off`() {
        val init = source("player/OwnTVPlayer.kt").substringAfter("private fun ensureInit() {").substringBefore("            init()\n")
        assertTrue(init.contains("setOptionString(\"tls-verify\", \"yes\")"))
        assertTrue(init.contains("caBundle.path()?.let { setOptionString(\"tls-ca-file\", it) }"))
        assertTrue(init.contains("setOptionString(\"curl-enabled\", \"no\")"))
        assertFalse("verification is never switched off", source("player/OwnTVPlayer.kt").contains("\"tls-verify\", \"no\""))
    }

    // ---------- END_FILE delivery (libmpv 1.1.0) ----------

    @Test
    fun `END_FILE from eventEndFile runs the existing END_FILE handling`() {
        val p = source("player/OwnTVPlayer.kt")
        val body = p.substringAfter("override fun eventEndFile(reason: Int, error: Int) {").substringBefore("\n    }\n")
        assertTrue(body.contains("event(MPVLib.MpvEvent.MPV_EVENT_END_FILE)"))
    }

    // ---------- Fix A ----------

    @Test
    fun `Live counts only a picture or real playback as opened on mpv`() {
        val vm = source("features/live/LiveViewModel.kt")
        val watch = vm.substringAfter("private fun watchMpvOutcome(channel: ChannelEntity) {").substringBefore("private fun isStillOnMpv")
        assertTrue(watch.contains("combine(player.videoRes, player.mediaStarted, player.error)"))
        assertTrue(watch.contains("res != null || started -> true to null"))
        assertFalse("the spinner being clear is not evidence", watch.contains("!buf"))
    }

    @Test
    fun `mediaStarted is set only by real playback and reset per load`() {
        val p = source("player/OwnTVPlayer.kt")
        assertTrue(p.contains("MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> if (fileLoaded) _mediaStarted.value = true"))
        val timePos = p.substringAfter("\"time-pos\" -> {").substringBefore("\"duration\"")
        assertTrue(timePos.contains("_mediaStarted.value = true"))
        val load = p.substringAfter("private fun loadUrl(").substringBefore("expectingPlayback = true")
        assertTrue(load.contains("_mediaStarted.value = false"))
        assertEquals(3, Regex("_mediaStarted\\.value = ").findAll(p).count())
    }

    // ---------- Fix C ----------

    private fun kind(lines: List<String>, start: Boolean = true, loaded: Boolean = false, started: Boolean = false) =
        MpvFailureDiagnosis.classify(start, loaded, started, lines)

    @Test
    fun `failures are told apart by what mpv logged and how far the load got`() {
        assertEquals(MpvFailureKind.TLS_HANDSHAKE, kind(listOf("ffmpeg: tls: mbedtls_ssl_handshake returned -0x7280")))
        assertEquals(MpvFailureKind.TLS_HANDSHAKE, kind(listOf("ffmpeg: tls: TLS handshake was aborted by peer.")))
        assertEquals(MpvFailureKind.TLS_CERTIFICATE, kind(listOf("ffmpeg: tls: mbedtls_ssl_get_verify_result reported problems 0x8", "ffmpeg: tls: The certificate is not correctly signed by the trusted CA.")))
        assertEquals(MpvFailureKind.TLS_CERTIFICATE, kind(listOf("ffmpeg: tls: Certificate verification failed.")))
        assertEquals(MpvFailureKind.TLS_CA_BUNDLE, kind(listOf("ffmpeg: tls: mbedtls_x509_crt_parse_file for CA cert returned 1")))
        assertEquals(MpvFailureKind.HTTP_STATUS, kind(listOf("ffmpeg: http: HTTP error 403 Forbidden")))
        assertEquals(MpvFailureKind.HTTP_STATUS, kind(listOf("ffmpeg: https://••• Server returned 404 Not Found")))
        assertEquals(MpvFailureKind.NETWORK, kind(listOf("ffmpeg: tcp: Failed to resolve hostname •••: No address")))
        assertEquals(MpvFailureKind.NETWORK, kind(listOf("ffmpeg: tcp: Connection to tcp://•••:443 failed: Connection refused")))
        assertEquals(MpvFailureKind.PLAYER_INIT, kind(emptyList(), start = false))
        assertEquals(MpvFailureKind.NO_RESPONSE, kind(emptyList()))
        assertEquals(MpvFailureKind.NO_MEDIA, kind(emptyList(), loaded = true))
    }

    @Test
    fun `the diagnosis line carries codes only`() {
        assertEquals("kind=TLS_HANDSHAKE end_reason=4 end_error=-13", MpvFailureDiagnosis.describe(MpvFailureKind.TLS_HANDSHAKE, 4, -13))
        assertEquals("kind=NO_RESPONSE", MpvFailureDiagnosis.describe(MpvFailureKind.NO_RESPONSE, null, null))
    }

    @Test
    fun `Mbed TLS certificate failures are shown as an SSL problem`() {
        assertEquals(PlayerFailureReason.SSL, PlayerErrors.classify("ffmpeg: tls: Certificate verification failed."))
        assertEquals(PlayerFailureReason.SSL, PlayerErrors.classify("ffmpeg: tls: mbedtls_ssl_get_verify_result reported problems 0x8"))
        assertEquals(PlayerFailureReason.SSL, PlayerErrors.classify("ffmpeg: tls: The certificate is not correctly signed by the trusted CA."))
        assertEquals(PlayerFailureReason.SSL, PlayerErrors.classify("SSL certificate verify failed"))
    }
}
