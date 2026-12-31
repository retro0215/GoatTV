package tv.own.owntv.features.profiles

import kotlinx.coroutines.flow.first
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.util.Pin
import tv.own.owntv.core.util.PinAttemptLimiter
import tv.own.owntv.core.content.ProfileManagementGuard
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * Phase 6.5 — profile creation/switching and the launch gate's data. Shared by the "Who's watching?"
 * gate and the Settings → Profiles management screen.
 */
class ProfilesViewModel(
    private val profileDao: ProfileDao,
    private val sourceDao: SourceDao,
    private val settings: SettingsRepository,
    private val launcherIntegrationRepository: LauncherIntegrationRepository,
    private val openSubtitlesAccounts: tv.own.owntv.core.subtitles.OpenSubtitlesAccountManager,
    private val pinLimiter: PinAttemptLimiter,
    private val guard: ProfileManagementGuard,
    /** STORAGE-004: removes a deleted profile's download files (never one another profile still uses). */
    private val downloadCleanup: tv.own.owntv.core.download.DownloadFileCleanup,
    private val transitions: tv.own.owntv.core.profiles.ProfileTransitions,
    /** Series audio memory: a deleted profile's remembered audio languages go with it. */
    private val seriesAudio: tv.own.owntv.core.player.SeriesAudioPrefsStore? = null,
) : ViewModel() {

    /** BUG-046: why the last profile change was refused, for the screen to explain. */
    private val _denials = kotlinx.coroutines.flow.MutableSharedFlow<ProfileManagementGuard.Denial>(extraBufferCapacity = 4)
    val denials: kotlinx.coroutines.flow.SharedFlow<ProfileManagementGuard.Denial> = _denials

    /** Runs [change] only if the guard allows it for [target] (null = a new profile); reports refusals. */
    private suspend fun authorized(target: ProfileEntity?, operation: ProfileManagementGuard.Operation, change: suspend () -> Unit) {
        when (val decision = guard.authorize(target, operation)) {
            ProfileManagementGuard.Decision.Allowed -> change()
            is ProfileManagementGuard.Decision.Denied -> _denials.tryEmit(decision.reason)
        }
    }

    /** Rule 1 of [ProfileManagementGuard], for the screen: null while unknown. */
    suspend fun mayManage(): ProfileManagementGuard.Decision = guard.mayManage()

    /** Whether [profile] needs its PIN before [operation]. */
    suspend fun needsPin(profile: ProfileEntity, operation: ProfileManagementGuard.Operation): Boolean = guard.needsPin(profile, operation)

    /** Enter [profile]'s current PIN to authorize one [operation] on it (rate-limited). */
    suspend fun unlock(profile: ProfileEntity, operation: ProfileManagementGuard.Operation, pin: String): ProfileManagementGuard.UnlockResult =
        guard.unlock(profile, operation, pin)

    /** Rule 3: whether the gate may start "add a profile". */
    suspend fun mayAddFromGate(): Boolean = guard.mayAddFromGate()

    // Eagerly on purpose: MainActivity's splash gate blocks the first frame on this list, so the
    // query has to start when the ViewModel is built, not on first collection inside composition.
    // Measured: WhileSubscribed here cost ~1.3s of cold start.
    //
    // Loading is deliberately distinct from Loaded(emptyList()). An empty list can mean either a
    // fresh install or a restore/recovery window; treating both as the same value let MainActivity
    // enter the shell while Room was still deciding whether the active profile was PIN-locked.
    val profileState: StateFlow<ProfileLoadState> = profileDao.observeAll()
        .map<List<ProfileEntity>, ProfileLoadState> { ProfileLoadState.Loaded(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ProfileLoadState.Loading)

    /** The persisted profile currently shown by the app. Settings screens use this to distinguish
     * deleting the active profile (which must invalidate the gate session) from deleting an
     * unrelated profile (which must leave the current session alone). */
    val activeProfileId: StateFlow<Long> = settings.activeProfileId
        .stateIn(viewModelScope, SharingStarted.Eagerly, -1L)

    /** Compatibility projection for feature screens that only render an already-loaded list. */
    val profiles: StateFlow<List<ProfileEntity>> = profileState
        .map { (it as? ProfileLoadState.Loaded)?.profiles.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Make [profile] active (routes the app into the shell) once the preference write commits. */
    fun switchTo(profile: ProfileEntity, onSwitched: () -> Unit = {}) {
        viewModelScope.launch {
            settings.setActiveProfile(profile.id)
            onSwitched()
        }
    }

    /** BUG-043: every profile-PIN check is rate-limited per profile (shared with Backup's check). */
    fun verifyPin(profile: ProfileEntity, pin: String): PinAttemptLimiter.Result =
        pinLimiter.verify(PinAttemptLimiter.profileKey(profile.id), pin) { Pin.verify(it, profile.pinHash) }

    /** How long [profile]'s PIN still refuses guesses (0 = a PIN may be entered now). */
    fun pinCooldownMs(profile: ProfileEntity): Long = pinLimiter.remainingCooldownMs(PinAttemptLimiter.profileKey(profile.id))

    /**
     * Create a new profile. New profiles inherit the existing sources (single-account, multi-viewer)
     * so they immediately have content; favorites/history stay per-profile.
     */
    fun create(name: String, avatarId: Int, isKids: Boolean, pin: String?, defaultName: String, onCreated: (Long) -> Unit = {}) {
        viewModelScope.launch { authorized(null, ProfileManagementGuard.Operation.EDIT) {
            val id = profileDao.insert(
                ProfileEntity(
                    name = name.ifBlank { defaultName },
                    avatarColor = 0,
                    avatarId = avatarId,
                    isKids = isKids,
                    pinHash = pin?.takeIf { it.isNotBlank() }?.let { Pin.hash(it) },
                ),
            )
            // Link every existing source to the new profile.
            sourceDao.observeForProfileOnceLinked(id)
            onCreated(id)
        } }
    }

    /**
     * Apply edits from the editor dialog. [pin]: null = keep the existing PIN, "" = remove it.
     * BUG-046: needs a non-Kids active profile, and for a PIN-protected profile a fresh [unlock].
     */
    fun edit(profile: ProfileEntity, name: String, avatarId: Int, isKids: Boolean, pin: String?, saveHistory: Boolean? = null) {
        viewModelScope.launch { authorized(profile, ProfileManagementGuard.Operation.EDIT) {
            saveHistory?.let { settings.setHistoryEnabled(profile.id, it) } // WP-D
            val pinHash = when {
                pin == null -> profile.pinHash
                pin.isEmpty() -> null
                else -> Pin.hash(pin)
            }
            profileDao.update(profile.copy(name = name.ifBlank { profile.name }, avatarId = avatarId, isKids = isKids, pinHash = pinHash))
            if (profile.isKids != isKids) {
                launcherIntegrationRepository.refreshProfile(profile.id, allowBrowsableRequest = false)
            }
        } }
    }

    /** WP-D: [profileId]'s "Save watch history" switch. */
    fun historyEnabled(profileId: Long): kotlinx.coroutines.flow.Flow<Boolean> = settings.historyEnabled(profileId)

    fun rename(profile: ProfileEntity, name: String) {
        viewModelScope.launch { authorized(profile, ProfileManagementGuard.Operation.EDIT) { profileDao.update(profile.copy(name = name.ifBlank { profile.name })) } }
    }

    fun setKids(profile: ProfileEntity, isKids: Boolean) {
        viewModelScope.launch { authorized(profile, ProfileManagementGuard.Operation.EDIT) { profileDao.update(profile.copy(isKids = isKids)) } }
    }

    fun setPin(profile: ProfileEntity, pin: String?) {
        viewModelScope.launch {
            authorized(profile, ProfileManagementGuard.Operation.EDIT) { profileDao.setPin(profile.id, pin?.takeIf { it.isNotBlank() }?.let { Pin.hash(it) }) }
        }
    }

    /** BUG-046: needs a non-Kids active profile, and for a PIN-protected profile a fresh [unlock] for DELETE. */
    fun delete(profile: ProfileEntity) {
        viewModelScope.launch { authorized(profile, ProfileManagementGuard.Operation.DELETE) {
            // Never delete the last profile.
            if (profileDao.count() <= 1) return@authorized
            val activeProfileId = settings.activeProfileId.first()
            val remainingProfileId = profileDao.getAllOnce().firstOrNull { it.id != profile.id }?.id
            // Phase 10N: what it is watching ends now. Its row goes before another profile becomes active.
            if (activeProfileId == profile.id) transitions.endCurrent()
            runCatching { launcherIntegrationRepository.clearProfile(profile.id) }
            // Deleting a profile permanently erases its stored OpenSubtitles login (subtitle plan §5.5).
            openSubtitlesAccounts.eraseFor(profile.id)
            settings.setStartupChannel(profile.id, null)
            // Phase 10O Stage 6A: its last categories, last channel and recent searches go with it.
            settings.clearBrowseState(profile.id)
            // STORAGE-004: the cascade removes the profile's download rows; their files go too, except one another
            // profile still uses. Recorded first, so a crash here is finished by the next storage maintenance.
            val stopped = downloadCleanup.beforeProfileDeleted(profile.id)
            try {
                profileDao.delete(profile)
            } finally {
                runCatching { downloadCleanup.afterProfileDeleted(stopped) }
            }
            seriesAudio?.removeProfile(profile.id)
            if (activeProfileId == profile.id) {
                settings.setActiveProfile(remainingProfileId ?: -1L)
            }
        } }
    }
}

/** Room has not emitted yet versus a completed query, including a legitimately empty result. */
sealed interface ProfileLoadState {
    data object Loading : ProfileLoadState
    data class Loaded(val profiles: List<ProfileEntity>) : ProfileLoadState
}

/**
 * The shell may only be composed after both sources of the launch decision are known. This small
 * policy is kept pure so the cold-start PIN invariant can be tested without a Compose test harness:
 * a persisted active id arriving before Room's locked profile must never be enough to enter the
 * shell, and a loaded empty result must never be treated as permission to enter it. Authentication
 * is bound to the active profile id, so a session that authenticated profile A cannot authorize B.
 */
internal fun shellMayCompose(
    profileState: ProfileLoadState,
    activeProfileId: Long?,
    authenticatedProfileId: Long?,
    gateRequired: Boolean,
): Boolean {
    val loaded = profileState as? ProfileLoadState.Loaded ?: return false
    val active = activeProfileId ?: return false
    if (active < 0L || loaded.profiles.none { it.id == active }) return false
    return !gateRequired || authenticatedProfileId == active
}

/** One unlocked profile enters the shell immediately; all chooser/PIN cases stay gated. */
internal fun profileGateRequired(profiles: List<ProfileEntity>): Boolean =
    profiles.size > 1 || profiles.singleOrNull()?.pinHash != null

/** Links all currently-known sources to a freshly created profile (helper kept off the entity API). */
private suspend fun SourceDao.observeForProfileOnceLinked(profileId: Long) {
    // All sources currently belong to existing profiles; share them with the new one.
    val allSourceIds = allSourceIds()
    allSourceIds.forEach { link(ProfileSourceCrossRef(profileId = profileId, sourceId = it)) }
}
