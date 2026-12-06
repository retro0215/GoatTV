package tv.own.owntv.features.sports.live

import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Remote emergency kill switch for the device-side live feed (backend `SPORTS_DEVICE_FEED`, served as
 * `deviceFeed` in GET /sports/home; no extra endpoint, no extra request).
 *
 * Fail closed: the feed may make requests only while a valid grant from the LATEST /sports/home answer is in
 * force. No answer yet, `{enabled:false}`, a missing / malformed field, or an expired grant all mean OFF.
 * The grant's lifetime comes from the server's own clock (`expiresAt - generatedAt`, capped at [MAX_LIFETIME_MS])
 * and is counted down on this device's monotonic clock, so a wrong device date can neither extend nor shorten it.
 * A /sports/home answer that turns the feed off notifies [onDisabled] listeners (the ESPN transport cancels calls
 * in flight). Only consulted when a build gate already allows the layer; every customer build has those off.
 */
object SportsDeviceFeedRemote {
    /** Longest grant accepted, whatever the server says (the server issues 15 min). */
    const val MAX_LIFETIME_MS = 30 * 60_000L

    @Volatile
    internal var clock: () -> Long = SystemClock::elapsedRealtime

    @Volatile
    private var grantedUntil: Long = Long.MIN_VALUE

    private val disabledListeners = CopyOnWriteArrayList<() -> Unit>()

    /** True while the latest grant is in force. */
    fun allowed(): Boolean = clock() < grantedUntil

    /** Records the `deviceFeed` of a successful /sports/home answer (null = off / missing / invalid). */
    fun update(grant: SportsDeviceFeedGrant?) {
        val wasAllowed = allowed()
        grantedUntil = if (grant == null) Long.MIN_VALUE else clock() + grant.lifetimeMs.coerceIn(0L, MAX_LIFETIME_MS)
        if (wasAllowed && !allowed()) disabledListeners.forEach { runCatching { it() } }
    }

    fun onDisabled(listener: () -> Unit) {
        disabledListeners += listener
    }

    /** Tests only. */
    internal fun reset(clock: () -> Long = SystemClock::elapsedRealtime) {
        this.clock = clock
        grantedUntil = Long.MIN_VALUE
        disabledListeners.clear()
    }
}

/** An "on" grant from the server: valid for [lifetimeMs] from receipt. */
data class SportsDeviceFeedGrant(val lifetimeMs: Long)

/** Records the kill-switch grant of every successful /sports/home answer; otherwise a pass-through. */
internal class DeviceFeedGrantRecorder(
    private val base: SportsApi,
    private val remote: SportsDeviceFeedRemote = SportsDeviceFeedRemote,
) : SportsApi {
    override suspend fun home(): SportsApiResult<SportsHomePayload> =
        base.home().also { if (it is SportsApiResult.Success) remote.update(it.value.deviceFeed) }

    override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> = base.eventsSince(cursor)

    override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
        base.eventsForSport(sport, fromMs, toMs)
}
