package tv.own.owntv.di

import org.koin.android.ext.koin.androidContext
import kotlinx.coroutines.flow.map
import org.koin.dsl.module
import tv.own.owntv.player.HeroPreviewEngine
import tv.own.owntv.player.LivePreviewEngine
import tv.own.owntv.player.OwnTVPlayer

/** App-wide libmpv player. */
val playerModule = module {
    // Tails own-process logcat for MediaCodec/AudioTrack errors the engines can't expose.
    single { tv.own.owntv.player.PlayerDiagnostics() }
    // Playback reliability: the one owner of "keep the screen on while something plays" (MainActivity writes the
    // window flag from it; engines attach below). A profile change cancels any handoff grace; its history mirrors into the live ring.
    single {
        tv.own.owntv.player.PlaybackSessionLog.mirror = { line -> tv.own.owntv.player.LiveDiagnosticsLog.event(line) }
        tv.own.owntv.player.PlaybackKeepAwake().also { keepAwake ->
            get<tv.own.owntv.core.profiles.ProfileTransitions>().onChange(null, clear = keepAwake::profileTransition)
        }
    }
    // Smart Device Diagnostics: counts re-buffering and reconnects of what is watched, in memory only. The detailed
    // readout is taken only while Ask AI is open to this customer. A profile change forgets it.
    single {
        tv.own.owntv.player.PlaybackHealth(sampling = { tv.own.owntv.features.askai.AskAiAccess.current?.open?.value == true }).also { health ->
            tv.own.owntv.player.PlaybackHealth.instance = health
            get<tv.own.owntv.core.profiles.ProfileTransitions>().onChange(null, clear = health::forget)
        }
    }
    // Per-item VOD engine pins made with the player's gear toggle (VOD counterpart of ForceMpvStore).
    single { tv.own.owntv.core.player.VodEngineStore(androidContext()) }
    // context, settings, connectivity, streamingHttp (ExoPlayer image-sub handoff), diagnostics,
    // proxyHolder, vodEngineStore, localeStore, playbackPrefs (per-item zoom/volume)
    // Each app-wide engine attaches to the keep-awake policy when it is created, not from a screen.
    // ANR-001: and records that it exists, so the Activity's lifecycle hooks reach it without creating it.
    // PLAY-KEEPAWAKE-001: a Live failure (either engine) may be followed by the ViewModel's automatic fallback, so it
    // keeps the handoff grace until the ViewModel starts the handoff or gives up; a VOD failure releases at once.
    single {
        OwnTVPlayer(androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), seriesAudio = get()).also { p ->
            get<tv.own.owntv.player.PlaybackKeepAwake>().attach("player", p.isPlaying, p.buffering, p.error, p.hasMedia, p.pausedByUser, p.position, failureMayHandOff = { p.isLiveContent }, stallIsBuffering = { p.isLiveContent })
            get<tv.own.owntv.player.PlaybackHealth>().attach(
                kotlinx.coroutines.MainScope(), "player", p.isPlaying, p.buffering, p.error, p.errorInfo, p.hasMedia,
                item = p.currentMeta.map { tv.own.owntv.player.PlaybackHealth.itemOf(it) }, live = { p.isLiveContent },
                started = kotlinx.coroutines.flow.combine(p.mediaStarted, p.exoActiveState) { mpv, exo -> mpv || exo },
                read = { tv.own.owntv.player.PlaybackReadout.of(p.streamInfo(), p.audioCount.value) },
            )
            tv.own.owntv.player.PlaybackEngineInstances.created(p)
        }
    }
    // ExoPlayer engine for the fast Live preview pane (mpv stays the full/fullscreen player).
    // context, streamingHttp, diagnostics, settings, connectivity (auto-resume when the network
    // returns), playbackPrefs (per-channel zoom/volume)
    single {
        LivePreviewEngine(androidContext(), get(), get(), get(), get(), get()).also { e ->
            get<tv.own.owntv.player.PlaybackKeepAwake>().attach("live", e.isPlaying, e.buffering, e.error, e.hasMedia, e.pausedByUser, failureMayHandOff = { true }, stallIsBuffering = { true })
            get<tv.own.owntv.player.PlaybackHealth>().attach(
                kotlinx.coroutines.MainScope(), "live", e.isPlaying, e.buffering, e.error, e.errorInfo, e.hasMedia,
                item = e.currentMeta.map { tv.own.owntv.player.PlaybackHealth.itemOf(it) }, live = { true },
                read = { tv.own.owntv.player.PlaybackReadout.of(e.streamInfo(), e.audioCount.value) },
            )
            tv.own.owntv.player.PlaybackEngineInstances.created(e)
        }
    }
    // Muted ExoPlayer engine for the Home hero preview. The last argument lets it ask whether mpv is
    // already streaming, so a one-session provider isn't locked out by the hero preview (F19d).
    // Resolved lazily inside the lambda to keep this free of a construction-order dependency.
    // BUG-009: the live preview engine counts too — it can hold the account's one stream as well.
    single {
        HeroPreviewEngine(androidContext(), get(), get(), streamInUse = { get<OwnTVPlayer>().hasActiveStream || get<LivePreviewEngine>().currentUrl != null })
            .also { tv.own.owntv.player.PlaybackEngineInstances.created(it) }
    }
    // P2-A Skip intros and credits. Created only when a HUD asks for it, which only builds with THEINTRODB_SKIP do;
    // lookups go from this device to TheIntroDB (no GoatTV server) and answers stay in memory.
    single {
        val client = tv.own.owntv.core.skip.TheIntroDbClient(get<okhttp3.OkHttpClient>())
        val repository = tv.own.owntv.core.skip.SkipSegmentRepository(lookup = { key, durationMs ->
            client.media(key.tmdbId, key.season, key.episode, durationMs)
        })
        val settings = get<tv.own.owntv.features.settings.data.SettingsRepository>()
        val titles = get<tv.own.owntv.core.subtitles.SubtitleController>().current.map { ctx ->
            ctx?.let { tv.own.owntv.player.SkipTitle(it.contentKey, it.tmdbId, it.isEpisode, it.season, it.episode, it.metadataKey) }
        }
        val metadata = get<tv.own.owntv.core.metadata.MetadataRepository>()
        tv.own.owntv.player.SkipSegmentController(
            get<OwnTVPlayer>().skipPlayback, titles, repository, settings.skipChoices, settings.autoPlayNext,
            identityCertain = { t ->
                val key = t.metadataKey
                val id = t.tmdbId
                key != null && id != null && metadata.skipIdentityCertain(key, id, t.season.takeIf { t.isEpisode }, t.episode.takeIf { t.isEpisode })
            },
        )
    }
    // Audio focus (duck-don't-pause) + the system MediaSession, driven by whichever engine is playing.
    // Phase 10N: a profile change takes the player out of it at once, with its title and the remote's media keys,
    // whether or not the shell is on screen. The shell attaches the next player as usual.
    single {
        tv.own.owntv.player.PlaybackSession(androidContext()).also { session ->
            get<tv.own.owntv.core.profiles.ProfileTransitions>().onChange(scope = null) { session.attach(null) }
        }
    }
}
