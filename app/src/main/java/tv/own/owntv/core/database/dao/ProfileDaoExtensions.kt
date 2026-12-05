package tv.own.owntv.core.database.dao

/**
 * Returns the current profile id when it still exists, otherwise falls back to the first profile
 * row in the database.
 *
 * This keeps profile-scoped writes from crashing when the stored active profile id is stale or was
 * deleted before the caller ran.
 */
suspend fun ProfileDao.resolveExistingProfileId(preferredId: Long): Long? {
    if (preferredId < 0) return null
    getById(preferredId)?.let { return it.id }
    return getAllOnce().firstOrNull()?.id
}

/**
 * Phase 10N: [profileId] when that very profile exists, else null. For anything that decides what may be shown or
 * played: the fallback above can answer with another profile, so a Kids profile that was just deleted was checked
 * with the parent's rules.
 */
suspend fun ProfileDao.existingProfileIdOrNull(profileId: Long): Long? =
    if (profileId < 0) null else getById(profileId)?.id
