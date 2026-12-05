package tv.own.owntv.features.multiscreen

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * PERF-002: how much each Multiscreen tile buffers.
 *
 * The constrained (smaller) buffers were chosen for the onn, but were applied only when the model name
 * contained "onn.". Every other low-memory box (Fire TV Stick Lite, Chromecast HD and similar) got four
 * players with the full 5–10 s heap buffers. A device now counts as constrained by the same test the
 * player's own memory budget uses ([tv.own.owntv.player.PlayerBudget]): the platform's low-RAM flag or
 * under 3 GB of RAM. The onn match is kept, so the onn behaves exactly as before. Nothing here touches
 * the video itself: resolution, decoder choice and the number of tiles are unchanged.
 */
internal object MultiscreenBufferPolicy {
    data class Buffers(
        val minBufferMs: Int,
        val maxBufferMs: Int,
        val bufferForPlaybackMs: Int,
        val bufferForPlaybackAfterRebufferMs: Int,
        val constrained: Boolean,
    )

    /** The 3 GB line PlayerBudget draws between TV-class and larger devices. */
    const val CONSTRAINED_TOTAL_MEM_BYTES = 3L * 1024 * 1024 * 1024

    fun constrained(model: String, lowRamDevice: Boolean, totalMemBytes: Long): Boolean =
        model.contains("onn.", ignoreCase = true) ||
            lowRamDevice ||
            (totalMemBytes in 1 until CONSTRAINED_TOTAL_MEM_BYTES)

    fun buffers(constrained: Boolean): Buffers =
        if (constrained) Buffers(2_500, 5_000, 1_000, 1_500, constrained = true)
        else Buffers(5_000, 10_000, 1_500, 2_000, constrained = false)

    fun forDevice(context: Context): Buffers {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val totalMem = am?.let { runCatching { ActivityManager.MemoryInfo().also(it::getMemoryInfo).totalMem }.getOrNull() } ?: 0L
        return buffers(constrained(Build.MODEL.orEmpty(), am?.isLowRamDevice == true, totalMem))
    }
}
