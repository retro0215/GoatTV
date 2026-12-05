package tv.own.owntv.features.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.profiles.ProfileTransitions
import tv.own.owntv.core.profiles.SectionRules
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * Phase 10O Stage 6A (PROFILE-BROWSE-ISOLATION-001, CHILD-FOLDER-COUNT-001): one section's selected rail key, kept per
 * profile.
 *  - [choose]: what the customer picks is saved for the profile shown at that moment (the profile id is captured with
 *    the key, before the debounce), so a pick made just before a switch is never stored under the next profile.
 *  - [onProfileChange]: the selection goes back to All at once (nothing of the previous profile stays selected), an
 *    unsaved pick of the previous profile is written for it, and the new profile's own saved key is restored.
 *  - restore: only the active profile's saved key, only once that profile's rules have loaded, only while the screen
 *    is still on All, only if it still is in its rail and allowed by its rules, and never after another change.
 *    A non-Kids profile adopts a device-wide value an older version saved (see [SettingsRepository.lastCategory]).
 * Lists, counts and labels still go through [effectiveKey], so even a key that slipped through is never used.
 */
@OptIn(FlowPreview::class)
internal class SectionSelection(
    private val scope: CoroutineScope,
    private val section: MediaType,
    private val selected: MutableStateFlow<LiveKey>,
    private val settings: SettingsRepository,
    private val transitions: ProfileTransitions,
    private val rules: StateFlow<SectionRules?>,
    private val railItems: () -> StateFlow<List<LiveRailItem>>,
    private val remember: Flow<Boolean>,
    private val restoreWaitMs: Long = 5_000,
) {
    private val chosen = MutableStateFlow<Pair<Long, LiveKey>?>(null)
    @Volatile private var written: Pair<Long, LiveKey>? = null
    private var restoreJob: Job? = null

    fun start() {
        scope.launch {
            // The rail fires a pick on focus while scrolling, so only the settled one is written.
            chosen.filterNotNull().debounce(SAVE_DEBOUNCE_MS).distinctUntilChanged().collect { write(it) }
        }
        restore()
    }

    /** The customer picked [key] on the rail. */
    fun choose(key: LiveKey) {
        selected.value = key
        val profileId = rules.value?.profileId ?: return // whose rail this is is unknown: nothing to remember
        chosen.value = profileId to key
    }

    /** From the view model's profile-change step (main thread, must not wait). */
    fun onProfileChange() {
        restoreJob?.cancel()
        chosen.value?.takeIf { it != written }?.let { pending -> scope.launch { write(pending) } }
        selected.value = LiveKey.All
        restore()
    }

    private suspend fun write(choice: Pair<Long, LiveKey>) {
        written = choice
        settings.setLastCategory(section, choice.first, choice.second.serialize())
    }

    private fun restore() {
        val epoch = transitions.epoch
        restoreJob = scope.launch {
            val profileId = settings.activeProfileId.first()
            if (profileId < 0 || epoch != transitions.epoch) return@launch
            val own = withTimeoutOrNull(RULES_WAIT_MS) { rules.first { it?.profileId == profileId } } ?: return@launch
            if (epoch != transitions.epoch || !remember.first()) return@launch
            val saved = parseLiveKey(settings.lastCategory(section, profileId, adoptLegacy = !own.isKids)) ?: return@launch
            if (saved is LiveKey.Folder || saved is LiveKey.Custom) {
                // A deleted custom category or a re-synced-away folder must not come back.
                withTimeoutOrNull(restoreWaitMs) { railItems().first { list -> list.any { it.key == saved } } } ?: return@launch
            }
            val now = rules.value
            if (epoch != transitions.epoch || now?.profileId != profileId || !now.authorizes(saved)) return@launch
            if (selected.value == LiveKey.All) selected.value = saved // never yank a customer who already moved on
        }
    }

    private companion object {
        const val SAVE_DEBOUNCE_MS = 800L
        const val RULES_WAIT_MS = 15_000L
    }
}
