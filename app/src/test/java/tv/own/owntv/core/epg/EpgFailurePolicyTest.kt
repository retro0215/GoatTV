package tv.own.owntv.core.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.features.settings.data.EpgAutoRefresh
import java.io.File

/**
 * NET-002 (Phase 10D): a refused guide login is not retried as a network error every hour forever; temporary trouble
 * still recovers, with a growing, persisted back-off and Retry-After honoured; a new address or login, a success or a
 * manual refresh lifts the hold; listings are never deleted for a failure.
 */
class EpgFailurePolicyTest {

    private val hour = 60L * 60 * 1000
    private fun status(code: Int, retryAfterMs: Long? = null) = HttpClient.HttpStatusException(code, "HTTP $code for http://guide.example.invalid/xmltv.php?username=***", retryAfterMs)

    @Test fun `401 and 403 are refusals, other 4xx permanent, 408 429 5xx and network failures temporary`() {
        assertEquals(EpgFailurePolicy.Kind.REFUSED, EpgFailurePolicy.kind(status(401), transient = false))
        assertEquals(EpgFailurePolicy.Kind.REFUSED, EpgFailurePolicy.kind(status(403), transient = true))
        assertEquals(EpgFailurePolicy.Kind.PERMANENT, EpgFailurePolicy.kind(status(404), transient = false))
        assertEquals(EpgFailurePolicy.Kind.PERMANENT, EpgFailurePolicy.kind(status(410), transient = true))
        for (code in listOf(408, 429, 500, 503)) assertEquals("$code", EpgFailurePolicy.Kind.TEMPORARY, EpgFailurePolicy.kind(status(code), false))
        assertEquals(EpgFailurePolicy.Kind.TEMPORARY, EpgFailurePolicy.kind(java.net.SocketTimeoutException("timeout"), false))
        assertEquals("a malformed feed stays terminal", EpgFailurePolicy.Kind.PERMANENT, EpgFailurePolicy.kind(IllegalStateException("bad xml"), false))
    }

    @Test fun `a refused login gets no quick retries - the original retried it as network trouble`() {
        assertFalse(EpgFailurePolicy.workRetry(EpgFailurePolicy.Kind.REFUSED, runAttemptCount = 0))
        assertFalse(EpgFailurePolicy.workRetry(EpgFailurePolicy.Kind.PERMANENT, runAttemptCount = 0))
        assertTrue("temporary trouble keeps WorkManager's retries", EpgFailurePolicy.workRetry(EpgFailurePolicy.Kind.TEMPORARY, 0))
        assertFalse(EpgFailurePolicy.workRetry(EpgFailurePolicy.Kind.TEMPORARY, EpgAutoRefreshPolicy.MAX_RETRY_ATTEMPTS))
    }

    @Test fun `back-off - a refusal waits a day, temporary trouble 1 h doubling to 24 h, Retry-After honoured within the cap`() {
        val now = 1_000_000L
        assertEquals(now + 24 * hour, EpgFailurePolicy.nextAttemptAt(EpgFailurePolicy.Kind.REFUSED, 1, now, null))
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 24L, 24L), (1..7).map { (EpgFailurePolicy.nextAttemptAt(EpgFailurePolicy.Kind.TEMPORARY, it, now, null) - now) / hour })
        assertEquals(now + 3 * hour, EpgFailurePolicy.nextAttemptAt(EpgFailurePolicy.Kind.TEMPORARY, 1, now, retryAfterMs = 3 * hour))
        assertEquals(now + 24 * hour, EpgFailurePolicy.nextAttemptAt(EpgFailurePolicy.Kind.TEMPORARY, 1, now, retryAfterMs = 100 * hour))
    }

    @Test fun `about one request a day for an expired account instead of about 96`() {
        var at = 0L
        var requests = 0
        var failures = 0
        val end = 24 * hour
        while (at < end) {
            requests++; failures++
            at = EpgFailurePolicy.nextAttemptAt(EpgFailurePolicy.Kind.REFUSED, failures, at, null)
        }
        assertEquals(1, requests)
    }

    @Test fun `the hourly check skips a source on hold and takes it again when the hold ends`() {
        val now = 30 * hour // a never-synced HOURS_24 source is due once 24 h have passed
        val spacing = EpgAutoRefreshPolicy.AttemptSpacing(spacingMs = 0)
        val held = EpgAutoRefreshPolicy.SourceState(id = -1, lastSyncAt = null, nextAttemptAt = now + hour)
        val free = EpgAutoRefreshPolicy.SourceState(id = -2, lastSyncAt = null, nextAttemptAt = null)
        val stored = mapOf(-1L to EpgAutoRefresh.HOURS_24, -2L to EpgAutoRefresh.HOURS_24)
        assertEquals(listOf(-2L), EpgAutoRefreshPolicy.dueSources(listOf(held, free), stored, now, false, spacing, 0))
        assertEquals(listOf(-1L, -2L), EpgAutoRefreshPolicy.dueSources(listOf(held, free), stored, now + hour, false, spacing, 1))
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `wiring - the worker classifies and stores the back-off, a new login or a success lifts it, listings stay`() {
        val worker = source("core/sync/work/EpgSyncWorker.kt")
        assertTrue(worker.contains("EpgFailurePolicy.kind(e, transient = isTransientSyncError(e.message, online))"))
        assertTrue(worker.contains("if (tv.own.owntv.core.epg.EpgFailurePolicy.workRetry(kind, runAttemptCount))"))
        assertFalse("the old rule retried every IOException, HTTP statuses included", worker.contains("shouldRetry(e is java.io.IOException"))
        assertFalse(Regex("""epgDao\.(delete|clear)""").containsMatchIn(worker.substringAfter("} catch (e: Exception) {")))
        val store = source("core/epg/EpgSourceStore.kt")
        assertTrue(store.contains("if (old.id != source.id) old else applyUpdate(old, source)"))
        assertTrue(store.contains("if (old.url != edited.url || old.userAgent != edited.userAgent) edited.copy(failCount = 0, nextAttemptAt = null) else edited"))
        assertTrue(store.contains("it.copy(lastSyncAt = at, lastError = error, failCount = 0, nextAttemptAt = null)"))
        assertTrue(source("core/sync/work/EpgAutoRefreshWorker.kt").contains("SourceState(it.id, it.lastSyncAt, it.nextAttemptAt)"))
        assertTrue("Retry-After is read", source("core/network/HttpClient.kt").contains("""retryAfterMs(response.header("Retry-After"))"""))
    }
}
