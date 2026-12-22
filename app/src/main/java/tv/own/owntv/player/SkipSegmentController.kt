package tv.own.owntv.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tv.own.owntv.core.diagnostics.SafeLog
import tv.own.owntv.core.skip.SkipButtonShow
import tv.own.owntv.core.skip.SkipChoices
import tv.own.owntv.core.skip.SkipKind
import tv.own.owntv.core.skip.SkipMode
import tv.own.owntv.core.skip.SkipSegment
import tv.own.owntv.core.skip.SkipSegmentRepository
import tv.own.owntv.core.skip.SkipSegments

/** What the skip controller needs of the player; [OwnTVPlayer.skipPlayback] is the real one. */
interface SkipPlayback {
    val position: StateFlow<Long>
    val duration: StateFlow<Long>
    val currentMeta: StateFlow<MediaMeta>
    val nav: StateFlow<NavState>
    /** Live TV and catch-up never get skip times. */
    val playingLiveOrArchive: Boolean
    val autoNextIsCancelled: Boolean
    fun seekToMs(targetMs: Long)
    fun next()
}

/** The playing film or episode as the film/series screens describe it (the subtitle context). */
data class SkipTitle(
    val contentKey: String,
    val tmdbId: Long?,
    val isEpisode: Boolean,
    val season: Int?,
    val episode: Int?,
    /** The metadata match key the TMDB id came from (see [SkipSegmentController.identityCertain]). */
    val metadataKey: String? = null,
)

/**
 * P2-A: skip intro, recap, credits and preview for the film or episode playing. Hand-ported from upstream
 * OwnTV_Core 283e783b (player-core SkipSegmentController) without its Jellyfin fallback.
 *
 * The playing title's TMDB id comes from the subtitle context ([titles]), which the film, series and downloads
 * screens already set at every start and clear when the player closes. A context is trusted only while the player is
 * on a film or an episode (never live or catch-up) whose season and episode, when the player knows them, match it.
 *
 * Every decision lives here: when a button shows, what it does, the automatic skip, when the next-episode card
 * appears and when the episode moves on. The HUD only draws [active] and [upNext] and calls [skip].
 */
class SkipSegmentController(
    private val player: SkipPlayback,
    titles: Flow<SkipTitle?>,
    private val repository: SkipSegmentRepository,
    choicesFlow: Flow<SkipChoices>,
    autoPlayNextFlow: Flow<Boolean>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    /** Whether the title and episode behind [SkipTitle.tmdbId] are identified reliably enough for automatic skips.
     *  When not (or when it cannot tell), every part is button-only. Defaults to never sure. */
    private val identityCertain: suspend (SkipTitle) -> Boolean = { false },
) {
    /** The parts of the item playing, cleaned up, and its end credits. [item] is the player's item they were loaded
     *  for: the moment the player moves on, they no longer apply. */
    private data class Loaded(val segments: List<SkipSegment>, val endCredits: SkipSegment?, val item: ItemIdentity)

    private data class ItemIdentity(val contentKey: String?, val title: String?, val season: Int?, val episode: Int?)

    private fun MediaMeta.identity() = ItemIdentity(contentKey, title, seasonNumber, episodeNumber)

    private val loaded = MutableStateFlow<Loaded?>(null)
    private val inSegment = MutableStateFlow<Pair<SkipSegment, Long>?>(null)
    private val currentTitle = MutableStateFlow<SkipTitle?>(null)

    private val choices: StateFlow<SkipChoices> = choicesFlow.stateIn(scope, SharingStarted.Eagerly, SkipChoices())
    private val autoPlayNext: StateFlow<Boolean> = autoPlayNextFlow.stateIn(scope, SharingStarted.Eagerly, true)

    private val situation: StateFlow<SkipPlanner.Situation> =
        combine(player.nav, autoPlayNext) { nav, auto -> SkipPlanner.Situation(nextFollows = nav.hasNext, autoPlayNext = auto) }
            .stateIn(scope, SharingStarted.Eagerly, SkipPlanner.Situation(false, true))

    /** The part the playhead is in and its button; null when there is no button to show. */
    val active: StateFlow<ActiveSkip?> =
        combine(inSegment, loaded, choices, situation) { inside, l, c, s ->
            val (segment, enteredAt) = inside ?: return@combine null
            val isEnd = segment == l?.endCredits
            SkipPlanner.action(segment, isEnd, c.modeOf(segment.kind), s)?.let { ActiveSkip(segment, it, enteredAt) }
        }.stateIn(scope, SharingStarted.Eagerly, null)

    /** When the next-episode card shows and when the episode moves on; null = the HUD's own end-of-file timing. */
    val upNext: StateFlow<UpNext?> =
        combine(loaded, player.duration, choices, situation) { l, duration, c, s ->
            SkipPlanner.upNext(l?.endCredits, duration, c.credits, s).takeIf { it.coreAdvances }
        }.stateIn(scope, SharingStarted.Eagerly, null)

    /** How long the button stays: its first seconds, or the whole part. */
    val buttonShow: StateFlow<SkipButtonShow> =
        choices.map { it.buttonShow }.stateIn(scope, SharingStarted.Eagerly, SkipButtonShow.DEFAULT)

    private val _skipped = MutableSharedFlow<SkipKind>(extraBufferCapacity = 4)
    /** A part was skipped automatically, for the short "Skipped" notice. */
    val skipped: SharedFlow<SkipKind> = _skipped

    // Per item: the parts the playhead has already been in (an automatic skip fires once), the last position seen
    // (to tell playing into a part from landing in it), and whether this item moved on.
    private val seen = HashSet<SkipSegment>()
    private var previousMs: Long? = null
    private var advanced = false
    private var skippedPart: SkipSegment? = null
    private var loadJob: Job? = null

    init {
        scope.launch { titles.collect { load(it) } }
        scope.launch { player.position.collect { onPosition(it) } }
        // Autoplay starts the next episode before the screen hands over its context: the times of the episode that
        // just ended must not act on the one that just began.
        scope.launch {
            player.currentMeta.collect { meta ->
                if (loaded.value?.item?.let { it != meta.identity() } == true) {
                    loaded.value = null
                    inSegment.value = null
                }
            }
        }
    }

    private fun load(title: SkipTitle?) {
        loadJob?.cancel()
        currentTitle.value = title
        loaded.value = null
        inSegment.value = null
        seen.clear()
        previousMs = null
        advanced = false
        skippedPart = null
        if (title == null) return
        val tmdbId = title.tmdbId?.takeIf { it in 1..Int.MAX_VALUE }?.toInt() ?: return
        loadJob = scope.launch {
            if (choices.value.allOff) return@launch
            // The context is set right after the load starts: wait for this item's own length.
            val (meta, duration) = combine(player.currentMeta, player.duration) { meta, d -> meta to d }
                .first { (meta, d) -> d > 0 && matches(title, meta) }
            if (player.playingLiveOrArchive) return@launch
            val key = if (title.isEpisode) {
                // Season 0 / episode 0 (specials, unknown numbers) are ordered differently by providers and TMDB: no lookup.
                val season = title.season?.takeIf { it >= 1 } ?: return@launch
                val episode = title.episode?.takeIf { it >= 1 } ?: return@launch
                SkipSegmentRepository.Key(tmdbId, season, episode)
            } else {
                SkipSegmentRepository.Key(tmdbId, null, null)
            }
            // The length of the copy actually playing: TheIntroDB matches times to cuts of different lengths.
            val timed = SkipSegments.normalize(repository.answerFor(key, duration), duration)
            // Episode mapping not certain: the times may belong to another title or episode, so nothing acts on its own.
            val certain = timed.isNotEmpty() && runCatching { identityCertain(title) }.getOrDefault(false)
            val segments = if (certain) timed else timed.map { it.copy(trusted = false) }
            if (currentTitle.value != title || player.currentMeta.value.identity() != meta.identity()) return@launch
            // End credits that are not trusted never move the episode on: they offer a button instead (see [isEnd]).
            loaded.value = Loaded(segments, SkipSegments.endCredits(segments, duration)?.takeIf { it.trusted }, meta.identity())
            SafeLog.i(TAG, "skip times s=${key.season} e=${key.episode}: ${segments.joinToString { "${it.kind} ${it.startMs / 1000}-${it.endMs / 1000}s" }.ifEmpty { "none" }}")
            SafeLog.i(TAG, "skip times trusted for automatic: ${segments.count { it.trusted }}/${segments.size}")
            if (!certain && timed.isNotEmpty()) SafeLog.i(TAG, "skip identity not certain: button only")
            onPosition(player.position.value)
        }
    }

    /** Season and episode must agree when the player knows them; a film is never an episode. */
    private fun matches(title: SkipTitle, meta: MediaMeta): Boolean =
        if (title.isEpisode) {
            (meta.seasonNumber == null || meta.seasonNumber == title.season) &&
                (meta.episodeNumber == null || meta.episodeNumber == title.episode)
        } else {
            meta.episodeNumber == null
        }

    private fun onPosition(positionMs: Long) {
        val l = loaded.value ?: return
        // A part just skipped stays hidden until the playhead has left it: the seek takes a moment, and the button
        // flashing back for the old position would read as the skip not working.
        val found = l.segments.firstOrNull { positionMs in it }
        if (found != skippedPart) skippedPart = null
        val segment = found?.takeIf { it != skippedPart }
        if (segment != inSegment.value?.first) inSegment.value = segment?.let { it to positionMs }

        if (segment != null && segment !in seen) {
            val isEnd = segment == l.endCredits
            // An automatic skip needs a trusted part, at most AUTO_MAX_MS long, and only ever goes forward and stays
            // inside the file; anything else offers the button and lets the viewer decide.
            val auto = !isEnd && choices.value.modeOf(segment.kind) == SkipMode.AUTO && segment.trusted &&
                segment.endMs - segment.startMs <= SkipSegments.AUTO_MAX_MS &&
                segment.endMs > positionMs && segment.endMs < player.duration.value
            if (auto && SkipPlanner.playedInto(previousMs, positionMs, segment)) {
                seen += segment
                skippedPart = segment
                inSegment.value = null
                player.seekToMs(segment.endMs)
                _skipped.tryEmit(segment.kind)
                previousMs = segment.endMs
                return
            }
            seen += segment
        }

        val next = upNext.value
        if (next != null) {
            // Back before the card (a seek back, the episode watched again): the move-on is armed again.
            if (positionMs < next.cardAtMs) advanced = false
            if (!advanced && SkipPlanner.playedPast(previousMs, positionMs, next.advanceAtMs) &&
                !player.autoNextIsCancelled && player.nav.value.hasNext
            ) {
                advanced = true
                player.next()
            }
        }
        previousMs = positionMs
    }

    /** The button: past the part, to the next episode, or to just before the end the way a natural end gets there. */
    fun skip() {
        val a = active.value ?: return
        val duration = player.duration.value
        when {
            a.action == SkipAction.NEXT_EPISODE -> player.next()
            (a.segment == loaded.value?.endCredits || a.segment.endMs >= duration - FINISH_LEAD_MS) && duration > 0 ->
                player.seekToMs((duration - FINISH_LEAD_MS).coerceAtLeast(a.segment.startMs))
            else -> player.seekToMs(a.segment.endMs)
        }
        seen += a.segment
        skippedPart = a.segment
        inSegment.value = null
    }

    private companion object {
        const val TAG = "GoatTV-Skip"
        /** "Skip credits" with nothing after: land just short of the end, so the file ends as it would have. */
        const val FINISH_LEAD_MS = 1_000L
    }
}
