package tv.own.owntv.features.sports.live

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import androidx.core.content.edit
import okhttp3.OkHttpClient
import tv.own.owntv.BuildConfig
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Independent switches for the device-side Sports layer. Build gates (BuildConfig, generated from
 * app/brand-features.json), the same in all four brands since the owner's Sports parity decision (13 Dec 2026):
 *  - SPORTS_FEED_OVERLAY: live status / scores over backend games ([withStatusOverlay]);
 *  - SPORTS_FEED_HYBRID: plus device-discovered games (needs the overlay);
 *  - SPORTS_ESPN_NETWORK: live ESPN requests; there is no runtime way to turn it on beyond the build gate.
 *  - SPORTS_FEED_CHANNEL_MATCH: backend channel match for discovered games (SB-069 Option C; needs hybrid and a
 *    branded build).
 * Every gate also needs a valid backend brand id ([SportsChannelFeature.BRAND]): the grant below is asked for that
 * brand, and an unbranded build has no layer at all.
 *
 * Which brands actually RUN the layer is decided at runtime, server-side, per brand: every device-side request
 * needs the backend's remote grant ([SportsDeviceFeedRemote]; backend SPORTS_DEVICE_FEED + SPORTS_DEVICE_FEED_BRANDS,
 * default goat), which fails closed. No grant, an expired grant, an unreachable backend or an invalid answer all
 * mean OFF: no device score, no discovered game and ZERO ESPN requests ([network], [OkHttpEspnTransport]).
 *
 * Rollback: a runtime kill switch ([SportsFeedSwitch], debuggable builds only) can turn the overlay or
 * hybrid mode OFF, never on beyond the build gate; the next Sports refresh reloads /home without any
 * device-side data. Setting the build gates false removes the layer from the wiring entirely.
 */
object SportsFeedFlags {
    /** The build names a valid backend brand: the grant is asked (and given) per brand, so an unbranded build has none. */
    private val branded: Boolean get() = SportsChannelFeature.ENABLED

    val overlayBuild: Boolean get() = BuildConfig.SPORTS_FEED_OVERLAY && branded
    val hybridBuild: Boolean get() = overlayBuild && BuildConfig.SPORTS_FEED_HYBRID
    val networkBuild: Boolean get() = overlayBuild && BuildConfig.SPORTS_ESPN_NETWORK
    val matchBuild: Boolean get() = hybridBuild && BuildConfig.SPORTS_FEED_CHANNEL_MATCH && SportsChannelFeature.ENABLED

    @Volatile
    internal var switch: SportsFeedSwitch? = null

    /**
     * In a build with live networking, the whole device layer also needs the remote grant ([SportsDeviceFeedRemote]):
     * off = no device-derived score, status or discovered game on screen. Fixture mode (GoatTV Test) is local.
     */
    fun overlay(): Boolean = overlayBuild && switch?.overlayKilled() != true &&
        (!networkBuild || fixtures() || SportsDeviceFeedRemote.allowed())
    fun hybrid(): Boolean = hybridBuild && overlay() && switch?.hybridKilled() != true
    /** Live ESPN requests: build gate AND the remote kill switch's current grant ([SportsDeviceFeedRemote]). */
    fun network(): Boolean = networkBuild && overlay() && SportsDeviceFeedRemote.allowed()
    /** Real backend matching also needs the remote grant; GoatTV Test fixture mode is local and unaffected. */
    fun channelMatch(): Boolean = ((matchBuild && SportsDeviceFeedRemote.allowed()) || fixtures()) && hybrid() && switch?.matchKilled() != true

    /** GoatTV Test fixture mode is on (always false outside tutorialTest; see [SportsFeedFixtureMode]). */
    fun fixtures(): Boolean = BuildConfig.SPORTS_FEED_FIXTURES && SportsFeedFixtureMode.active() != null
}

/**
 * Runtime kill switch storage (SharedPreferences; honoured only in debuggable builds). Holds the
 * preferences, never a Context, so the process-wide reference in [SportsFeedFlags] cannot leak one.
 */
class SportsFeedSwitch(context: Context, private val debuggable: Boolean = BuildConfig.DEBUG) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun overlayKilled(): Boolean = debuggable && prefs.getBoolean(KEY_OVERLAY_OFF, false)
    fun hybridKilled(): Boolean = debuggable && prefs.getBoolean(KEY_HYBRID_OFF, false)
    fun matchKilled(): Boolean = debuggable && prefs.getBoolean(KEY_MATCH_OFF, false)

    fun set(overlayOn: Boolean?, hybridOn: Boolean?, matchOn: Boolean? = null) {
        if (!debuggable) return
        prefs.edit {
            overlayOn?.let { putBoolean(KEY_OVERLAY_OFF, !it) }
            hybridOn?.let { putBoolean(KEY_HYBRID_OFF, !it) }
            matchOn?.let { putBoolean(KEY_MATCH_OFF, !it) }
        }
    }

    private companion object {
        const val FILE = "sports_feed_switch"
        const val KEY_OVERLAY_OFF = "overlay_off"
        const val KEY_HYBRID_OFF = "hybrid_off"
        const val KEY_MATCH_OFF = "match_off"
    }
}

/**
 * adb kill switch for GoatTV Test (declared only in the tutorialTest manifest):
 *   adb shell am start -n <appId>/tv.own.owntv.features.sports.live.SportsFeedSwitchActivity --ez overlay false
 *   adb shell am start -n <appId>/tv.own.owntv.features.sports.live.SportsFeedSwitchActivity --ez hybrid false
 *   adb shell am start -n <appId>/tv.own.owntv.features.sports.live.SportsFeedSwitchActivity --ez match false
 * (`true` lifts the kill again, up to the build gate). Writes the switch and finishes; no UI.
 */
class SportsFeedSwitchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = intent
        val overlay = if (i?.hasExtra("overlay") == true) i.getBooleanExtra("overlay", true) else null
        val hybrid = if (i?.hasExtra("hybrid") == true) i.getBooleanExtra("hybrid", true) else null
        val match = if (i?.hasExtra("match") == true) i.getBooleanExtra("match", true) else null
        SportsFeedSwitch(applicationContext).set(overlay, hybrid, match)
        SafeLog.i(TAG, "switch overlay=" + SportsFeedFlags.overlay() + " hybrid=" + SportsFeedFlags.hybrid() + " match=" + SportsFeedFlags.channelMatch())
        finish()
    }

    private companion object {
        const val TAG = "SportsFeed"
    }
}

/** Builds the Sports API the store reads: the backend API itself unless a build gate enables the layer. */
object SportsFeedWiring {
    internal fun api(
        base: SportsApi,
        sharedClient: OkHttpClient,
        context: Context,
        /** The backend channel match ([SportsApiClient.channelMatch]); used only when its build gate is on. */
        channelMatch: (suspend (String) -> SportsApiResult<List<SportsChannelMatch.Answer>>)? = null,
        /** The backend team directory ([SportsApiClient.teams]): artwork for device-discovered games (hybrid only). */
        teams: (suspend (String, String?) -> SportsApiResult<List<SportsDirectoryTeam>>)? = null,
    ): SportsApi {
        if (!SportsFeedFlags.overlayBuild) return base // every customer build: the unchanged backend path
        SportsFeedFlags.switch = SportsFeedSwitch(context)
        // Remote kill switch: every successful /sports/home answer carries the current grant (fail closed).
        val granted = DeviceFeedGrantRecorder(base)
        val directory = if (SportsFeedFlags.hybridBuild && teams != null) SportsTeamDirectory(teams) else null
        if (!BuildConfig.SPORTS_FEED_FIXTURES) return decorate(granted, feedFor(sharedClient, context), linkerFor(channelMatch), directory, linkCache(context))
        // GoatTV Test only: fixture mode can replace the feed and the channel match at runtime (default off).
        val recorded = RecordingSportsApi(granted)
        return decorate(
            recorded,
            FixtureSwitchingFeed(feedFor(sharedClient, context), recorded::lastEvents),
            FixtureSwitchingLinker(linkerFor(channelMatch), recorded::lastEvents),
            directory,
            // Fixture answers are never kept on disk.
            SportsLinkCache.None,
        )
    }

    /** The channel-match linker only when its build gate is on; otherwise nothing is sent. */
    internal fun linkerFor(channelMatch: (suspend (String) -> SportsApiResult<List<SportsChannelMatch.Answer>>)?): SportsDiscoveryLinker =
        if (SportsFeedFlags.matchBuild && channelMatch != null) BackendChannelMatchLinker(channelMatch) else SportsDiscoveryLinker.None

    /** One ESPN connection for the process: scoreboard feed and Game Center summaries share it (network gate only). */
    private class Espn(val transport: OkHttpEspnTransport, val access: EspnAccess, val summaries: EspnSummaryClient)

    @Volatile
    private var espn: Espn? = null

    @Synchronized
    private fun espn(sharedClient: OkHttpClient): Espn = espn ?: run {
        val transport = OkHttpEspnTransport(
            sharedClient,
            OkHttpEspnTransport.userAgent(BuildConfig.BRAND_UA, BuildConfig.VERSION_NAME),
            allowed = SportsFeedFlags::network, // last check before every ESPN call (fail closed)
        )
        SportsDeviceFeedRemote.onDisabled(transport::cancelAll) // kill switch off: abandon calls in flight
        // One budget for every device ESPN request (scoreboard days and summaries), one refusal / back-off state.
        // The grant's settings may lower the rate (never raise it: the 6/min, burst 3 ceiling is fixed here).
        val access = EspnAccess(budget = EspnRequestBudget(perMinute = 6, burst = 3, limits = ::remoteLimits))
        val summaries = EspnSummaryClient(
            transport, access, networkAllowed = SportsFeedFlags::network,
            leagueAllowed = { SportsDeviceFeedRemote.config().allows(it) },
        )
        SportsDeviceFeedRemote.onDisabled { SportsEspnRefs.clear(); summaries.clear() } // no device data kept once off
        Espn(transport, access, summaries).also { espn = it }
    }

    /**
     * The feed: live ESPN only when the network gate is on, otherwise none. Requests come from its own scheduler
     * ([SportsStatusFeed.runScheduler], run by the Sports screen while it is visible), one league-day per budget token;
     * every answer reaches the screen at once ([SportsLiveStore.applyDeviceUpdate]).
     */
    internal fun feedFor(sharedClient: OkHttpClient, context: Context? = null): SportsStatusFeed =
        if (SportsFeedFlags.networkBuild) {
            val e = espn(sharedClient)
            val cache = scoreCache(context)
            EspnSportsStatusFeed(
                transport = e.transport,
                networkAllowed = SportsFeedFlags::network,
                // adaptive: live/soon/later/quiet x in view or not, with the grant's validated intervals
                interval = { m, v, now -> SportsDeviceFeedRemote.config().intervalMs(m, v, now) },
                inView = { SportsFeedFocus.leagues },
                // No request unless Sports is on screen, or the first fill runs in the background with no video playing
                // (4.6.7, SportsLoader).
                visible = SportsFeedFocus::loading,
                active = { SportsFeedFocus.activeLeagues }, // off-season leagues: hourly discovery only
                onPopulating = { SportsFeedFocus.populating = it },
                onLeagueStatus = { SportsFeedFocus.leagueStatus.value = it }, // empty-row wording (Loading / No games)
                access = e.access,
                config = SportsDeviceFeedRemote::config,
                scheduled = true,
                paused = SportsFeedFlags::fixtures, // fixture mode replaces the live feed: no ESPN request meanwhile
                liveHint = { SportsFeedFocus.liveLeagues },
                // Persistent score cache: where built in (all four brands since 4.6.5), unless the grant switches it off,
                // and only under a valid grant.
                persist = { cache !== SportsScoreCache.None && SportsFeedFlags.network() && SportsDeviceFeedRemote.config().cacheEnabled },
                scoreCache = cache,
                authorizedForMs = SportsDeviceFeedRemote::remainingMs,
            ).also { feed = it }
        } else {
            SportsStatusFeed.Disabled
        }

    /** The live feed, once built (the screen runs and wakes its scheduler). */
    @Volatile
    internal var feed: EspnSportsStatusFeed? = null
        private set

    @Volatile
    private var cacheFile: FileSportsScoreCache? = null

    /**
     * The persistent score cache, only where its build gate is on (SPORTS_FEED_PERSIST: on for all four brands since
     * 4.6.5, owner 14 Dec 2026). In `noBackupFilesDir`: never in Android or GoatTV backups. Deleted whenever
     * the backend answers without a grant ([SportsDeviceFeedRemote.onDenied]) and when ESPN refuses (in the feed); an
     * expired grant only hides it (the feed's persist rule).
     */
    @Synchronized
    private fun scoreCache(context: Context?): SportsScoreCache {
        if (!BuildConfig.SPORTS_FEED_PERSIST || context == null) return SportsScoreCache.None
        return cacheFile ?: FileSportsScoreCache(java.io.File(context.applicationContext.noBackupFilesDir, FileSportsScoreCache.FILE_NAME)).also { c ->
            cacheFile = c
            SportsDeviceFeedRemote.onDenied { c.clear() }
        }
    }

    /** Runs the live feed's scheduler until cancelled (Sports loading); returns at once without a live feed. */
    suspend fun runScheduler() {
        feed?.runScheduler()
    }

    /** New live-feed data (each stored answer); empty without a live feed. */
    fun revisions(): kotlinx.coroutines.flow.Flow<Long> = feed?.revision ?: kotlinx.coroutines.flow.emptyFlow()

    /** The league on screen changed: the scheduler re-reads its order now. */
    fun wakeFeed() {
        feed?.wake()
    }

    /**
     * Game Center: the backend [production] source, plus this device's own ESPN summary for the opened game when
     * the backend has none, a stale one or one behind the scoreboard (network gate + remote grant only). Every
     * customer build (network gate off) gets [production] itself.
     */
    fun gameCenter(production: GameCenterDetailSource, sharedClient: OkHttpClient): GameCenterDetailSource =
        if (!SportsFeedFlags.networkBuild) production
        else DeviceSummaryGameCenterSource(production, espn(sharedClient).summaries, enabled = SportsFeedFlags::network)

    internal fun decorate(
        base: SportsApi,
        feed: SportsStatusFeed,
        linker: SportsDiscoveryLinker = SportsDiscoveryLinker.None,
        teams: SportsTeamDirectory? = null,
        linkCache: SportsLinkCache = SportsLinkCache.None,
    ): SportsApi {
        val queue = SportsMatchQueue(linker, cache = linkCache).also { matcher = it }
        return base.withStatusOverlay(
            feed = feed,
            enabled = SportsFeedFlags::overlay,
            discover = SportsFeedFlags::hybrid,
            linker = linker,
            linking = SportsFeedFlags::channelMatch,
            onActiveLeagues = { SportsFeedFocus.activeLeagues = it },
            onRef = { id, m ->
                if (SportsFeedFlags.networkBuild) SportsEspnRefs.record(id, m)
                SportsTrace.ref(id, m) // GoatTV Test trace only (no-op elsewhere)
            },
            onLiveLeagues = { SportsFeedFocus.liveLeagues = it },
            teams = teams,
            onDiscovery = SportsTrace::discovery,
            onPairing = SportsTrace::pairing,
            matcher = queue,
        )
    }

    /** The channel-match queue of the Sports API built last (null before it is built, or without the layer). */
    @Volatile
    private var matcher: SportsMatchQueue? = null

    /** Runs the channel-match queue until cancelled (Sports loading); returns at once without one. */
    suspend fun runMatcher() {
        matcher?.run(paused = { !SportsFeedFocus.loading() })
    }

    /** 4.6.7: a game offered for channel matching was never asked yet (false without a matcher). */
    fun matchFirstPassPending(): Boolean = matcher?.firstPassPending() == true

    /** 4.6.7: the live feed's first fill is not finished (false without a live feed). */
    fun feedFillPending(): Boolean = feed?.fillPending == true

    /** 4.6.7: writes the live feed's unsaved answers to the persistent cache now (no-op without one). */
    suspend fun flushFeed() {
        feed?.flush()
    }

    /** A new channel-match answer (or a failed check); empty without a matcher. */
    fun matchRevisions(): kotlinx.coroutines.flow.Flow<Long> = matcher?.revision ?: kotlinx.coroutines.flow.emptyFlow()

    /** The selected / opened game(s): their channel match goes first, now. */
    fun prioritizeMatch(eventIds: Set<String>) {
        matcher?.prioritize(eventIds)
    }

    @Volatile
    private var linkCacheFile: FileSportsLinkCache? = null

    /** Channel answers on disk: with the persistent score cache's build gate, dropped when the grant is withheld. */
    @Synchronized
    private fun linkCache(context: Context): SportsLinkCache {
        if (!BuildConfig.SPORTS_FEED_PERSIST) return SportsLinkCache.None
        return linkCacheFile ?: FileSportsLinkCache(java.io.File(context.applicationContext.noBackupFilesDir, FileSportsLinkCache.FILE_NAME)).also { c ->
            linkCacheFile = c
            SportsDeviceFeedRemote.onDenied { c.clear() }
        }
    }

    private fun remoteLimits(): Pair<Int, Int> = SportsDeviceFeedRemote.config().let { it.perMinute to it.burst }

    /**
     * The store refreshes every 30 s while the live feed fills (as in 4.6.3; GoatTV Test under a grant only). Scores
     * no longer wait for it (each answer is applied at once); it links newly discovered games to channels (Option C),
     * which only a backend refresh may ask for. It stops once every active league-day has been asked.
     */
    fun fastRefresh(): Boolean = SportsFeedFlags.network() && SportsFeedFocus.populating

    /**
     * While the live device feed holds a grant, the store asks the backend again [GRANT_RENEW_MARGIN_MS] before it
     * lapses (one small /sports/events request about every 105 s while Sports is open with nothing live, instead
     * of every 5 min), so ESPN requests do not stop between refreshes and a remote "off" applies within ~2 min.
     */
    fun grantRenewMs(): Long? =
        if (SportsFeedFlags.network()) SportsDeviceFeedRemote.remainingMs() - GRANT_RENEW_MARGIN_MS else null

    const val GRANT_RENEW_MARGIN_MS = 15_000L
}
