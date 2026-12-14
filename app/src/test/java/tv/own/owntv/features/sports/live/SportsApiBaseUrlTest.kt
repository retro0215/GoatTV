package tv.own.owntv.features.sports.live

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.BuildConfig

/** Every non-Test build talks to the production Sports backend; only GoatTV Test may be pointed at a local one. */
class SportsApiBaseUrlTest {
    @Test fun `debug and release builds use the production Sports backend`() {
        assertEquals(SportsApiClient.BASE_URL, BuildConfig.SPORTS_API_BASE_URL)
    }
}
