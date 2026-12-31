package tv.own.owntv.features.multiscreen

import androidx.media3.common.PlaybackException
import tv.own.owntv.player.LiveStreamQuirks

/**
 * BUG-020 / BUG-021: what a Multiscreen tile does after a playback error. Pure: [MultiscreenState] carries the
 * steps out on the tile's own player.
 *
 * Before, an error only put an overlay on the tile, with a Retry button the D-pad could not reach (OK opened
 * fullscreen), and none of the main Live engine's cheap recoveries ran, so a channel that plays in Live after a
 * silent fallback stayed dead in a tile. Now, per tile and bounded:
 *  - HTTP 458 / 509 (the account's session limit): wait once for the provider to free the session, then report
 *    "connection limit reached" instead of a raw error. Only these two say so: a 403 can as well mean an expired
 *    account or another refusal, so it is never presented as the connection limit (Phase 10F review);
 *  - 403 / 503 on the default identity: retry once under [tv.own.owntv.core.network.HttpClient.FALLBACK_USER_AGENT]
 *    (never when the playlist or channel sets its own User-Agent: that is the customer's choice);
 *  - a `.ts` answered with a playlist (the provider redirects to HLS): retry the same URL as HLS, once;
 *  - a genuine format failure: try the `.ts` / `.m3u8` sibling once ([LiveStreamQuirks.alternateFormatUrl]);
 *  - a network drop, a timeout, a server error or "behind the live window": up to [MAX_TRANSIENT_RETRIES] reloads
 *    from the live edge after 2, 4 and 8 seconds. The budget is BUG-008's [tv.own.owntv.player.LiveReconnectBudget]:
 *    it is forgiven only after a minute of healthy playback, so a stream that connects and drops again at once is
 *    reloaded at most [MAX_TRANSIENT_RETRIES] times, not forever (Phase 10F review);
 *  - a decoder failure (WP-C, OwnTV 5.2.3 audit, from OwnTV Core 456339ac): when the device says it is out of decoder
 *    instances or codec resources ([isDecoderExhausted]) the tile shows [Failure.CAPACITY] at once (another reload
 *    would fight the other tiles for the same decoder); any other decoder failure gets ONE restart on a fresh decoder
 *    ([Step.Reload.restart]) before [Failure.DECODER], so a passing glitch comes back without a manual Retry.
 * A refusal (403, 429 and the session statuses) never triggers the format swap: a different extension cannot
 * answer the account. A manual Retry (OK on the failed tile, or the HUD) starts the ladder again.
 *
 * Phase 10O Stage 6B-1: a tile can also fail without any error (MULTISCREEN-4TILE-FREEZE-001): [onHealth] takes the
 * verdicts of [TileHealthMonitor]. A frozen picture first gets one restart of the tile's decoder and stream at once
 * ([Step.Reload.restart]); a picture that freezes again, a stalled buffer or an ended stream use the same transient
 * budget (2, 4, 8 s); once it is spent the tile shows [Failure.CAPACITY] (the picture kept failing: the box is likely
 * running more streams than it can) or [Failure.NETWORK] (the stream kept failing). The budget and the restart are
 * given back only after a minute of playback that really drew frames ([noteHealth]), not after a minute of a READY
 * player that showed nothing.
 */
class MultiscreenTileRecovery(
    private val originalUrl: String,
    /** The playlist or the channel sets its own User-Agent: never replaced. */
    private val customUserAgent: Boolean,
    /** A playlist-wide lesson from Live TV: this panel refuses the default identity. */
    startOnFallbackUserAgent: Boolean = false,
    /** A playlist-wide lesson from Live TV: this panel answers `.ts` with an HLS playlist. */
    startAsHls: Boolean = false,
    /** A monotonic clock (elapsed time), for the healthy-playback minute. */
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    enum class Failure { CONNECTION_LIMIT, DECODER, NETWORK, CHANNEL, CAPACITY }

    sealed interface Step {
        /**
         * Load [url] again (from the live edge) after [delayMs]. [restart]: the player is stopped first, which releases
         * its decoder (Media3 resets the renderers on stop), so the reload starts on a new decoder.
         */
        data class Reload(val url: String, val asHls: Boolean, val fallbackUserAgent: Boolean, val delayMs: Long, val restart: Boolean = false) : Step
        data class Fail(val failure: Failure) : Step
    }

    private val learnedFallbackUa = startOnFallbackUserAgent && !customUserAgent
    private val learnedHls = startAsHls

    var url: String = originalUrl
        private set
    var asHls: Boolean = learnedHls
        private set
    var fallbackUserAgent: Boolean = learnedFallbackUa
        private set

    private var sessionWaitDone = false
    private var uaRetryDone = learnedFallbackUa
    private var hlsRetryDone = false
    private var formatRetryDone = false
    private val transientBudget = tv.own.owntv.player.LiveReconnectBudget(MAX_TRANSIENT_RETRIES)
    /** When the tile last started playing; null while it is not playing. */
    private var playingSinceMs: Long? = null
    /** 6B-1: the one decoder restart a frozen picture gets before the budget is used. */
    private var restartDone = false
    /** 6B-1: the last health trouble was the picture (frozen / starved / overloaded), not the stream. */
    private var pictureTrouble = false
    /** 6B-1: start of the current run of polls that drew frames; null while not healthy. */
    private var drawingSinceMs: Long? = null
    /** WP-C: the one fresh-decoder restart a (non-exhausted) decoder failure gets. */
    private var decoderRetryDone = false

    /**
     * The tile plays. Nothing is refilled yet: the budget and the session wait are forgiven only once it has played
     * for [tv.own.owntv.player.LiveReconnectBudget.HEALTHY_MS] (checked when the next error arrives).
     */
    fun onPlaying() {
        val at = now()
        playingSinceMs = at
        transientBudget.noteProgress(at, pictureOk = true)
    }

    /** At an error: forgive past failures only after a healthy minute; the error itself ends the healthy run. */
    private fun settleHealth() {
        val since = playingSinceMs
        val at = now()
        if (since != null && at - since >= tv.own.owntv.player.LiveReconnectBudget.HEALTHY_MS) sessionWaitDone = false
        if (since != null) transientBudget.noteProgress(at, pictureOk = true)
        transientBudget.noteUnhealthy()
        playingSinceMs = null
    }

    /**
     * 6B-1: one health poll of the playing tile. [drawing]: READY and drawing frames (or no video to wait for). After
     * [tv.own.owntv.player.LiveReconnectBudget.HEALTHY_MS] of drawing in a row the past trouble is forgiven: the budget,
     * the decoder restart and the session wait. A poll that drew nothing breaks the run.
     */
    internal fun noteHealth(atMs: Long, drawing: Boolean) {
        if (!drawing) {
            drawingSinceMs = null
            transientBudget.noteUnhealthy()
            return
        }
        val since = drawingSinceMs ?: atMs.also { drawingSinceMs = it }
        transientBudget.noteProgress(atMs, pictureOk = true)
        if (atMs - since >= tv.own.owntv.player.LiveReconnectBudget.HEALTHY_MS) {
            restartDone = false
            decoderRetryDone = false
            pictureTrouble = false
            sessionWaitDone = false
        }
    }

    /** 6B-1: the next step after a [TileHealthMonitor] verdict (no error was raised). */
    internal fun onHealth(verdict: TileHealthMonitor.Verdict): Step {
        drawingSinceMs = null
        playingSinceMs = null
        transientBudget.noteUnhealthy()
        val picture = verdict.isPicture
        if (picture) {
            pictureTrouble = true
            if (!restartDone) {
                restartDone = true
                return reload(0, restart = true)
            }
        }
        val attempt = transientBudget.used
        if (transientBudget.tryConsume()) return reload(FIRST_BACKOFF_MS shl attempt, restart = true)
        return Step.Fail(if (pictureTrouble) Failure.CAPACITY else Failure.NETWORK)
    }

    /** OK on a failed tile, or the HUD's Retry: the whole ladder again, from the channel's own address. */
    fun manualRetry(): Step.Reload {
        url = originalUrl
        asHls = learnedHls
        fallbackUserAgent = learnedFallbackUa || (fallbackUserAgent && uaRetryDone)
        sessionWaitDone = false
        hlsRetryDone = false
        formatRetryDone = false
        transientBudget.reset()
        playingSinceMs = null
        restartDone = false
        decoderRetryDone = false
        pictureTrouble = false
        drawingSinceMs = null
        return reload(0)
    }

    /** The next step after an error. */
    fun onError(errorCode: Int, httpStatus: Int?, decoderExhausted: Boolean = false): Step {
        settleHealth()
        if (errorCode in DECODER_ERRORS) {
            if (decoderExhausted) return Step.Fail(Failure.CAPACITY)
            if (!decoderRetryDone) {
                decoderRetryDone = true
                return reload(0, restart = true)
            }
            return Step.Fail(Failure.DECODER)
        }
        if (httpStatus != null && (LiveStreamQuirks.isSessionLimit(httpStatus) || httpStatus == HTTP_BANDWIDTH_LIMIT)) {
            if (!sessionWaitDone) {
                sessionWaitDone = true
                return reload(SESSION_RELEASE_MS)
            }
            return Step.Fail(Failure.CONNECTION_LIMIT)
        }
        if (httpStatus != null && LiveStreamQuirks.isIdentityRefusal(httpStatus) && !customUserAgent && !uaRetryDone) {
            uaRetryDone = true
            fallbackUserAgent = true
            return reload(0)
        }
        // A 403 is ambiguous (expired account, region, a refused identity, sometimes the limit): never "limit".
        if (httpStatus == 403) return Step.Fail(Failure.CHANNEL)
        if (errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED && !asHls && !hlsRetryDone &&
            !LiveStreamQuirks.isExplicitHlsUrl(url)
        ) {
            hlsRetryDone = true
            asHls = true
            return reload(0)
        }
        if (isFormatFailure(errorCode, httpStatus) && !formatRetryDone) {
            formatRetryDone = true
            val alt = LiveStreamQuirks.alternateFormatUrl(url)?.takeIf { it != url }
            if (alt != null) {
                url = alt
                asHls = LiveStreamQuirks.isExplicitHlsUrl(alt)
                return reload(0)
            }
        }
        if (isTransient(errorCode, httpStatus)) {
            val attempt = transientBudget.used
            if (transientBudget.tryConsume()) return reload(FIRST_BACKOFF_MS shl attempt)
            return Step.Fail(Failure.NETWORK)
        }
        return Step.Fail(Failure.CHANNEL)
    }

    private fun reload(delayMs: Long, restart: Boolean = false) = Step.Reload(url, asHls, fallbackUserAgent, delayMs, restart)

    private fun isFormatFailure(code: Int, http: Int?): Boolean {
        if (http != null && LiveStreamQuirks.isRequestRefusal(http)) return false
        return when (code) {
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            -> true
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> http == 404 || http == 415
            else -> false
        }
    }

    private fun isTransient(code: Int, http: Int?): Boolean = when (code) {
        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_UNSPECIFIED,
        -> true
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> http == null || http == 429 || http >= 500
        else -> false
    }

    companion object {
        const val MAX_TRANSIENT_RETRIES = 3
        const val FIRST_BACKOFF_MS = 2_000L
        /** The same wait Live TV gives a provider to free the account's session. */
        const val SESSION_RELEASE_MS = 3_000L
        /** Some panels answer the account's bandwidth/connection cap with 509. */
        const val HTTP_BANDWIDTH_LIMIT = 509
        private val DECODER_ERRORS = setOf(
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        )

        /** How far down a cause chain to read when deciding a decoder-init failure's real reason. */
        private const val MAX_CAUSE_DEPTH = 6

        /** Vendor phrases (MediaCodec diagnostic info / messages) for "no decoder instance or codec memory left". */
        private const val PHRASE_INSUFFICIENT = "insufficient resource"
        private const val PHRASE_RECLAIM = "reclaim"
        internal val DECODER_EXHAUSTED_PHRASES = listOf("no more instances", PHRASE_INSUFFICIENT, "error 0xfffffff4", PHRASE_RECLAIM)

        /**
         * WP-C: the decoder could not be created because the device has none left (every instance or its codec memory is
         * held by the other tiles), as opposed to a decoder that merely broke. Only init/query failures qualify; the
         * texts are each cause's MediaCodec diagnostic info or message, nearest first.
         */
        internal fun isDecoderExhausted(errorCode: Int, causeTexts: List<String>): Boolean {
            if (errorCode != PlaybackException.ERROR_CODE_DECODER_INIT_FAILED &&
                errorCode != PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
            ) return false
            val text = causeTexts.take(MAX_CAUSE_DEPTH).joinToString(" ").lowercase().replace('_', ' ')
            return DECODER_EXHAUSTED_PHRASES.any { it in text }
        }

        /** The cause texts [isDecoderExhausted] reads, from a real error (never logged: they can name the device's codecs). */
        internal fun causeTextsOf(error: PlaybackException): List<String> =
            generateSequence(error.cause) { it.cause }.take(MAX_CAUSE_DEPTH).mapNotNull { cause ->
                val codec = cause as? android.media.MediaCodec.CodecException
                // MediaCodec's own codes (API 23): out of resources (1100) or reclaimed by the resource manager (1101).
                when (codec?.errorCode) {
                    CODEC_ERROR_INSUFFICIENT_RESOURCE -> PHRASE_INSUFFICIENT
                    CODEC_ERROR_RECLAIMED -> PHRASE_RECLAIM
                    else -> codec?.diagnosticInfo ?: cause.message
                }
            }.toList()

        /** [android.media.MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE] / [ERROR_RECLAIMED], as values (API 23). */
        private const val CODEC_ERROR_INSUFFICIENT_RESOURCE = 1100
        private const val CODEC_ERROR_RECLAIMED = 1101
    }
}

/**
 * BUG-019: how many streams a playlist's account allows at a time ([tv.own.owntv.core.database.entity.SourceEntity.maxConnections],
 * read at sync; 0 = unknown or unlimited), counted against the tiles already showing that playlist.
 *
 * Every tile counts, parked (behind fullscreen or in the background) and failed ones too: each comes back on its own
 * connection, so the count is what the account will be asked for. A replaced tile frees its slot. Live TV and Sports
 * previews are stopped when Multiscreen opens, so tiles are the app's only streams here. Not counted: other devices on
 * the same subscription (nothing on this device can see them), and a limit changed at the provider since the last
 * playlist sync (the stored value is used until the next sync; 0 = unknown never blocks).
 */
object MultiscreenConnections {
    /** True when putting [candidate] on screen (in place of [replacing], if any) would exceed its playlist's limit. */
    fun wouldExceed(tiles: List<tv.own.owntv.core.database.entity.ChannelEntity>, candidate: tv.own.owntv.core.database.entity.ChannelEntity,
                    replacing: tv.own.owntv.core.database.entity.ChannelEntity?, limitOf: (Long) -> Int): Boolean {
        val limit = limitOf(candidate.sourceId)
        if (limit <= 0) return false
        if (tiles.any { it.id == candidate.id }) return false // already on screen: nothing new is opened
        val others = tiles.count { it.sourceId == candidate.sourceId && it.id != replacing?.id }
        return others + 1 > limit
    }
}
