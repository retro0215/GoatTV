package tv.own.owntv.core.content

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.util.Pin
import tv.own.owntv.core.util.PinAttemptLimiter

/**
 * Phase 10O Stage 6A (KIDS-SETTINGS-ACCESS-001): who may run a shared or administrative action. Every such action
 * handler asks this guard right before it changes anything, so hiding a Settings row is never the only protection.
 *
 * Policy:
 *  - A known, non-Kids active profile may run every [Action].
 *  - A Kids profile may not, with one exception: [Action.CUSTOMIZE_PIN] (its own Customize lock) is allowed once a
 *    parent has entered the PIN of a PIN-protected non-Kids profile through [unlockWithParentPin]. That grant is used
 *    once, lapses after [GRANT_TTL_MS] and is void as soon as another profile becomes active. A household without any
 *    parent PIN has no way to prove a parent is present, so the Kids profile is refused (a parent can switch to their
 *    own profile instead).
 *  - Anything that cannot be established (no active profile, unreadable profiles) is refused.
 *
 * Kids keep everything that only affects how they watch (subtitles, startup screen, their own history, their own
 * hides); see [Action] for what counts as shared.
 */
class ParentAccessGuard(
    private val profileDao: ProfileDao,
    private val activeProfileId: Flow<Long>,
    private val pinLimiter: PinAttemptLimiter? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Shared or administrative actions. Each one changes something every profile on the device relies on. */
    enum class Action {
        /** Add, edit, re-sync, cancel, delete or choose the default playlist; playlist refresh and buffering options. */
        PLAYLISTS,

        /** Add, edit, re-sync or delete a guide feed; the guide time offset and refresh. */
        GUIDE_FEEDS,

        /** Resets that clear what every profile saved (series audio memory, saved player choices, zoom, volume). */
        GLOBAL_RESET,

        /** Proxy, DNS, metadata/subtitle service keys and servers, external players, downloads folder, launcher rows. */
        GLOBAL_SETTINGS,

        /** Export or restore a backup (an export carries every profile's data). */
        BACKUP,

        /** Set, change or remove the active profile's Customize PIN lock. */
        CUSTOMIZE_PIN,
    }

    enum class Denial {
        /** The active profile cannot be established. */
        NO_ACTIVE_PROFILE,

        /** A Kids profile is active and the action is parent-only. */
        KIDS_PROFILE,

        /** A Kids profile may do this only after a parent PIN, and none was entered for this change. */
        PARENT_PIN_REQUIRED,

        /** A Kids profile may do this only after a parent PIN, but no parent profile has a PIN. */
        NO_PARENT_PIN,
    }

    sealed interface Decision {
        data object Allowed : Decision
        data class Denied(val reason: Denial) : Decision
    }

    sealed interface UnlockResult {
        data object Unlocked : UnlockResult
        data class Refused(val pin: PinAttemptLimiter.Result) : UnlockResult
        data class NotAvailable(val reason: Denial) : UnlockResult
    }

    private data class Grant(val actorId: Long, val action: Action, val expiresAtMs: Long)

    private val grants = mutableListOf<Grant>()

    /**
     * What the screen may offer (nothing is used up). For a Kids profile and [Action.CUSTOMIZE_PIN] this says
     * whether a parent PIN is still needed.
     */
    suspend fun check(action: Action): Decision = decide(action, consume = false)

    /** The final check right before [action] runs. A parent-PIN grant is used up here. */
    suspend fun authorize(action: Action): Decision = decide(action, consume = true)

    /** Whether some non-Kids profile has a PIN, so a parent can unlock a Kids-only exception. */
    suspend fun parentPinAvailable(): Boolean = guarded { profileDao.getAllOnce().any { !it.isKids && it.pinHash != null } }

    /**
     * A parent enters their profile PIN on a Kids profile to allow one [action] (only [Action.CUSTOMIZE_PIN] can be
     * unlocked this way). Any PIN-protected parent profile's PIN is accepted; attempts are rate-limited per Kids
     * profile like every other PIN.
     */
    suspend fun unlockWithParentPin(action: Action, pin: String): UnlockResult {
        val actor = activeActor() ?: return UnlockResult.NotAvailable(Denial.NO_ACTIVE_PROFILE)
        if (!actor.isKids) return UnlockResult.Unlocked
        if (action != Action.CUSTOMIZE_PIN) return UnlockResult.NotAvailable(Denial.KIDS_PROFILE)
        val parents = guardedList { profileDao.getAllOnce().filter { !it.isKids && it.pinHash != null } }
        if (parents.isEmpty()) return UnlockResult.NotAvailable(Denial.NO_PARENT_PIN)
        val check: (String) -> Boolean = { entered -> parents.any { Pin.verify(entered, it.pinHash) } }
        val result = pinLimiter?.verify(parentKey(actor.id), pin, check)
            ?: if (check(pin)) PinAttemptLimiter.Result.Accepted else PinAttemptLimiter.Result.Rejected(0L)
        if (result != PinAttemptLimiter.Result.Accepted) return UnlockResult.Refused(result)
        synchronized(grants) {
            grants.removeAll { it.action == action }
            grants += Grant(actor.id, action, clock() + GRANT_TTL_MS)
        }
        return UnlockResult.Unlocked
    }

    /** How long parent-PIN guesses on the active Kids profile are still refused (0 = a PIN may be entered now). */
    suspend fun parentPinCooldownMs(): Long {
        val actor = activeActor() ?: return 0L
        return pinLimiter?.remainingCooldownMs(parentKey(actor.id)) ?: 0L
    }

    private suspend fun decide(action: Action, consume: Boolean): Decision {
        val actor = activeActor() ?: return Decision.Denied(Denial.NO_ACTIVE_PROFILE)
        if (!actor.isKids) return Decision.Allowed
        if (action != Action.CUSTOMIZE_PIN) return Decision.Denied(Denial.KIDS_PROFILE)
        if (hasGrant(actor.id, action, consume)) return Decision.Allowed
        return Decision.Denied(if (parentPinAvailable()) Denial.PARENT_PIN_REQUIRED else Denial.NO_PARENT_PIN)
    }

    private fun hasGrant(actorId: Long, action: Action, consume: Boolean): Boolean = synchronized(grants) {
        val now = clock()
        // A grant made under another active profile (a switch happened) or past its time is void.
        grants.removeAll { it.actorId != actorId || it.expiresAtMs <= now }
        val grant = grants.firstOrNull { it.action == action } ?: return false
        if (consume) grants.remove(grant)
        true
    }

    private suspend fun activeActor(): ProfileEntity? = try {
        val id = activeProfileId.first()
        if (id < 0) null else profileDao.getById(id)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private suspend fun guarded(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    private suspend fun guardedList(block: suspend () -> List<ProfileEntity>): List<ProfileEntity> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        const val GRANT_TTL_MS = 5 * 60_000L

        /** The limiter record for parent-PIN attempts made on a Kids profile. */
        fun parentKey(kidsProfileId: Long): String = "parent:$kidsProfileId"
    }
}
