package tv.own.owntv.core.update

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import java.io.IOException

/**
 * UPD-003: the four brands publish to ONE shared GitHub release feed, and the check read only its first page —
 * GitHub's default of 30 releases. Once 30 newer releases of the other brands existed, a brand's own newest release
 * was simply not in the response and the updater reported "no compatible update".
 *
 * Discovery now pages through the feed, newest first, [PER_PAGE] releases at a time:
 *  - it stops at the first page holding a release of this brand (the feed is newest-first, so that is the brand's
 *    newest), which is almost always page 1 — one request, as before;
 *  - a short page is the end of the feed: "no compatible release" is then a fact, not a guess;
 *  - at most [MAX_PAGES] pages (500 releases): reaching that without a match is [DiscoveryIncompleteException],
 *    never "up to date" and never "no compatible release";
 *  - GitHub's rate limit (403/429 with no remaining quota) stops at once with [RateLimitedException] — no retry
 *    burst; any network error fails the whole check (a partial search never concludes anything).
 */
internal object ReleaseDiscovery {
    const val PER_PAGE = 100
    const val MAX_PAGES = 5

    /** [fetch] returns one page's JSON; [select] picks this brand's release from it, or null when it has none. */
    suspend fun find(fetch: suspend (page: Int) -> String, select: (body: String) -> UpdateManager.UpdateInfo?): UpdateManager.UpdateInfo {
        for (page in 1..MAX_PAGES) {
            val body = fetch(page)
            select(body)?.let { return it }
            val count = runCatching { JSONArray(body).length() }.getOrElse { throw InvalidReleaseResponseException() }
            if (count < PER_PAGE) throw NoCompatibleApkException() // the whole feed was read
        }
        throw DiscoveryIncompleteException()
    }

    fun pageUrl(repo: String, page: Int): String = "https://api.github.com/repos/$repo/releases?per_page=$PER_PAGE&page=$page"

    /** One page, with the shared client; HTTP errors are answers (never retried), rate limits are named. */
    fun fetchPage(client: OkHttpClient, repo: String, userAgent: String, page: Int): String {
        val request = Request.Builder()
            .url(pageUrl(repo, page))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", userAgent)
            .build()
        return client.newCall(request).execute().use { resp ->
            if (isRateLimited(resp)) throw RateLimitedException(resp.header("X-RateLimit-Reset")?.toLongOrNull())
            if (!resp.isSuccessful) throw CheckHttpException(resp.code)
            resp.body.string()
        }
    }

    /** GitHub signals an exhausted quota with 403 or 429 and `X-RateLimit-Remaining: 0` (or a `Retry-After`). */
    fun isRateLimited(resp: Response): Boolean =
        (resp.code == 403 || resp.code == 429) &&
            (resp.header("X-RateLimit-Remaining") == "0" || resp.header("Retry-After") != null || resp.code == 429)
}

/**
 * UPD-005: the versionCode is derived as MAJOR*10000 + MINOR*100 + PATCH, which is only unique while MINOR and PATCH
 * stay within 0..99 (4.100.0 would collide with 5.0.0). The same rule is enforced on every CI build in
 * app/build.gradle.kts; here it keeps the updater from ever offering a release outside the scheme.
 */
internal object VersionScheme {
    /** Same pattern as the release-candidate check in the CI workflow and the build-time check. */
    val PATTERN = Regex("""(0|[1-9][0-9]*)\.([0-9]|[1-9][0-9])\.([0-9]|[1-9][0-9])""")

    fun isValid(version: String): Boolean = PATTERN.matches(version)

    fun versionCode(version: String): Int? = PATTERN.matchEntire(version)?.destructured?.let { (a, b, c) ->
        a.toInt() * 10_000 + b.toInt() * 100 + c.toInt()
    }
}

internal class DiscoveryIncompleteException : IOException()
internal class RateLimitedException(val resetEpochSeconds: Long?) : IOException()
