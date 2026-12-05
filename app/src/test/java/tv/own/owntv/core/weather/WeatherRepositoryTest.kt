package tv.own.owntv.core.weather

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.network.ConnectivityObserver
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * BUG-039 (Phase 10D): the weather chip refreshes on a 30-minute schedule while visible, treats a rate limit or
 * server error as a failure (not as data), falls back to the last reading only while it is recent, and never sends
 * two requests at once. Synthetic responses from an interceptor; nothing leaves the test. A manual "lat,lon"
 * location is used, so the only request is the forecast (no IP lookup).
 */
class WeatherRepositoryTest {

    private val requests = AtomicInteger(0)
    private var status = 200
    private var temp = 21.5
    /** A failing response whose body still looks like weather (a proxy's cached page, an error with a stale body). */
    private var weatherBodyOnError = false
    private var clock = 1_000_000L
    private val connectivity = mockk<ConnectivityObserver> { every { isOnlineNow() } returns true }

    private val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        requests.incrementAndGet()
        Thread.sleep(50) // long enough for a second caller to arrive while this one is in flight
        val body = if (status == 200 || weatherBodyOnError) """{"current":{"temperature_2m":$temp,"weather_code":1,"is_day":1}}""" else """{"error":true,"reason":"rate limit"}"""
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("synthetic")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }).build()

    private val repo = WeatherRepository(http, connectivity) { clock }
    private val here = "51.50,-0.12"

    private fun get() = runBlocking { repo.get(here) }

    @Test fun `inside 30 minutes the cached reading is served, after that it refreshes`() {
        assertEquals(21.5f, get()?.temperatureC)
        clock += WeatherRepository.CACHE_MS - 1
        temp = 9.0
        assertEquals(21.5f, get()?.temperatureC)
        assertEquals(1, requests.get())
        clock += 1
        assertEquals(9.0f, get()?.temperatureC)
        assertEquals(2, requests.get())
    }

    @Test fun `a rate limit is a failure - the last recent reading stays, an old one is not shown`() {
        get()
        status = 429
        clock += WeatherRepository.CACHE_MS
        assertEquals("recent: kept", 21.5f, get()?.temperatureC)
        clock += WeatherRepository.MAX_STALE_MS
        assertNull("hours old: hidden rather than shown as current", get())
    }

    @Test fun `an error status is never read as weather, even when its body parses`() {
        get()
        status = 503; weatherBodyOnError = true; temp = 99.0
        clock += WeatherRepository.CACHE_MS
        assertEquals("the last good reading, not the error page's", 21.5f, get()?.temperatureC)
    }

    @Test fun `offline - the last recent reading, never one older than the stale limit`() {
        get()
        every { connectivity.isOnlineNow() } returns false
        clock += WeatherRepository.CACHE_MS
        assertEquals(21.5f, get()?.temperatureC)
        clock += WeatherRepository.MAX_STALE_MS
        assertNull(get())
    }

    @Test fun `two callers at once send one request`() = runBlocking {
        val results = listOf(async(Dispatchers.IO) { repo.get(here) }, async(Dispatchers.IO) { repo.get(here) }).awaitAll()
        assertEquals(1, requests.get())
        assertTrue(results.all { it?.temperatureC == 21.5f })
    }

    @Test fun `a new location is fetched at once, even inside the window`() {
        get()
        runBlocking { repo.get("48.85,2.35") }
        assertEquals(2, requests.get())
    }

    @Test fun `wiring - the chip refreshes every 30 minutes only while it is collected, and logs no location`() {
        val shell = (File("src/main/java/tv/own/owntv/features/shell/ShellViewModel.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/shell/ShellViewModel.kt")).readText()
        val weather = shell.substringAfter("val weather: StateFlow<WeatherInfo?> =").substringBefore("val weatherFahrenheit")
        assertTrue(weather.contains("kotlinx.coroutines.delay(tv.own.owntv.core.weather.WeatherRepository.CACHE_MS)"))
        assertTrue("stops with the screen (standby, Home)", weather.contains("SharingStarted.WhileSubscribed(5_000)"))
        val repoSrc = (File("src/main/java/tv/own/owntv/core/weather/WeatherRepository.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/core/weather/WeatherRepository.kt")).readText()
        assertTrue(!Regex("""Log\.\w\(""").containsMatchIn(repoSrc))
    }
}
