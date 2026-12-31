package tv.own.owntv.features.rooms

import android.content.Context
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import tv.own.owntv.core.drm.DrmConfig
import tv.own.owntv.core.drm.toMediaDrmConfiguration
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.core.network.StreamingHttpClient
import tv.own.owntv.player.ownTVRenderers
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * One Media3 player for a room ([RoomPlayback] decides when one exists). It takes audio focus while it plays — the
 * same as the focused Multiscreen tile — so another app's sound pauses it and releasing it gives focus back.
 */
@UnstableApi
class RoomExoEngine(
    private val context: Context,
    private val streamingHttp: StreamingHttpClient,
) : RoomPlayback.Player {
    private var player: ExoPlayer? = null
    private var surface: Surface? = null

    private val listener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            SafeLog.w(TAG, "Room Exo error: ${error.errorCodeName}", error)
        }
    }

    override fun setSurface(surface: Surface?) {
        this.surface = surface
        if (surface != null) player?.setVideoSurface(surface) else player?.clearVideoSurface()
    }

    override fun start(request: RoomPlayback.Request) {
        release() // never two players
        val headersMap = request.headers
        val effectiveUa = StreamHeaders.userAgentOf(headersMap) ?: request.userAgent?.takeIf { it.isNotBlank() } ?: HttpClient.DEFAULT_USER_AGENT
        val requestHeaders = headersMap.filterKeys { !it.equals("User-Agent", ignoreCase = true) }

        val dataSourceFactory = OkHttpDataSource.Factory(streamingHttp.client)
            .setUserAgent(effectiveUa)
            .setDefaultRequestProperties(requestHeaders)

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val mediaItemBuilder = MediaItem.Builder().setUri(request.url)
        request.drmConfig?.let { drm ->
            val decodedDrm = DrmConfig.decode(drm)
            decodedDrm?.let { d ->
                mediaItemBuilder.setDrmConfiguration(d.toMediaDrmConfiguration(multiSession = true))
            }
        }

        val audioAttributes = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val p = ExoPlayer.Builder(context)
            .setRenderersFactory(ownTVRenderers(context, forceStereo = true))
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, true)
            .build().apply {
                addListener(listener)
            }
        player = p
        surface?.let { p.setVideoSurface(it) }
        p.setMediaItem(mediaItemBuilder.build())
        p.prepare()
        p.playWhenReady = true
    }

    override fun release() {
        player?.run {
            removeListener(listener)
            release()
        }
        player = null
    }

    companion object {
        private const val TAG = "RoomExoEngine"
    }
}
