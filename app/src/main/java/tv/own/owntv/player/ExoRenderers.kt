package tv.own.owntv.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/**
 * The one place every in-app ExoPlayer's renderers are configured.
 *
 * Three engines build an ExoPlayer — [LivePreviewEngine] (Live TV's default engine),
 * [ExoSubtitleEngine] (VOD / image-subtitle handoff / mpv fallback) and [HeroPreviewEngine] (the
 * home hero). Each used to configure its own, so a decode-path setting could land on one and not the
 * others: the async-queueing workaround below was live-only, and decoder fallback was on none of
 * them. Anything about *how the device decodes* belongs here so it cannot go missing on one engine
 * again. Per-engine concerns (data source, load control, track selector, listeners) stay at the
 * call site, where they legitimately differ.
 */
@UnstableApi
fun ownTVRenderers(
    context: Context,
    /** Pin the audio sink to stereo PCM — "Stereo only", or a session latch tripped by any engine. */
    forceStereo: Boolean,
    /** Software decoders first — "Hardware decoding = Off", or a rescue retry after a blank picture. */
    softwareFirst: Boolean = false,
    /** Diagnostics label for this engine's audio lines ("live", "vod", "ms"); never affects playback. */
    engine: String = "exo",
): OwnTVRenderersFactory =
    OwnTVRenderersFactory(context, forceStereo = forceStereo, engine = engine).apply {
        // Media3 runs MediaCodec asynchronously by default on API 31+, which corrupts (macroblocks)
        // some UHD-HEVC content on Realtek/Amlogic VPUs — the synchronous path is what players like
        // TiviMate use to avoid it. The corruption is a property of the VPU, not of the transport, so
        // a 4K HEVC *file* needs this exactly as much as a 4K HEVC channel does. Content it still
        // can't decode cleanly is handed to mpv (per-channel "force mpv" routing / the VOD fallback).
        forceDisableMediaCodecAsynchronousQueueing()
        // If the chosen decoder fails to initialise or throws while configuring, try the next one the
        // device offers (usually the software decoder) instead of surfacing the error. A free rung on
        // the rescue ladder: without it one bad vendor decoder ends playback outright.
        setEnableDecoderFallback(true)
        if (softwareFirst) {
            // Hardware stays in the list as a backstop — Media3 walks the decoder list in order
            // and falls through on failure, so this can only add a route.
            setMediaCodecSelector { mime, secure, tunneling ->
                DecoderOrder.order(mime, MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling))
            }
        }
    }

/**
 * AUDIO-005: "Hardware decoding" is a VIDEO setting (the picture problems it works around are VPU faults), but
 * the selector above is shared by every MediaCodec renderer, so turning it off also put software AUDIO decoders
 * first (AAC, MP2, decoded Dolby). Nothing in the history asked for that: the selector came from the video
 * blank-picture rescue. With [videoOnly] (GoatTV first) audio keeps Media3's normal order; video is unchanged.
 * Either way hardware stays in the list behind software, and decoder fallback still walks it on failure.
 */
@UnstableApi
object DecoderOrder {
    fun order(
        mime: String,
        decoders: List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo>,
        videoOnly: Boolean = tv.own.owntv.BuildConfig.VIDEO_ONLY_DECODER_ORDER,
    ): List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> =
        if (videoOnly && !androidx.media3.common.MimeTypes.isVideo(mime)) decoders
        else decoders.sortedBy { it.hardwareAccelerated } // false (software) sorts before true
}
