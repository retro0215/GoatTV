package tv.own.owntv.player

import android.os.SystemClock
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Measurement-only timing for mpv opens and seeks (libmpv upgrade before/after comparison).
 * Logs durations and event names only: never a URL, title, header or credential.
 */
internal object MpvTiming {
    const val TAG = "MpvTiming"

    @Volatile private var openAt = 0L
    @Volatile private var openKind = ""
    @Volatile private var loaded = false
    @Volatile private var started = false
    @Volatile private var seekAt = 0L
    @Volatile private var seq = 0

    fun open(isLive: Boolean) {
        openAt = SystemClock.elapsedRealtime()
        openKind = if (isLive) "live" else "vod"
        loaded = false
        started = false
        seekAt = 0L
        seq++
        SafeLog.i(TAG, "open #$seq kind=$openKind")
    }

    fun seek() {
        seekAt = SystemClock.elapsedRealtime()
    }

    fun event(eventId: Int) {
        val now = SystemClock.elapsedRealtime()
        when (eventId) {
            MPV_EVENT_FILE_LOADED -> if (!loaded && openAt != 0L) {
                loaded = true
                SafeLog.i(TAG, "file_loaded #$seq kind=$openKind ms=${now - openAt}")
            }
            MPV_EVENT_PLAYBACK_RESTART -> when {
                !started && openAt != 0L -> {
                    started = true
                    SafeLog.i(TAG, "first_frame #$seq kind=$openKind ms=${now - openAt}")
                }
                seekAt != 0L -> {
                    SafeLog.i(TAG, "seek_done #$seq kind=$openKind ms=${now - seekAt}")
                    seekAt = 0L
                }
            }
            MPV_EVENT_END_FILE -> if (openAt != 0L && !started) {
                SafeLog.i(TAG, "end_before_start #$seq kind=$openKind ms=${now - openAt} loaded=$loaded")
            }
        }
    }

    private const val MPV_EVENT_END_FILE = 7
    private const val MPV_EVENT_FILE_LOADED = 8
    private const val MPV_EVENT_PLAYBACK_RESTART = 21
}
