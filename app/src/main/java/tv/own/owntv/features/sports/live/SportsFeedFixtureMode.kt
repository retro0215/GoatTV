package tv.own.owntv.features.sports.live

import tv.own.owntv.BuildConfig

/**
 * GoatTV Test fixture mode for the device-side Sports layer: saved ESPN scoreboards instead of the network and
 * mocked SB-069 Option C answers instead of the backend, so discovery, overlay, duplicate prevention and channel
 * selection can be checked on a TV with live ESPN off.
 *
 * The implementation and its assets exist ONLY in the `tutorialTest` source set (GoatTV Test APK). Main code holds
 * this hook alone: [active] is null unless the build gate [BuildConfig.SPORTS_FEED_FIXTURES] (true only in
 * tutorialTest), a debuggable build and the installed switch all agree. Default OFF; customer APKs contain no
 * fixture classes or data.
 */
internal interface SportsFeedFixtures {
    /** Short visible marker shown on the Sports screen while fixtures are on (test build only). */
    val label: String

    /** In-memory scoreboard source for [EspnSportsStatusFeed]; [backend] = the last backend events seen. */
    fun transport(backend: () -> List<SportsEvent>): EspnTransport

    /** Mocked `GET /sports/channels/match` (real request encoding in, real answer parsing out). */
    suspend fun channelMatch(q: String, backend: List<SportsEvent>): SportsApiResult<List<SportsChannelMatch.Answer>>
}

internal object SportsFeedFixtureMode {
    /** Set by the tutorialTest installer at process start; never set in any other build. */
    @Volatile
    var installed: (() -> SportsFeedFixtures?)? = null

    fun active(gate: Boolean = BuildConfig.SPORTS_FEED_FIXTURES && BuildConfig.DEBUG): SportsFeedFixtures? =
        if (gate) installed?.invoke() else null
}

/** Remembers the backend's last /home and per-sport events (fixture mode only; memory only). */
internal class RecordingSportsApi(private val base: SportsApi) : SportsApi {
    @Volatile
    var lastEvents: List<SportsEvent> = emptyList()
        private set

    override suspend fun home(): SportsApiResult<SportsHomePayload> =
        base.home().also { if (it is SportsApiResult.Success) lastEvents = it.value.events }

    override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> = base.eventsSince(cursor)

    override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
        base.eventsForSport(sport, fromMs, toMs)
}

/**
 * Feed that serves fixtures while fixture mode is active and [normal] otherwise. A new fixture feed per activation
 * (nothing carried over between activations); switching off drops it, so the next refresh has no fixture data.
 */
internal class FixtureSwitchingFeed(
    private val normal: SportsStatusFeed,
    private val backend: () -> List<SportsEvent>,
    private val fixtures: () -> SportsFeedFixtures? = { SportsFeedFixtureMode.active() },
    private val clock: () -> Long = System::currentTimeMillis,
) : SportsStatusFeed {
    private var current: Pair<SportsFeedFixtures, EspnSportsStatusFeed>? = null

    /** The live feed's scheduler and revisions (it is paused while fixtures are on, see [SportsFeedWiring.feedFor]). */
    override val revision get() = normal.revision
    override suspend fun runScheduler() = normal.runScheduler()

    override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> {
        val f = fixtures()
        if (f == null) {
            current = null
            return normal.matches(leagueIds, fromMs, toMs)
        }
        val feed = current?.takeIf { it.first === f }?.second
            ?: EspnSportsStatusFeed(f.transport(backend), networkAllowed = { true }, clock = clock).also { current = f to it }
        return feed.matches(leagueIds, fromMs, toMs)
    }
}

/** Linker over the mocked channel match while fixture mode is active (one per activation), [normal] otherwise. */
internal class FixtureSwitchingLinker(
    private val normal: SportsDiscoveryLinker,
    private val backend: () -> List<SportsEvent>,
    private val fixtures: () -> SportsFeedFixtures? = { SportsFeedFixtureMode.active() },
    private val clock: () -> Long = System::currentTimeMillis,
) : SportsDiscoveryLinker {
    private var current: Pair<SportsFeedFixtures, BackendChannelMatchLinker>? = null

    override suspend fun link(candidates: List<SportsLinkCandidate>): Map<String, SportsLinkAnswer> {
        val f = fixtures()
        if (f == null) {
            current = null
            return normal.link(candidates)
        }
        val linker = current?.takeIf { it.first === f }?.second
            ?: BackendChannelMatchLinker({ q -> f.channelMatch(q, backend()) }, clock).also { current = f to it }
        return linker.link(candidates)
    }

    /** The linker answering now: the fixture one while fixtures are on, else the normal one. */
    private fun active(): SportsDiscoveryLinker =
        if (fixtures() == null) normal else current?.second ?: normal

    override fun readyAtMs(now: Long): Long = active().readyAtMs(now)
    override fun lastSentIds(): Set<String>? = active().lastSentIds()
    override fun featureOff(now: Long): Boolean = active().featureOff(now)
}
