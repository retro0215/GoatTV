package tv.own.owntv.core.diagnostics

import java.io.IOException
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.player.LiveDiagnosticsLog
import tv.own.owntv.player.loadErrorLine

/**
 * 4.6.6 (device finding, 16 Dec 2026): after a provider redirect, `load_error ... uri=` carried a CDN address whose
 * session token is an opaque path segment, and no rule matched it. Every value here is synthetic: generated from a
 * fixed seed, on `.invalid` hosts.
 */
class SensitiveTextCdnTokenTest {
    private val mask = SensitiveText.MASK
    private val urlSafe = ('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_')

    private fun token(length: Int, seed: Int, alphabet: List<Char> = urlSafe): String {
        val r = Random(seed)
        return String(CharArray(length) { alphabet[r.nextInt(alphabet.size)] })
    }

    // The redirected CDN shape: 13-char host, two 4-char segments, a 650-char url-safe token, a 39-char id.
    private val host = "edge7.invalid"
    private val sessionToken = token(650, 1)
    private val timestampId = "1765860000-" + token(28, 2, ('a'..'z') + ('0'..'9'))
    private val cdnUrl = "https://$host/ab12/cd34/$sessionToken/$timestampId"

    private fun assertNoRun(text: String, secret: String) {
        // No 12-character piece of the secret survives anywhere.
        for (i in 0..secret.length - 12 step 6) {
            val piece = secret.substring(i, i + 12)
            assertFalse("leaked '$piece' in: $text", text.contains(piece))
        }
    }

    @Test fun `the exact redirected CDN shape is masked and the host and short segments stay`() {
        assertEquals(39, timestampId.length)
        val out = SensitiveText.redact(cdnUrl)
        assertNoRun(out, sessionToken)
        assertNoRun(out, timestampId.substringAfter('-'))
        assertEquals("https://$host/ab12/cd34/$mask/$mask", out)
    }

    @Test fun `the load_error line keeps its diagnostics and loses the token`() {
        val line = loadErrorLine(403, "InvalidResponseCodeException", 1, false, cdnUrl)
        assertNoRun(line, sessionToken)
        assertTrue(line, line.startsWith("load_error status=403 type=InvalidResponseCodeException dataType=1 canceled=false uri=https://$host/"))
        LiveDiagnosticsLog.event(line)
        assertNoRun(LiveDiagnosticsLog.snapshot(), sessionToken)
        // The ring's backstop alone (a caller that forgot to redact) is enough too.
        LiveDiagnosticsLog.event("load_error status=403 uri=$cdnUrl")
        assertNoRun(LiveDiagnosticsLog.snapshot(), sessionToken)
    }

    @Test fun `token variants are masked in every encoding`() {
        val standardB64 = token(120, 3, urlSafe.dropLast(2) + listOf('+', '/')) + "=="
        val hex = token(64, 4, ('0'..'9') + ('a'..'f'))
        val percent = token(40, 5).chunked(2).joinToString("%2F")
        for ((url, secret) in listOf(
            "https://$host/hls/$sessionToken/index.m3u8" to sessionToken,
            "https://$host/$hex/chunk_001.ts" to hex,
            "https://$host/live/x/$percent/1.ts" to percent,
            "https://$host/s/${standardB64.replace("/", "%2F")}/master.m3u8" to standardB64.replace("/", "%2F"),
            "https://$host/play?anyname=${token(80, 6)}&id=7" to token(80, 6),
            "https://$host/play#${token(60, 7)}" to token(60, 7),
            "https://$host/v/Qa7${token(15, 8)}/seg.ts" to "Qa7" + token(15, 8), // short, but mixed-case random
        )) {
            val out = SensitiveText.redact(url)
            assertFalse("leaked in: $out", out.contains(secret))
            assertTrue(out, out.startsWith("https://$host/"))
        }
        // The extension survives a masked file name.
        assertEquals("https://$host/hls/$mask/$mask.m3u8", SensitiveText.redact("https://$host/hls/${token(30, 9)}/${token(30, 10)}.m3u8"))
        // A long opaque run outside any URL is masked too.
        assertFalse(SensitiveText.redact("path segment ${token(48, 11)} rejected").contains(token(48, 11)))
    }

    @Test fun `signed URL styles are masked`() {
        val sig = token(40, 12)
        val urls = listOf(
            "https://$host/v.m3u8?Policy=$sig&Signature=$sig&Key-Pair-Id=APKA0SYNTH0000000000",
            "https://$host/v.m3u8?Expires=1765860000&Signature=$sig&Key-Pair-Id=APKA0SYNTH0000000000",
            "https://$host/v.m3u8?hdnts=exp=1765860000~acl=/*~hmac=$sig",
            "https://$host/v.m3u8?hdnea=st=1765850000~exp=1765860000~acl=/*~hmac=$sig",
            "https://$host/v.m3u8?__token__=exp=1765860000~hmac=$sig",
            "https://$host/v.m3u8?token=a1b2&st=1765850000&e=1765860000",
            "https://$host/v.m3u8?exp=1765860000&hmac=c0ffee12",
            "https://$host/v.m3u8?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=SYNTHKEY0001%2F20261216%2Fus-east-1%2Fs3" +
                "&X-Amz-Date=20261216T000000Z&X-Amz-Expires=300&X-Amz-SignedHeaders=host&X-Amz-Signature=$sig",
            "https://$host/live/_definst_/ch1/playlist.m3u8?wowzatokenstarttime=1765850000&wowzatokenendtime=1765860000" +
                "&wowzatokenhash=$sig",
            "https://$host/ch1/index.m3u8?token=$sig",
            "https://$host/ch1/mpegts?wmsAuthSign=$sig",
            "https://$host/ch1/index.m3u8?md5=Ab1Cd2&expires=1765860000",
        )
        for (u in urls) {
            val out = SensitiveText.redact(u)
            assertFalse("leaked in: $out", out.contains(sig))
            for (short in listOf("1765860000", "1765850000", "a1b2", "c0ffee12", "SYNTHKEY0001", "APKA0SYNTH", "Ab1Cd2")) {
                assertFalse("leaked '$short' in: $out", out.contains(short))
            }
            assertTrue(out, out.startsWith("https://$host/"))
        }
    }

    @Test fun `useful short parts are kept`() {
        for (keep in listOf(
            "http://panel.invalid:8080/hls/108050.ts",
            "https://$host/ab12/cd34/index.m3u8",
            "https://$host/ch1/chunk-00012345.ts?bitrate=5000",
            "http://panel.invalid/timeshift/$mask/$mask/30/2026-11-05:18-00/32609.ts",
            "ffmpeg: http: HTTP error 403 Forbidden",
            "load_error status=403 type=InvalidResponseCodeException dataType=1 canceled=false",
            "playback stats: container-fps=59.940060 frame-drops=0 cache=9.568000s",
            "at androidx.media3.exoplayer.upstream.Loader\$LoadTask.run(Loader.java:421)",
        )) assertEquals(keep, SensitiveText.redact(keep))
    }

    @Test fun `exception messages and stack traces carrying a CDN URL are redacted`() {
        val status = HttpClient.HttpStatusException(403, "HTTP 403 for $cdnUrl")
        val okhttp = IOException("unexpected end of stream on $cdnUrl", IOException("Response code: 403 $cdnUrl?token=$sessionToken"))
        for (t in listOf(status, okhttp)) {
            for (out in listOf(SensitiveText.stackTrace(t), SensitiveText.describe(t), SafeLog.withTrace("open failed", t))) {
                assertNoRun(out, sessionToken)
                assertTrue(out, out.contains(host))
            }
        }
        assertTrue(SensitiveText.describe(status).contains("HttpStatusException: HTTP 403 for https://$host/ab12/cd34/$mask/$mask"))
    }

    @Test fun `a media3 DataSpec string is redacted`() {
        val spec = "DataSpec[GET $cdnUrl, 0, -1, null, 0, 0]"
        val out = SensitiveText.redact(spec)
        assertNoRun(out, sessionToken)
        assertEquals("DataSpec[GET https://$host/ab12/cd34/$mask/$mask, 0, -1, null, 0, 0]", out)
    }
}
