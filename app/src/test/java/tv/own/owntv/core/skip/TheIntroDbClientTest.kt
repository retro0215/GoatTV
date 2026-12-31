package tv.own.owntv.core.skip

import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** P2-A: what leaves the device, and how each answer of TheIntroDB is read. No network: a synthetic interceptor. */
class TheIntroDbClientTest {

    private val seen = ArrayList<Request>()
    private var serve: () -> Response.Builder = { error("no response set") }
    private val client = TheIntroDbClient(
        OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            seen += chain.request()
            serve().request(chain.request()).protocol(Protocol.HTTP_1_1).message("synthetic").build()
        }).build(),
    )

    private fun json(code: Int, body: String) = Response.Builder().code(code).body(body.toResponseBody("application/json".toMediaType()))

    @Test fun `an episode lookup sends only the TMDB id, season, episode and the file's length`() = runTest {
        serve = { json(200, """{"tvdb_id":121361,"type":"tv","season":1,"episode":2,"intro":[{"start_ms":1000,"end_ms":60000}]}""") }
        val lookup = client.media(1399, 1, 2, 3_696_273, nowMs = 0)
        assertEquals(
            TheIntroDbClient.Lookup.Found(SkipAnswer(listOf(RawSkipSegment(SkipKind.INTRO, 1000, 60_000)), "tv", 1, 2, null)),
            lookup,
        )
        val url = seen.single().url
        assertEquals("api.theintrodb.org", url.host)
        assertEquals("https", url.scheme)
        assertEquals("/v4/media", url.encodedPath)
        assertEquals(setOf("tmdb_id", "season", "episode", "duration_ms", "details"), url.queryParameterNames)
        assertEquals("true", url.queryParameter("details"))
        assertEquals("1399", url.queryParameter("tmdb_id"))
        assertEquals("2", url.queryParameter("episode"))
        assertEquals("3696273", url.queryParameter("duration_ms"))
        // No key, no account and nothing about the viewer or the provider.
        assertNull(seen.single().header("Authorization"))
        assertNull(seen.single().header("Cookie"))
        assertEquals("GoatTV", seen.single().header("User-Agent"))
    }

    @Test fun `a film lookup has no season or episode, and an unknown length is not sent`() = runTest {
        serve = { json(200, """{"type":"movie","credits":[{"start_ms":8177000,"end_ms":null}]}""") }
        assertTrue(client.media(550, null, null, null, nowMs = 0) is TheIntroDbClient.Lookup.Found)
        assertEquals(setOf("tmdb_id", "details"), seen.single().url.queryParameterNames)
    }

    @Test fun `answers without times, unlisted titles, limits and errors`() = runTest {
        serve = { json(200, """{"tvdb_id":1,"intro":[],"recap":[]}""") }
        assertEquals(TheIntroDbClient.Lookup.NotFound, client.media(1, null, null, null, nowMs = 0))
        serve = { json(404, """{"code":"media_not_found"}""") }
        assertEquals(TheIntroDbClient.Lookup.Unlisted, client.media(1, null, null, null, nowMs = 0))
        serve = { json(404, """{"code":"segment_not_found"}""") }
        assertEquals(TheIntroDbClient.Lookup.NotFound, client.media(1, null, null, null, nowMs = 0))
        serve = { json(500, "oops") }
        assertEquals(TheIntroDbClient.Lookup.Failed, client.media(1, null, null, null, nowMs = 0))
        serve = { throw IOException("unreachable") }
        assertEquals(TheIntroDbClient.Lookup.Failed, client.media(1, null, null, null, nowMs = 0))
    }

    @Test fun `an answer for another title is ignored - a show for a film, or another season or episode`() = runTest {
        serve = { json(200, """{"type":"tv","season":1,"episode":1,"intro":[{"start_ms":1000,"end_ms":60000}]}""") }
        assertEquals(TheIntroDbClient.Lookup.NotFound, client.media(550, null, null, null, nowMs = 0))
        assertEquals(TheIntroDbClient.Lookup.NotFound, client.media(1399, 1, 2, null, nowMs = 0))
        assertEquals(TheIntroDbClient.Lookup.NotFound, client.media(1399, 2, 1, null, nowMs = 0))
        serve = { json(200, """{"type":"movie","intro":[{"start_ms":1000,"end_ms":60000}]}""") }
        assertEquals(TheIntroDbClient.Lookup.NotFound, client.media(1399, 1, 1, null, nowMs = 0))
        // A busy proxy or captive portal answering 200 with a page.
        serve = { json(200, "<html>sign in</html>") }
        assertEquals(TheIntroDbClient.Lookup.NotFound, client.media(550, null, null, null, nowMs = 0))
    }

    @Test fun `a 429 waits for the longest window named, and at least a minute`() = runTest {
        serve = { json(429, "{}").header("X-RateLimit-Reset", "5").header("X-UsageLimit-Reset", "3600") }
        assertEquals(TheIntroDbClient.Lookup.Limited(1_000 + 3_600_000), client.media(1, null, null, null, nowMs = 1_000))
        serve = { json(429, "{}") }
        val limited = client.media(1, null, null, null, nowMs = 1_000)
        assertTrue(limited is TheIntroDbClient.Lookup.Limited)
        assertEquals(1_000 + TheIntroDbClient.MIN_BACKOFF_MS, (limited as TheIntroDbClient.Lookup.Limited).untilMs)
    }
}
