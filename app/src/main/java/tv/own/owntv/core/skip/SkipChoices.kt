package tv.own.owntv.core.skip

/** P2-A: what happens when a part plays. Names are what settings store. */
enum class SkipMode {
    OFF, BUTTON, AUTO;

    /** The next mode in the settings chip's cycle: Off → Button → Automatic → Off. */
    fun next(): SkipMode = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = BUTTON
        fun fromName(name: String?): SkipMode = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/**
 * How long the skip button stays on screen once the playhead enters a part: its first [firstMs], or the whole part
 * when [firstMs] is null.
 */
enum class SkipButtonShow(val firstMs: Long?) {
    START(10_000L), START_30(30_000L), WHOLE(null);

    /** Whether the button still shows [msInside] after the playhead entered the part. */
    fun showsAt(msInside: Long): Boolean = firstMs == null || msInside < firstMs

    fun next(): SkipButtonShow = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = START
        fun fromName(name: String?): SkipButtonShow = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/** The customer's "Skip intros and credits" settings (per device, like Autoplay next). */
data class SkipChoices(
    val intro: SkipMode = SkipMode.DEFAULT,
    val recap: SkipMode = SkipMode.DEFAULT,
    val credits: SkipMode = SkipMode.DEFAULT,
    val preview: SkipMode = SkipMode.DEFAULT,
    val buttonShow: SkipButtonShow = SkipButtonShow.DEFAULT,
) {
    fun modeOf(kind: SkipKind): SkipMode = when (kind) {
        SkipKind.INTRO -> intro
        SkipKind.RECAP -> recap
        SkipKind.CREDITS -> credits
        SkipKind.PREVIEW -> preview
    }

    /** Every part off: no lookup is made at all, so nothing leaves the device. */
    val allOff: Boolean get() = SkipKind.entries.all { modeOf(it) == SkipMode.OFF }
}
