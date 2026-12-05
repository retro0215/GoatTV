package tv.own.owntv.core.weather

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import tv.own.owntv.core.network.ConnectivityObserver
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/**
 * Phase 7 — fetches current weather via Open-Meteo (free, no API key) after resolving the device's
 * approximate location from a free IP geolocation service. Results are cached in-memory for 30 minutes
 * so we don't hammer the free APIs on every recomposition.
 */
class WeatherRepository(
    private val http: OkHttpClient,
    private val connectivity: ConnectivityObserver,
    /** BUG-039: the clock, so freshness is testable. */
    private val now: () -> Long = System::currentTimeMillis,
) {
    // BUG-039: read and written from several coroutines (the shell's periodic refresh, settings changes).
    @Volatile private var cached: WeatherInfo? = null
    @Volatile private var cacheTime: Long = 0L
    // The manual location the cache was built with. If the user changes the override, the cache must
    // be rebuilt even inside the 30-min window, otherwise the chip would keep showing the old city.
    @Volatile private var cachedLocation: String = ""
    /** BUG-039: one fetch at a time; a second caller waits and then reads the fresh cache (no duplicate request). */
    private val fetchLock = kotlinx.coroutines.sync.Mutex()

    companion object {
        const val CACHE_MS = 30 * 60 * 1000L // 30 min
        /**
         * BUG-039: the oldest reading shown when a refresh fails (offline, rate limit, server error). Past this the chip
         * hides instead of showing hours-old weather as current.
         */
        const val MAX_STALE_MS = 3 * 60 * 60 * 1000L
    }

    /** The cached reading for [location], if it is not older than [maxAgeMs]. */
    private fun cachedFor(location: String, atMs: Long, maxAgeMs: Long): WeatherInfo? =
        cached?.takeIf { cachedLocation == location && (atMs - cacheTime) < maxAgeMs }

    /**
     * Returns cached weather if fresh, otherwise fetches. null = offline / unavailable.
     *
     * @param manualLocation blank = auto-detect from public IP; otherwise a city name or "lat,lon" pair.
     *   Used to fix the chip showing the VPN server's city instead of the user's.
     */
    suspend fun get(manualLocation: String = ""): WeatherInfo? {
        cachedFor(manualLocation, now(), CACHE_MS)?.let { return it }
        return fetchLock.withLock {
            // Another caller may have refreshed while this one waited.
            val at = now()
            cachedFor(manualLocation, at, CACHE_MS)?.let { return@withLock it }
            // Offline or failed: the last reading, but never one older than MAX_STALE_MS (BUG-039).
            if (!connectivity.isOnlineNow()) return@withLock cachedFor(manualLocation, at, MAX_STALE_MS)
            withContext(Dispatchers.IO) {
                runCatching { fetchFresh(manualLocation) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .onSuccess { cached = it; cacheTime = at; cachedLocation = manualLocation }
                    .getOrNull() ?: cachedFor(manualLocation, at, MAX_STALE_MS)
            }
        }
    }

    /** BUG-039: the body of a successful response; a rate limit or server error is a failure, not a JSON parse of an error page. */
    private fun bodyOf(request: Request): String = http.newCall(request).execute().use { response ->
        if (!response.isSuccessful) error("HTTP ${response.code}")
        response.body.string()
    }

    private fun fetchFresh(manualLocation: String): WeatherInfo {
        val (lat, lon, city) = resolveLocation(manualLocation)

        // Fetch current weather from Open-Meteo
        val weatherUrl = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,weather_code,is_day" +
            "&timezone=auto"
        val weatherReq = Request.Builder().url(weatherUrl).build()
        val weatherJson = bodyOf(weatherReq)
        val w = JSONObject(weatherJson).getJSONObject("current")
        val temp = w.getDouble("temperature_2m").toFloat()
        val code = w.getInt("weather_code")
        val isDay = w.optInt("is_day", 1) == 1

        return WeatherInfo(temperatureC = temp, city = city, weatherCode = code, isDay = isDay)
    }

    /**
     * Manual override wins; falls back to IP geolocation. Returns (lat, lon, cityName).
     * - blank → free IP geolocation API (the legacy path)
     * - "lat,lon" → parsed directly
     * - anything else → geocoded via Open-Meteo's free geocoding API (one extra HTTP call)
     */
    private fun resolveLocation(manual: String): Triple<Double, Double, String> {
        val m = manual.trim()
        if (m.isEmpty()) {
            val locReq = Request.Builder()
                .url("https://ipapi.co/json/")
                .header("User-Agent", "OwnTV/1.0")
                .build()
            val locJson = bodyOf(locReq)
            val loc = JSONObject(locJson)
            return Triple(
                loc.getDouble("latitude"),
                loc.getDouble("longitude"),
                loc.optString("city", loc.optString("region", "")),
            )
        }
        // "lat,lon" — parse directly.
        val parts = m.split(",").mapNotNull { it.trim().toDoubleOrNull() }
        if (parts.size == 2) return Triple(parts[0], parts[1], m)
        // Else geocode a city name via Open-Meteo's free geocoding API.
        val name = java.net.URLEncoder.encode(m, "UTF-8")
        val url = "https://geocoding-api.open-meteo.com/v1/search?name=$name&count=1&language=en&format=json"
        val req = Request.Builder().url(url).build()
        val json = bodyOf(req)
        val hit = JSONObject(json).optJSONArray("results")?.optJSONObject(0) ?: return error("geo no match")
        return Triple(hit.getDouble("latitude"), hit.getDouble("longitude"), hit.optString("name", m))
    }

    private fun error(msg: String): Nothing = throw IllegalStateException("Weather fetch failed: $msg")
}
