package tv.own.owntv.core.player

import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * BUG-011 / BUG-012 (Phase 10C): where a movie or an episode starts when the customer presses Play or Watch — one
 * rule for Movies and Series, honouring Settings → Resume (Always / Ask / Never).
 *
 * Before, the details rewrite lost it: Movies played the raw saved position whatever the setting ("Ask" never asked,
 * "Never" still resumed) and a finished movie restarted in the credits; Series "Always" started every episode at
 * 0:00, and a watched episode (Mark watched stores 1 ms of 1 ms) prompted "Resume at 0:00".
 *
 *  - No progress, progress for another title, nothing watched yet, or a finished title (the existing 95 % rule,
 *    which the Mark-watched sentinel also meets): start at 0.
 *  - Always → the saved position. Never → 0. Ask → the resume question once at least [ASK_MIN_MS] was watched;
 *    below that, start at 0 (nothing worth asking about).
 *
 * Progress is only read here; nothing is cleared or rewritten.
 */
object ResumeStart {
    /** Below this, "Ask" does not ask: a few seconds in is not a place anyone wants back. */
    const val ASK_MIN_MS = 10_000L

    /** The completion rule Movies, Series and Watch Next already use. */
    const val COMPLETE_FRACTION = 0.95f

    sealed interface Plan {
        data class Play(val startMs: Long) : Plan
        data class Ask(val positionMs: Long) : Plan
    }

    fun isCompleted(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0 && positionMs >= (durationMs * COMPLETE_FRACTION).toLong()

    /** The plan for [itemId] from its saved [progress] (which must belong to that title, or it is ignored). */
    fun plan(mode: SettingsRepository.ResumeMode, itemId: Long, progress: PlaybackProgressEntity?): Plan {
        val p = progress?.takeIf { it.itemId == itemId } ?: return Plan.Play(0)
        if (isCompleted(p.positionMs, p.durationMs)) return Plan.Play(0)
        return forPosition(mode, p.positionMs)
    }

    /** Apply the Resume setting to an unfinished [positionMs] (for example a version picker's own start point). */
    fun forPosition(mode: SettingsRepository.ResumeMode, positionMs: Long): Plan {
        if (positionMs <= 0) return Plan.Play(0)
        return when (mode) {
            SettingsRepository.ResumeMode.AUTO -> Plan.Play(positionMs)
            SettingsRepository.ResumeMode.NEVER -> Plan.Play(0)
            SettingsRepository.ResumeMode.ASK -> if (positionMs >= ASK_MIN_MS) Plan.Ask(positionMs) else Plan.Play(0)
        }
    }
}
