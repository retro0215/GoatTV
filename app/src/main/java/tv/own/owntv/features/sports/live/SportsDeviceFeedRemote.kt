package tv.own.owntv.features.sports.live

import android.os.SystemClock
import tv.own.owntv.BuildConfig
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Remote emergency kill switch for the device-side live feed (backend `SPORTS_DEVICE_FEED`, served as
 * `deviceFeed` in every /sports/home and /sports/events answer; no extra endpoint, no extra request).
 *
 * Fail closed: the device layer (overlay, discovery, ESPN requests, real channel match) runs only while a valid
 * grant from the LATEST backend answer is in force. No answer yet, `{enabled:false}`, a missing / malformed field,
 * or an expired grant all mean OFF. Every refresh asks the backend BEFORE the device may contact ESPN, so no ESPN
 * request follows an "off" answer, and that same refresh rolls the screen back to backend-only data.
 * The lifetime comes from the server's own clock (`expiresAt - issuedAt`, capped at [MAX_LIFETIME_MS]) and is
 * counted down on this device's monotonic clock, so a wrong device date can neither extend nor shorten it.
 * Turning off notifies [onDisabled] listeners (the ESPN transport cancels calls in flight).
 * Only consulted when a build gate already allows the layer; every customer build has those off.
 */
object SportsDeviceFeedRemote {
    /** Longest grant accepted, whatever the server says (the server issues 2 min). */
    const val MAX_LIFETIME_MS = 5 * 60_000L

    @Volatile
    internal var clock: () -> Long = SystemClock::elapsedRealtime

    @Volatile
    private var grantedUntil: Long = Long.MIN_VALUE

    private val disabledListeners = CopyOnWriteArrayList<() -> Unit>()

    /** True while the latest grant is in force. */
    fun allowed(): Boolean = clock() < grantedUntil

    /** How long the current grant stays in force (0 when there is none). */
    fun remainingMs(): Long = (grantedUntil - clock()).coerceAtLeast(0L)

    /** Scheduling settings of the latest grant ([SportsFeedConfig.DEFAULT] when none, or once it has expired). */
    fun config(): SportsFeedConfig = if (allowed()) grantConfig else SportsFeedConfig.DEFAULT

    @Volatile
    private var grantConfig: SportsFeedConfig = SportsFeedConfig.DEFAULT

    /**
     * GoatTV Test ONLY (installed by src/tutorialTest at process start; null in every other build): while it answers
     * true, every backend grant is treated as withheld, exactly as if the backend had answered `{enabled:false}`. It
     * can only take a grant away, never give or extend one. Used to test remote disable / reactivation on one TV
     * without changing the production switch that customers share.
     */
    @Volatile
    internal var testWithhold: (() -> Boolean)? = null

    /**
     * GoatTV Test ONLY (installed by src/tutorialTest; null elsewhere): while it answers true, every Sports backend
     * request of the refresh loop fails as unreachable (fail-closed test). It can only make requests fail.
     */
    @Volatile
    internal var testBackendDown: (() -> Boolean)? = null

    internal fun backendDownForTest(gate: Boolean = withholdGate): Boolean =
        gate && runCatching { testBackendDown?.invoke() == true }.getOrDefault(false)

    /** The build gate (true only in GoatTV Test); a field so unit tests of other variants can exercise both sides. */
    @Volatile
    internal var withholdGate: Boolean = BuildConfig.SPORTS_FEED_FIXTURES

    internal fun withheldForTest(gate: Boolean = withholdGate): Boolean =
        gate && runCatching { testWithhold?.invoke() == true }.getOrDefault(false)

    /** Records the `deviceFeed` of a successful backend answer (null = off / missing / invalid). */
    fun update(backendGrant: SportsDeviceFeedGrant?) {
        val grant = if (withheldForTest()) null else backendGrant
        val wasAllowed = allowed()
        grantConfig = grant?.config ?: SportsFeedConfig.DEFAULT
        grantedUntil = if (grant == null) Long.MIN_VALUE else clock() + grant.lifetimeMs.coerceIn(0L, MAX_LIFETIME_MS)
        if (wasAllowed != allowed()) SportsTiming.grant(allowed(), withheld = grant == null && backendGrant != null)
        if (wasAllowed && !allowed()) disabledListeners.forEach { runCatching { it() } }
        // The backend answered and did not grant: device-derived data kept on disk must go, even when this process
        // never held a grant (a cold start after the switch was turned off).
        if (grant == null) deniedListeners.forEach { runCatching { it() } }
    }

    private val deniedListeners = CopyOnWriteArrayList<() -> Unit>()

    /** Called for every backend answer that carries no valid grant (switched off, missing or invalid). */
    fun onDenied(listener: () -> Unit) {
        deniedListeners += listener
    }

    fun onDisabled(listener: () -> Unit) {
        disabledListeners += listener
    }

    /** Stops notifying [listener] (a screen's listener, when the screen goes). */
    fun removeOnDisabled(listener: () -> Unit) {
        disabledListeners -= listener
    }

    /** Tests only. */
    internal fun reset(clock: () -> Long = SystemClock::elapsedRealtime) {
        this.clock = clock
        grantedUntil = Long.MIN_VALUE
        grantConfig = SportsFeedConfig.DEFAULT
        disabledListeners.clear()
        deniedListeners.clear()
    }
}

/** An "on" grant from the server: valid for [lifetimeMs] from receipt, with its scheduling settings. */
data class SportsDeviceFeedGrant(val lifetimeMs: Long, val config: SportsFeedConfig = SportsFeedConfig.DEFAULT)

/** Records the kill-switch grant of every successful backend answer (home and events); otherwise a pass-through. */
internal class DeviceFeedGrantRecorder(
    private val base: SportsApi,
    private val remote: SportsDeviceFeedRemote = SportsDeviceFeedRemote,
) : SportsApi {
    override suspend fun home(): SportsApiResult<SportsHomePayload> =
        if (remote.backendDownForTest()) DOWN
        else base.home().also { if (it is SportsApiResult.Success) remote.update(it.value.deviceFeed) }

    override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> =
        if (remote.backendDownForTest()) DOWN
        else base.eventsSince(cursor).also { if (it is SportsApiResult.Success) remote.update(it.value.deviceFeed) }

    override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
        if (remote.backendDownForTest()) DOWN
        else base.eventsForSport(sport, fromMs, toMs).also { if (it is SportsApiResult.Success) remote.update(it.value.deviceFeed) }

    private companion object {
        /** GoatTV Test backend-down fault ([SportsDeviceFeedRemote.testBackendDown]). */
        val DOWN = SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
    }
}
