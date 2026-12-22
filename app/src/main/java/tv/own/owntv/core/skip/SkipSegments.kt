package tv.own.owntv.core.skip

import org.json.JSONObject

/** The parts of a film or episode a viewer may want to skip. */
enum class SkipKind { INTRO, RECAP, CREDITS, PREVIEW }

/**
 * One part as TheIntroDB sent it: either end may be missing (from the start / to the end). [confidence] and
 * [submissions] come with `details=true`; null when the answer did not carry them.
 */
data class RawSkipSegment(
    val kind: SkipKind,
    val startMs: Long?,
    val endMs: Long?,
    val confidence: Double? = null,
    val submissions: Int? = null,
)

/**
 * A whole `/v4/media` answer: the parts plus what it says it describes. [type] is "tv" or "movie"; [season] and
 * [episode] echo an episode lookup; [referenceDurationMs] (`group_duration_ms`) is the length of the copy the times
 * were measured on.
 */
data class SkipAnswer(
    val segments: List<RawSkipSegment>,
    val type: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val referenceDurationMs: Long? = null,
)

/**
 * One part of the playing item, cleaned up by [SkipSegments.normalize]: both ends known, inside the file.
 * [trusted]: well supported by the service and measured on a copy of this length, so an automatic skip may act on it;
 * an untrusted part only ever offers the button.
 */
data class SkipSegment(val kind: SkipKind, val startMs: Long, val endMs: Long, val trusted: Boolean = true) {
    operator fun contains(positionMs: Long): Boolean = positionMs in startMs until endMs
}

/**
 * P2-A: TheIntroDB answers turned into parts the player can act on. Hand-ported from upstream OwnTV_Core 283e783b
 * (core/skip/SkipSegments.kt); behaviour unchanged.
 */
object SkipSegments {

    /** Shorter than this is a mis-timed submission, not a part anyone needs to skip. */
    const val MIN_LENGTH_MS = 3_000L

    /** Credits ending this close to the end of the file run to the end: they are the end credits. */
    const val END_CREDITS_SLACK_MS = 10_000L

    private val KEYS = mapOf(
        "intro" to SkipKind.INTRO,
        "recap" to SkipKind.RECAP,
        "credits" to SkipKind.CREDITS,
        "preview" to SkipKind.PREVIEW,
    )

    /** A part this well supported may be skipped automatically (P2-A hardening, see [normalize]). */
    const val TRUSTED_SUBMISSIONS = 3
    const val TRUSTED_CONFIDENCE = 0.75

    /** Never skip more than this automatically: a longer "intro" is more likely a mistimed submission. */
    const val AUTO_MAX_MS = 8 * 60_000L

    /** The copy playing matches the one the times were measured on within max(this, [DURATION_TOLERANCE_PCT]). */
    const val DURATION_TOLERANCE_MS = 20_000L
    const val DURATION_TOLERANCE_PCT = 2

    /** TheIntroDB `/v4/media` body → raw parts. Unknown fields are ignored; a body that is not JSON gives none. */
    fun parse(body: String): List<RawSkipSegment> = parseAnswer(body).segments

    /** TheIntroDB `/v4/media` body → the whole answer (`tvdb_id` and other unknown fields are ignored). */
    fun parseAnswer(body: String): SkipAnswer {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return SkipAnswer(emptyList())
        val out = ArrayList<RawSkipSegment>()
        for ((key, kind) in KEYS) {
            val arr = root.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += RawSkipSegment(
                    kind, o.longOrNull("start_ms"), o.longOrNull("end_ms"),
                    confidence = if (o.has("confidence") && !o.isNull("confidence")) o.optDouble("confidence").takeIf { !it.isNaN() } else null,
                    submissions = o.longOrNull("submission_count")?.toInt(),
                )
            }
        }
        return SkipAnswer(
            segments = out,
            type = root.optString("type").ifBlank { null },
            season = root.longOrNull("season")?.toInt(),
            episode = root.longOrNull("episode")?.toInt(),
            referenceDurationMs = root.longOrNull("group_duration_ms")?.takeIf { it > 0 },
        )
    }

    private fun JSONObject.longOrNull(name: String): Long? =
        if (!has(name) || isNull(name)) null else optLong(name, -1L).takeIf { it >= 0 }

    /** Whether the copy playing ([durationMs]) is the cut the times were measured on ([referenceMs]). */
    fun durationMatches(referenceMs: Long, durationMs: Long): Boolean =
        kotlin.math.abs(referenceMs - durationMs) <= maxOf(DURATION_TOLERANCE_MS, referenceMs * DURATION_TOLERANCE_PCT / 100)

    private fun wellSupported(r: RawSkipSegment): Boolean =
        (r.submissions ?: 0) >= TRUSTED_SUBMISSIONS || (r.confidence ?: 0.0) >= TRUSTED_CONFIDENCE

    /**
     * Whether a part sits where such a part can be. Intros and recaps start in the first half and are at most a
     * quarter of the file; a preview is at most a tenth; credits at most 30 %. Anything else is a mistimed or
     * misfiled submission and is dropped, so neither the button nor an automatic skip can jump across the story.
     */
    private fun plausible(s: SkipSegment, durationMs: Long): Boolean {
        val length = s.endMs - s.startMs
        return when (s.kind) {
            SkipKind.INTRO, SkipKind.RECAP -> s.startMs < durationMs / 2 && length <= durationMs / 4
            SkipKind.PREVIEW -> length <= durationMs / 10
            SkipKind.CREDITS -> length <= durationMs * 3 / 10
        }
    }

    /**
     * The parts the player can act on, in playing order.
     *
     * A missing start is the start of the file and a missing end is its end. Zero-length entries are how the service
     * records "this episode has none", so they (and anything shorter than [MIN_LENGTH_MS]) are dropped. Credits in
     * the first half that overlap the intro are opening credits timed separately; they fold into that intro, so the
     * viewer sees one "Skip intro" instead of two buttons for the same seconds.
     */
    fun normalize(raw: List<RawSkipSegment>, durationMs: Long): List<SkipSegment> =
        normalize(raw, durationMs, referenceDurationMs = null, checkedAnswer = false)

    /**
     * [normalize] for a whole answer. Times measured on another cut (a reference length that does not match the copy
     * playing: theatrical vs extended, PAL speed-up) are not used at all, since every one of them would land in the
     * wrong place. Automatic skips additionally need a matching reference length and a well supported part
     * ([TRUSTED_SUBMISSIONS] / [TRUSTED_CONFIDENCE]) no longer than [AUTO_MAX_MS].
     */
    fun normalize(answer: SkipAnswer, durationMs: Long): List<SkipSegment> =
        normalize(answer.segments, durationMs, answer.referenceDurationMs, checkedAnswer = true)

    private fun normalize(raw: List<RawSkipSegment>, durationMs: Long, referenceDurationMs: Long?, checkedAnswer: Boolean): List<SkipSegment> {
        if (durationMs <= 0) return emptyList()
        if (referenceDurationMs != null && !durationMatches(referenceDurationMs, durationMs)) return emptyList()
        val lengthVerified = !checkedAnswer || referenceDurationMs != null
        val clean = raw.mapNotNull { r ->
            val start = (r.startMs ?: 0L).coerceIn(0L, durationMs)
            val end = (r.endMs ?: durationMs).coerceIn(0L, durationMs)
            if (end - start < MIN_LENGTH_MS) return@mapNotNull null
            val trusted = !checkedAnswer || (lengthVerified && wellSupported(r) && end - start <= AUTO_MAX_MS)
            SkipSegment(r.kind, start, end, trusted).takeIf { plausible(it, durationMs) }
        }
        var intros = mergeOverlaps(clean.filter { it.kind == SkipKind.INTRO })
        val credits = ArrayList<SkipSegment>()
        for (c in mergeOverlaps(clean.filter { it.kind == SkipKind.CREDITS })) {
            val intro = intros.firstOrNull { c.startMs < durationMs / 2 && c.startMs < it.endMs && it.startMs < c.endMs }
            if (intro == null) {
                credits += c
            } else {
                intros = intros.map {
                    if (it === intro) {
                        SkipSegment(SkipKind.INTRO, minOf(it.startMs, c.startMs), maxOf(it.endMs, c.endMs), it.trusted && c.trusted)
                    } else it
                }
            }
        }
        val others = listOf(SkipKind.RECAP, SkipKind.PREVIEW).flatMap { kind -> mergeOverlaps(clean.filter { it.kind == kind }) }
        return (intros + credits + others).sortedBy { it.startMs }
    }

    /** One kind's entries with overlapping ones joined, so the same seconds never make two buttons. */
    private fun mergeOverlaps(segments: List<SkipSegment>): List<SkipSegment> {
        val out = ArrayList<SkipSegment>()
        for (s in segments.sortedBy { it.startMs }) {
            val last = out.lastOrNull()
            if (last != null && s.startMs <= last.endMs) {
                out[out.size - 1] = last.copy(endMs = maxOf(last.endMs, s.endMs), trusted = last.trusted && s.trusted)
            } else {
                out += s
            }
        }
        return out
    }

    /** The end credits: the last credits that run (nearly) to the end of the file, or null. */
    fun endCredits(segments: List<SkipSegment>, durationMs: Long): SkipSegment? =
        segments.lastOrNull { it.kind == SkipKind.CREDITS }
            ?.takeIf { durationMs > 0 && it.endMs >= durationMs - END_CREDITS_SLACK_MS }
}
