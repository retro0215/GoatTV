package tv.own.owntv.core.content

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.util.Pin
import tv.own.owntv.core.util.PinAttemptLimiter

/**
 * BUG-046: who may change profiles. Every profile mutation (Settings → Profiles, onboarding from the gate,
 * backup restore) asks this guard, so the rules hold whatever screen or navigation path reaches them.
 *
 * Rules:
 *  1. Managing profiles in a session — create, edit (name, avatar, Kids flag, PIN), delete — needs a known,
 *     non-Kids active profile ([mayManage]). Kids profiles cannot manage profiles at all, so they cannot
 *     create an unrestricted profile, clear their own Kids flag, or touch another profile's PIN.
 *  2. Changing or deleting a PIN-protected profile also needs that profile's current PIN, entered through
 *     [unlock] (rate-limited by [PinAttemptLimiter], the same record as the profile gate). The grant it
 *     leaves belongs to the active profile, the target profile and the operation; it is used once, lapses
 *     after [GRANT_TTL_MS], and is void as soon as another profile becomes active.
 *  3. Adding a profile from the "Who's watching?" gate (no session) is allowed on a fresh install and when
 *     no adult profile has a PIN ([mayAddFromGate]); once one has, profiles are added in that profile's
 *     Settings → Profiles instead.
 *  4. A backup may be restored by a non-Kids active profile, or on a fresh install / an install with no
 *     adult PIN ([mayRestore]). Restores never loosen an existing profile (see BackupManager).
 *
 * Anything that cannot be established (no active profile, unreadable profiles) is refused. There is no
 * master PIN, nothing here logs a PIN, and no refusal is permanent: the only waits are the limiter's.
 *
 * Limitation of the profile model: an adult is "a profile without the Kids flag". A household that leaves
 * an adult profile without a PIN lets anyone enter it — and from there manage unprotected profiles — by
 * design; protected profiles (rule 2) stay out of reach.
 */
class ProfileManagementGuard(
    private val profileDao: ProfileDao,
    private val activeProfileId: Flow<Long>,
    private val pinLimiter: PinAttemptLimiter,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Operation { EDIT, DELETE }

    enum class Denial {
        /** The active profile cannot be established. */
        NO_ACTIVE_PROFILE,

        /** A Kids profile is active. */
        KIDS_PROFILE,

        /** The target profile is PIN-protected and there is no current grant for this change. */
        PIN_REQUIRED,

        /** The target profile no longer exists. */
        NO_TARGET,
    }

    sealed interface Decision {
        data object Allowed : Decision
        data class Denied(val reason: Denial) : Decision
    }

    sealed interface UnlockResult {
        /** Right PIN: the next [Operation] on this profile by the active profile is authorized. */
        data object Unlocked : UnlockResult

        /** Wrong PIN or cooling down — [pin] says which (never [PinAttemptLimiter.Result.Accepted]). */
        data class Refused(val pin: PinAttemptLimiter.Result) : UnlockResult

        /** Not allowed to manage profiles at all: the PIN was not checked. */
        data class NotAllowed(val reason: Denial) : UnlockResult
    }

    private data class Grant(val actorId: Long, val targetId: Long, val operation: Operation, val expiresAtMs: Long)

    private val grants = mutableListOf<Grant>()

    /** Rule 1: the active profile may manage profiles. */
    suspend fun mayManage(): Decision {
        val actor = activeActor() ?: return Decision.Denied(Denial.NO_ACTIVE_PROFILE)
        return if (actor.isKids) Decision.Denied(Denial.KIDS_PROFILE) else Decision.Allowed
    }

    /** Whether [target] needs its PIN before [operation] (it is protected and holds no current grant). */
    suspend fun needsPin(target: ProfileEntity, operation: Operation): Boolean {
        val current = profileDao.getById(target.id) ?: return false
        val actor = activeActor() ?: return true
        return current.pinHash != null && !hasGrant(actor.id, current.id, operation, consume = false)
    }

    /**
     * Rule 2: checks [target]'s current PIN for [operation]. Refused without checking when the active
     * profile may not manage profiles; otherwise rate-limited exactly like the profile gate.
     */
    suspend fun unlock(target: ProfileEntity, operation: Operation, pin: String): UnlockResult {
        val actor = activeActor() ?: return UnlockResult.NotAllowed(Denial.NO_ACTIVE_PROFILE)
        if (actor.isKids) return UnlockResult.NotAllowed(Denial.KIDS_PROFILE)
        val current = profileDao.getById(target.id) ?: return UnlockResult.NotAllowed(Denial.NO_TARGET)
        val result = pinLimiter.verify(PinAttemptLimiter.profileKey(current.id), pin) { Pin.verify(it, current.pinHash) }
        if (result != PinAttemptLimiter.Result.Accepted) return UnlockResult.Refused(result)
        synchronized(grants) {
            grants.removeAll { it.targetId == current.id && it.operation == operation }
            grants += Grant(actor.id, current.id, operation, clock() + GRANT_TTL_MS)
        }
        return UnlockResult.Unlocked
    }

    /**
     * The final check before a mutation runs. [target] null = creating a profile. For a protected target
     * the matching grant is used up here, so one PIN entry authorizes one change.
     */
    suspend fun authorize(target: ProfileEntity?, operation: Operation = Operation.EDIT): Decision {
        val actor = activeActor() ?: return Decision.Denied(Denial.NO_ACTIVE_PROFILE)
        if (actor.isKids) return Decision.Denied(Denial.KIDS_PROFILE)
        if (target == null) return Decision.Allowed
        // The stored row, not the caller's copy: a PIN set since the screen loaded must still count.
        val current = profileDao.getById(target.id) ?: return Decision.Denied(Denial.NO_TARGET)
        if (current.pinHash == null) return Decision.Allowed
        return if (hasGrant(actor.id, current.id, operation, consume = true)) Decision.Allowed
        else Decision.Denied(Denial.PIN_REQUIRED)
    }

    /** Rule 3: a profile may be added from the gate (onboarding without a session). */
    suspend fun mayAddFromGate(): Boolean = guarded {
        !parentalLockOn(profileDao.getAllOnce())
    }

    /** Rule 4: a backup may be restored now. */
    suspend fun mayRestore(): Boolean = guarded {
        val profiles = profileDao.getAllOnce()
        if (profiles.isEmpty()) return@guarded true
        val actor = activeActor()
        when {
            actor != null -> !actor.isKids
            else -> !parentalLockOn(profiles)
        }
    }

    /** Some adult (non-Kids) profile is PIN-protected: the household uses parental locks. */
    private fun parentalLockOn(profiles: List<ProfileEntity>): Boolean = profiles.any { !it.isKids && it.pinHash != null }

    private fun hasGrant(actorId: Long, targetId: Long, operation: Operation, consume: Boolean): Boolean = synchronized(grants) {
        val now = clock()
        // Grants of another acting profile (a switch happened) or past their time are void.
        grants.removeAll { it.actorId != actorId || it.expiresAtMs <= now }
        val grant = grants.firstOrNull { it.targetId == targetId && it.operation == operation } ?: return false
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

    companion object {
        const val GRANT_TTL_MS = 5 * 60_000L
    }
}
