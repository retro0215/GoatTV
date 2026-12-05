package tv.own.owntv.core.util

import android.content.Context
import androidx.core.content.edit

/**
 * BUG-043: limits wrong PIN guesses for every PIN lock (profile PINs, the Customize screen's lock), at the
 * verification layer — every check goes through [verify], whichever dialog asks.
 *
 * Policy:
 *  - The first [FREE_FAILURES] wrong PINs cost nothing (mistyping happens).
 *  - Each wrong PIN after that starts a cooldown: 30 s, then 1 min, 2 min, and 5 min for every further
 *    one ([cooldownAfter]). The cooldown never grows past [MAX_COOLDOWN_MS], so a lock is never permanent.
 *  - During a cooldown the PIN is not checked at all: a guess neither counts nor succeeds.
 *  - A correct PIN clears the lock's record. An hour without a wrong PIN ([FORGET_AFTER_MS]) also starts
 *    the count again, so an old forgotten-PIN episode does not slow down the next single mistake.
 *
 * The record is kept per lock in [Store] (counts and times only — never the PIN), so closing and
 * reopening a dialog, or restarting the app, does not reset it. If the clock is moved back, the wait is
 * capped at [MAX_COOLDOWN_MS] from now rather than left in the future. A 4-digit PIN then takes on average
 * about two weeks of continuous guessing to find, instead of minutes.
 */
class PinAttemptLimiter(
    private val store: Store,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    sealed interface Result {
        /** The PIN is right (or the lock has no PIN). */
        data object Accepted : Result

        /** Wrong PIN. [cooldownMs] > 0 when this failure started a cooldown. */
        data class Rejected(val cooldownMs: Long) : Result

        /** Still cooling down: the PIN was not checked. */
        data class CoolingDown(val remainingMs: Long) : Result
    }

    data class Entry(val failures: Int, val lastFailureAtMs: Long, val lockedUntilMs: Long)

    interface Store {
        fun read(key: String): Entry?
        fun write(key: String, entry: Entry?)
    }

    /** Checks [pin] for the lock [key] with [matches], or refuses without checking while it cools down. */
    @Synchronized
    fun verify(key: String, pin: String, matches: (String) -> Boolean): Result {
        val now = clock()
        val entry = store.read(key)
        val remaining = remaining(key, entry, now)
        if (remaining > 0) return Result.CoolingDown(remaining)
        if (matches(pin)) {
            if (entry != null) store.write(key, null)
            return Result.Accepted
        }
        val failures = if (entry != null && now - entry.lastFailureAtMs in 0 until FORGET_AFTER_MS) entry.failures + 1 else 1
        val cooldown = cooldownAfter(failures)
        store.write(key, Entry(failures, now, now + cooldown))
        return Result.Rejected(cooldown)
    }

    /** How long the lock [key] still refuses guesses; 0 when a PIN may be entered now. */
    @Synchronized
    fun remainingCooldownMs(key: String): Long = remaining(key, store.read(key), clock())

    private fun remaining(key: String, entry: Entry?, now: Long): Long {
        entry ?: return 0L
        val left = entry.lockedUntilMs - now
        if (left <= 0L) return 0L
        if (left > MAX_COOLDOWN_MS) {
            // The clock went back: never wait longer than the longest cooldown from now.
            store.write(key, entry.copy(lastFailureAtMs = now, lockedUntilMs = now + MAX_COOLDOWN_MS))
            return MAX_COOLDOWN_MS
        }
        return left
    }

    companion object {
        const val FREE_FAILURES = 4
        const val MAX_COOLDOWN_MS = 5 * 60_000L
        const val FORGET_AFTER_MS = 60 * 60_000L

        fun cooldownAfter(failures: Int): Long = when {
            failures <= FREE_FAILURES -> 0L
            failures == FREE_FAILURES + 1 -> 30_000L
            failures == FREE_FAILURES + 2 -> 60_000L
            failures == FREE_FAILURES + 3 -> 120_000L
            else -> MAX_COOLDOWN_MS
        }

        /** A profile's PIN — the same record whether the profile gate or Backup asks for it. */
        fun profileKey(profileId: Long): String = PROFILE_PREFIX + profileId

        /** A profile's Customize-screen lock. */
        fun customizeKey(profileId: Long): String = CUSTOMIZE_PREFIX + profileId

        private const val PROFILE_PREFIX = "profile:"
        private const val CUSTOMIZE_PREFIX = "customize:"
    }
}

/** [PinAttemptLimiter.Store] in a private SharedPreferences file (no PIN, only counts and times). */
class SharedPrefsPinAttemptStore(context: Context) : PinAttemptLimiter.Store {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun read(key: String): PinAttemptLimiter.Entry? {
        if (!prefs.contains(key + FAILURES)) return null
        return PinAttemptLimiter.Entry(
            failures = prefs.getInt(key + FAILURES, 0),
            lastFailureAtMs = prefs.getLong(key + LAST_FAILURE, 0L),
            lockedUntilMs = prefs.getLong(key + LOCKED_UNTIL, 0L),
        )
    }

    override fun write(key: String, entry: PinAttemptLimiter.Entry?) {
        prefs.edit {
            if (entry == null) {
                remove(key + FAILURES).remove(key + LAST_FAILURE).remove(key + LOCKED_UNTIL)
            } else {
                putInt(key + FAILURES, entry.failures)
                    .putLong(key + LAST_FAILURE, entry.lastFailureAtMs)
                    .putLong(key + LOCKED_UNTIL, entry.lockedUntilMs)
            }
        }
    }

    private companion object {
        const val FILE = "pin_attempts"
        const val FAILURES = ".failures"
        const val LAST_FAILURE = ".last_failure_at"
        const val LOCKED_UNTIL = ".locked_until"
    }
}
