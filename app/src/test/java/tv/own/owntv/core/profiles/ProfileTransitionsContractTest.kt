package tv.own.owntv.core.profiles

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.database.dao.resolveExistingProfileId
import tv.own.owntv.core.content.ProfileManagementGuard
import tv.own.owntv.features.profiles.ProfilesViewModel
import java.io.File

/**
 * Phase 10N: the shared pieces themselves ([ProfileTransitions], [currentOnly], [whileProfileShown]), and the ways the
 * active profile can change. Behavioural; the wiring that needs Android is checked in its source and says so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileTransitionsContractTest : ProfileTransitionFixture() {

    private val log = mutableListOf<String>()

    private fun change(from: Long, to: Long, t: ProfileTransitions = ProfileTransitions(), write: suspend () -> Unit): Job {
        listen(t)
        return background.launch {
            try { t.changing(from, to, write) } catch (e: java.io.IOException) { log += "failed" }
        }.also { settle() }
    }

    private fun listen(t: ProfileTransitions) {
        t.onChange(background, save = { log += "save A" }) { log += "clear A@${t.epoch}" }
        t.onChange(background, save = { log += "save B" }) { log += "clear B@${t.epoch}" }
    }

    @Test fun `every listener saves, then every listener clears, before the new id is stored, and again after it`() {
        change(PARENT, KIDS) { log += "stored" }
        assertEquals(
            listOf("save A", "save B", "clear A@1", "clear B@1", "stored", "save A", "save B", "clear A@2", "clear B@2"),
            log,
        )
    }

    @Test fun `choosing the profile already in use changes nothing`() {
        val t = ProfileTransitions()
        change(PARENT, PARENT, t) { log += "stored" }
        assertEquals(listOf("stored"), log)
        assertEquals(0, t.epoch)
    }

    @Test fun `a failed or cancelled write still ends what was playing, and a later change still counts`() {
        val t = ProfileTransitions()
        change(PARENT, KIDS, t) { throw java.io.IOException("disk full") }
        assertEquals("failed", log.last())
        assertEquals(2, t.epoch)

        val cancelled = ProfileTransitions()
        val job = change(PARENT, KIDS, cancelled) { awaitCancellation() }
        assertEquals("while it is being stored", 1, cancelled.epoch)
        log.clear()
        job.cancel(CancellationException("left")); settle()
        assertEquals(2, cancelled.epoch)
        assertEquals("stopped again, although cancelled", listOf("save A", "save B", "clear A@2", "clear B@2"), log)

        val ids = MutableStateFlow(PARENT)
        t.watch(ids, background); cancelled.watch(ids, background); settle()
        assertEquals("the parent is still the active profile", listOf(2, 2), listOf(t.epoch, cancelled.epoch))
        ids.value = KIDS; settle()
        assertEquals(listOf(3, 3), listOf(t.epoch, cancelled.epoch))
    }

    @Test fun `one listener failing does not keep the others from stopping`() {
        val t = ProfileTransitions()
        t.onChange(background, save = { error("save") }) { error("clear") }
        change(PARENT, KIDS, t) {}
        assertEquals(2, log.count { it.startsWith("clear A") })
    }

    @Test fun `a listener is gone when its screen's view model is`() {
        val t = ProfileTransitions()
        val screen = CoroutineScope(Job() + dispatcher)
        t.onChange(screen) { log += "gone" }
        screen.cancel(); settle()
        change(PARENT, KIDS, t) {}
        assertTrue("gone" !in log && log.isNotEmpty())
    }

    @Test fun `an announced change is not handled a second time when the stored id arrives late`() {
        val t = ProfileTransitions()
        val ids = MutableStateFlow(PARENT)
        t.watch(ids, background); settle()
        change(PARENT, KIDS, t) {}
        assertEquals(2, t.epoch)
        ids.value = KIDS; settle() // the new profile may already be playing
        assertEquals(2, t.epoch)
        ids.value = PARENT; settle() // not announced: the safety net
        assertEquals(3, t.epoch)
    }

    @Test fun `away and back is a change even when nobody saw the profile in between`() {
        val t = ProfileTransitions()
        t.watch(MutableStateFlow(PARENT), background); settle()
        change(PARENT, KIDS, t) {}
        change(KIDS, PARENT, t) {}
        assertEquals("the stored id was never seen to change", 4, t.epoch)
    }

    @Test fun `a movie asked for before an unseen away and back never starts`() {
        sourceType = tv.own.owntv.core.model.SourceType.STALKER
        for (switched in listOf(false, true)) {
            started.clear()
            val slow = gate()
            coEvery { portal.resolve(any(), any(), any(), any()) } coAnswers { withContext(NonCancellable) { slow.await() }; "http://late.invalid/m" }
            val vm = movieVm()
            answer(PARENT)
            vm.play(adultFilm); settle()
            if (switched) background.launch {
                transitions.changing(PARENT, KIDS) {}
                transitions.changing(KIDS, PARENT) {}
            }
            settle()
            assertEquals("the stored profile never moved", PARENT, activeProfile.value)
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("mpv http://late.invalid/m"), started)
        }
    }

    // ---- lists ----

    @Test fun `a list drops the old owner's value at once and its late answer for good`() {
        val owner = MutableStateFlow(PARENT)
        val slow = mapOf(PARENT to gate(), KIDS to gate())
        val shown = mutableListOf<String>()
        background.launch {
            owner.currentOnly(owner = { it }, none = "none") { id ->
                flow { emit("first $id"); withContext(NonCancellable) { slow.getValue(id).await() }; emit("late $id") }
            }.collect { shown += it }
        }
        settle()
        assertEquals(listOf("none", "first 1"), shown)
        owner.value = KIDS; settle()
        assertEquals("although the parent's query is still running", listOf("none", "first 1", "none", "first 2"), shown)
        slow.getValue(PARENT).complete(Unit); settle()
        assertEquals(4, shown.size)
        slow.getValue(KIDS).complete(Unit); settle()
        assertEquals("late 2", shown.last())
    }

    @Test fun `for the same owner a list keeps its value until the new one arrives`() {
        val keys = MutableStateFlow(PARENT to "All")
        val slow = gate()
        val shown = mutableListOf<String>()
        background.launch {
            keys.currentOnly(owner = { it.first }, none = "none") { (_, category) ->
                flow { if (category == "News") slow.await(); emit(category) }
            }.collect { shown += it }
        }
        settle()
        keys.value = PARENT to "News"; settle()
        assertEquals(listOf("none", "All"), shown)
        slow.complete(Unit); settle()
        assertEquals(listOf("none", "All", "News"), shown)
    }

    @Test fun `a kept value is dropped on a profile change while no screen shows it, and comes back when one does`() {
        val ids = MutableStateFlow(PARENT)
        val kept = flow { emit("content of ${ids.value}"); awaitCancellation() }
            .stateIn(background, whileProfileShown(ids), "empty")
        settle()
        val screen = background.launch { kept.collect {} }; settle()
        assertEquals("content of 1", kept.value)
        screen.cancel(); elapse(10_000)
        assertEquals("kept between screens, as before", "content of 1", kept.value)
        ids.value = KIDS; settle()
        assertEquals("empty", kept.value)
        val next = background.launch { kept.collect {} }; settle()
        assertEquals("content of 2", kept.value)
        ids.value = KIDS_2; settle()
        assertEquals("and while a screen is showing it", "content of 3", kept.value)
        next.cancel()
    }

    // ---- which profile a permission is checked for ----

    @Test fun `a profile that no longer exists has no permissions, while saving keeps its fallback`() {
        var strict: Long? = 0; var fallback: Long? = 0
        profiles -= KIDS
        background.launch { strict = profileDao.existingProfileIdOrNull(KIDS); fallback = profileDao.resolveExistingProfileId(KIDS) }
        settle()
        assertEquals(null, strict)
        assertEquals(PARENT, fallback)
    }

    @Test fun `deleting the active profile ends its playback before its row goes`() {
        for (deleted in listOf(KIDS, KIDS_2)) {
            log.clear()
            activeProfile.value = KIDS; settle()
            val guard = mockk<ProfileManagementGuard>()
            coEvery { guard.authorize(any(), any()) } returns ProfileManagementGuard.Decision.Allowed
            coEvery { profileDao.count() } returns 3
            coEvery { profileDao.delete(any()) } answers { log += "row deleted" }
            coEvery { settings.setActiveProfile(any()) } answers { log += "active ${firstArg<Long>()}" }
            val t = ProfileTransitions()
            t.onChange(background) { log += "stopped" }
            val vm = ProfilesViewModel(
                profileDao, sourceDao, settings, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), guard,
                mockk(relaxed = true), t,
            ).kept()
            vm.delete(tv.own.owntv.core.database.entity.ProfileEntity(id = deleted, name = "Kids", avatarColor = 0)); settle()
            assertEquals(if (deleted == KIDS) listOf("stopped", "row deleted", "active 1") else listOf("row deleted"), log)
            vm.viewModelScope.cancel()
        }
    }

    // ---- wiring (source checks) ----

    private fun src(path: String) = (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path"))
        .readText().filterNot(Char::isWhitespace)

    private fun allSources() = (File("src/main/java").takeIf(File::exists) ?: File("app/src/main/java")).walk().filter { it.extension == "kt" }

    @Test fun `wiring - every profile change is announced, and one object serves the whole app (source check)`() {
        val settings = src("features/settings/data/SettingsRepository.kt")
        assertTrue(
            settings.contains("profileTransitions.changing(from=activeProfileId.first(),to=id){context.dataStore.edit{it[Keys.ACTIVE_PROFILE]=id}}"),
        )
        assertEquals("nothing else writes the active profile", 1, settings.split("[Keys.ACTIVE_PROFILE]=").size - 1)
        assertEquals("", allSources().filter { "Keys.ACTIVE_PROFILE" in it.readText() && it.name != "SettingsRepository.kt" }.joinToString { it.name })

        val modules = src("di/AppModule.kt")
        assertEquals("one instance", 1, modules.split("single{tv.own.owntv.core.profiles.ProfileTransitions()}").size - 1)
        assertEquals("Movies and Series, bound by name", 2, modules.split("searchPaging=get(),transitions=get(),").size - 1)
        assertTrue(src("di/PlayerModule.kt").contains("onChange(scope=null){session.attach(null)}"))
        assertTrue(src("OwnTVApp.kt").contains(".watch(koin.get<tv.own.owntv.features.settings.data.SettingsRepository>().activeProfileId,appScope)"))
    }

    @Test fun `wiring - permissions never use the fallback profile (source check)`() {
        val allowed = setOf(
            "ProfileDaoExtensions.kt", "UserDataResolver.kt", // its definition; a restore that saves, not shows
            "SettingsViewModel.kt", "AddSourceScreen.kt", "ShellViewModel.kt", // settings and setup saves
        )
        val users = allSources().filter { "resolveExistingProfileId(" in it.readText() }.map { it.name }.toSet()
        assertEquals(allowed, users)
    }

    @Test fun `wiring - screens ask for their preview again, and the shell starts its section over (source check)`() {
        assertTrue(src("features/live/LiveScreen.kt").contains("LaunchedEffect(previewChannel?.id,effectivePreview,previewArmed,previewReady){"))
        assertTrue(src("features/live/LiveScreen.kt").contains("delay(700)vm.playPreview(ch)"))
        val shell = src("features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("key(if(selectedSection==MainSection.SETTINGS)0elseprofileStops){when{selectedSection==MainSection.SETTINGS->"))
    }

    @Test fun `wiring - Customize starts over on a profile change, inside Settings (source check)`() {
        val screen = src("features/customize/CustomizeScreen.kt")
        assertTrue(screen.contains("key(profileStops){CustomizeContent(vm,onBack,modifier)}"))
        assertTrue("the unlocked state is inside it", screen.indexOf("varunlocked") > screen.indexOf("privatefunCustomizeContent("))
        assertTrue(src("features/customize/CustomizeItemsScreen.kt").contains("sourceIds=ctx.sourceIds,profileId=ctx.profileId,"))
    }

    @Test fun `wiring - only reviewed code uses the older playlist source (source check)`() {
        val reviewed = setOf(
            "ActiveSources.kt", // its definition
            "LiveChannelAccess.kt", "MultiscreenViewModel.kt", // restarted for each profile, and checked against the one in use
            "VersionRepository.kt", // one-shot; its callers drop a late answer
            "AndroidDiagnosticProbes.kt", // one-shot connection checks
        )
        val users = allSources().filter { Regex("""(?<!\w)activeProfileSources\(""").containsMatchIn(it.readText()) }.map { it.name }.toSet()
        assertEquals(reviewed, users)
    }
}
