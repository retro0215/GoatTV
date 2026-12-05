package tv.own.owntv.core.epg

import tv.own.owntv.core.network.HttpClient

/**
 * NET-002 (Phase 10D): what a failed guide download means for the next automatic attempt.
 *
 * Before, every HTTP status counted as a network error (`HttpStatusException` is an `IOException`), so a refused
 * login (401/403) or a gone feed (404) was retried by WorkManager and then again on every hourly check, forever —
 * about 96 credentialed requests per device per day for an expired account, a classic trigger for a provider IP
 * ban. Retry-After was ignored, and the spacing between attempts lived in memory only.
 *
 * Now:
 *  - [Kind.REFUSED] (401, 403: the provider refused the login) and [Kind.PERMANENT] (any other 4xx except 408 and
 *    429, or a malformed feed): no quick retries; the next automatic attempt waits [MAX_BACKOFF_MS] (24 h). It is
 *    not "never": an account that is renewed with the same login recovers by itself the next day.
 *  - [Kind.TEMPORARY] (408, 429, 5xx, a network failure): WorkManager's short retries as before, then automatic
 *    attempts back off 1 h, 2 h, 4 h … up to 24 h; a Retry-After from the provider is honoured within that cap.
 *  - The count and the next attempt are stored with the source, so they survive the app being closed. A
 *    successful download, or editing the source's address or User-Agent (new credentials), clears them; a manual
 *    refresh is never held back. Existing guide listings are never deleted because a download failed.
 */
object EpgFailurePolicy {
    enum class Kind { REFUSED, PERMANENT, TEMPORARY }

    const val FIRST_BACKOFF_MS: Long = 60L * 60 * 1000
    const val MAX_BACKOFF_MS: Long = 24L * 60 * 60 * 1000

    /** [transient] is the existing network/transient classification for errors that carry no HTTP status. */
    fun kind(error: Throwable, transient: Boolean): Kind {
        val status = (error as? HttpClient.HttpStatusException)?.code
        return when {
            status == 401 || status == 403 -> Kind.REFUSED
            status != null && status in 400..499 && status != 408 && status != 429 -> Kind.PERMANENT
            status != null -> Kind.TEMPORARY // 408, 429, 5xx
            error is java.io.IOException || transient -> Kind.TEMPORARY
            else -> Kind.PERMANENT
        }
    }

    /** When the next automatic attempt may run, after the [failCount]th failure in a row (1 = the first). */
    fun nextAttemptAt(kind: Kind, failCount: Int, nowMs: Long, retryAfterMs: Long?): Long {
        val backoff = when (kind) {
            Kind.REFUSED, Kind.PERMANENT -> MAX_BACKOFF_MS
            Kind.TEMPORARY -> {
                val doublings = (failCount - 1).coerceIn(0, 16)
                (FIRST_BACKOFF_MS shl doublings).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
        val wait = maxOf(backoff, retryAfterMs ?: 0L).coerceAtMost(MAX_BACKOFF_MS)
        return nowMs + wait
    }

    /** Whether WorkManager should retry this job soon: only temporary trouble, within the existing attempt cap. */
    fun workRetry(kind: Kind, runAttemptCount: Int): Boolean =
        kind == Kind.TEMPORARY && EpgAutoRefreshPolicy.shouldRetry(networkError = true, runAttemptCount = runAttemptCount)
}
