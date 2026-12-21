package tv.own.owntv.player

/**
 * WPF-D2 (onn validation, 21 Dec 2026): mpv's direct output (`vo=mediacodec_embed`) shows hardware frames only. When
 * the device's MediaCodec decoder refuses to start for a codec, mpv decodes in software and the direct output stays
 * black; the decode watchdog only noticed after 4 s, retried the same refused decoder twice with back-off, then tried
 * the copy rung (the same decoder again) before software: about 30 s for an MPEG-4 part 2 film on the onn.
 *
 * This reads FFmpeg's own refusal line ("<codec>_mediacodec: MediaCodec 0x… failed to start") so the player can open
 * the item in software at once. It is per codec and per device (it acts only when THIS device refused THIS codec) and
 * never turns hardware decoding off for anything else. The mainstream codecs in [KEEP_RETRY_LADDER] keep the existing
 * ladder: their decoder is often only briefly busy (cold boot, another app), and above 1080p software is no option.
 */
internal object HwdecRefusal {
    private val START_FAILED = Regex("""^(\w+)_mediacodec: MediaCodec 0x[0-9a-fA-F]+ failed to start""")

    /** Codecs whose refusal still goes through the retry ladder (busy decoders, 4K). */
    internal val KEEP_RETRY_LADDER = setOf("h264", "hevc", "vp9", "av1")

    /** The codec FFmpeg says the hardware decoder refused to start, from one mpv log line; null for any other line. */
    fun refusedCodec(prefix: String, level: Int, text: String): String? {
        if (level > 20 /* error or worse */) return null
        if (!prefix.trim().trimEnd(':').equals("ffmpeg/video", ignoreCase = true)) return null
        return START_FAILED.find(text.trim())?.groupValues?.get(1)?.lowercase()
    }

    /** True when a refusal of [codec] should open the item in software at once instead of retrying the hardware. */
    fun straightToSoftware(codec: String): Boolean = codec.lowercase() !in KEEP_RETRY_LADDER
}
