package tv.own.owntv.core.sync.work

import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.database.dao.ReminderDao
import tv.own.owntv.core.database.entity.ReminderEntity
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * What happens when a reminder's moment arrives: the 60-second warning, or the automatic tune at the start. One
 * implementation for both triggers: the exact alarm (COMPAT-002, where Android permits one) and the WorkManager job
 * (always scheduled, the fallback when exact alarms are not allowed and after a reboot until the app re-arms them).
 *
 * BUG-041: the tune was emitted to whatever screen was listening and the reminder deleted anyway, so with the app in the
 * background nothing tuned and the reminder was gone. Now the reminder is deleted only once a screen has taken the
 * tune; otherwise it is kept, and the next time the app is opened while the programme is still on, it offers the
 * programme ([ProgramReminders.takeMissedTunes]). The notification's tap opens it directly (BUG-042).
 *
 * Profile isolation: the system notification is posted only for a reminder of the profile now in use, like the
 * in-app banner; another profile's reminder (a parent's, while a Kids profile is on screen) shows no title or channel.
 */
class ReminderFiring(
    private val reminderDao: ReminderDao,
    private val notify: (ReminderEntity) -> Unit,
    /** Whether the reminder belongs to the profile now in use (fails closed: false when unknown). */
    private val belongsToActiveProfile: suspend (ReminderEntity) -> Boolean,
    /** Hands the tune to a listening screen; true only when the screen accepted it (tuned or offered it). */
    private val deliverTune: suspend (ReminderEntity) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class Type(val key: String) {
        WARNING("warning"), AUTOTUNE("autotune");

        companion object {
            fun of(key: String?): Type = entries.firstOrNull { it.key == key } ?: WARNING
        }
    }

    enum class Outcome { NOT_FOUND, EXPIRED, NOTIFIED, SKIPPED_OTHER_PROFILE, TUNED, KEPT_FOR_LATER, ALREADY_HANDLED }

    /**
     * Phase 10G review of COMPAT-002: the exact alarm and the WorkManager job can both run for one moment (normally the
     * first cancels the other, but they can coincide). Firings are serialized, and a moment already handled in this
     * process is not handled again: one warning, one tune. A tune kept for later is not recorded, so a later trigger
     * may still deliver it.
     */
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private val handled = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > MAX_REMEMBERED
    }

    suspend fun fire(type: Type, reminderId: Long, channelId: Long, programStartMs: Long): Outcome = mutex.withLock {
        val key = "${type.key}|$channelId|$programStartMs"
        if (handled.containsKey(key)) return@withLock Outcome.ALREADY_HANDLED
        val outcome = fireOnce(type, reminderId, channelId, programStartMs)
        if (outcome != Outcome.KEPT_FOR_LATER && outcome != Outcome.NOT_FOUND) handled[key] = true
        outcome
    }

    private suspend fun fireOnce(type: Type, reminderId: Long, channelId: Long, programStartMs: Long): Outcome {
        // F3 (v40): one job per programme serves every profile's reminder for it. The reminder of the profile on screen
        // is the one that warns and tunes; the others stay for their own profile (BUG-041 missed tunes).
        val byId = if (reminderId > 0) reminderDao.getById(reminderId) else null
        val slotChannel = byId?.channelId ?: channelId
        val slotStart = byId?.programStartMs ?: programStartMs
        val slot = reminderDao.forSlot(slotChannel, slotStart).ifEmpty { listOfNotNull(byId) }
        if (slot.isEmpty()) return Outcome.NOT_FOUND
        val reminder = slot.firstOrNull { runCatching { belongsToActiveProfile(it) }.getOrDefault(false) } ?: slot.first()

        if (now() > reminder.programStartMs + LATE_LIMIT_MS) {
            slot.forEach { reminderDao.deleteById(it.id) }
            return Outcome.EXPIRED
        }

        return when (type) {
            Type.WARNING -> {
                // The warning never deletes the reminder (its tune is still to come).
                if (runCatching { belongsToActiveProfile(reminder) }.getOrDefault(false)) {
                    notify(reminder)
                    Outcome.NOTIFIED
                } else {
                    Outcome.SKIPPED_OTHER_PROFILE
                }
            }
            Type.AUTOTUNE -> {
                if (deliverTune(reminder)) {
                    reminderDao.deleteById(reminder.id) // only the reminder that tuned; other profiles keep theirs
                    Outcome.TUNED
                } else {
                    SafeLog.d(TAG, "REMINDER_AUTOTUNE_KEPT id=${reminder.id}")
                    Outcome.KEPT_FOR_LATER
                }
            }
        }
    }

    companion object {
        private const val TAG = "REMINDER_WORK"
        /** As before: past 30 minutes after the start a reminder is obsolete and removed. */
        const val LATE_LIMIT_MS = 30 * 60 * 1000L
        private const val MAX_REMEMBERED = 200
    }
}
