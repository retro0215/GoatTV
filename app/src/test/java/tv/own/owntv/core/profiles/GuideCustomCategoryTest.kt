package tv.own.owntv.core.profiles

import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.customize.CustomCategory
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.GuideChannelCandidate
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.epg.EpgViewModel
import tv.own.owntv.features.live.LiveViewModel

/**
 * Phase 10O: a custom category in the Guide. Its members skipped the hidden-category and Kids filter, so a Kids custom
 * category could list an adult channel, also one added back by a manual guide match. Every refusal has a control: the
 * same category keeps its other channels, and a profile that may see the channel still does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GuideCustomCategoryTest : ProfileTransitionFixture() {

    private val folder = CustomCategory("custom:f", "My channels")
    private val unsorted = bbc.copy(id = 4, categoryId = null, name = "No category", streamUrl = "http://x.invalid/4.ts", remoteId = "4")
    private val unknown = bbc.copy(id = 5, categoryId = 99, name = "Unclassified", streamUrl = "http://x.invalid/5.ts", remoteId = "5")
    private val stored = listOf(bbc, adultCh, foreignCh, unsorted, unknown)

    /** Channels whose own guide id has programmes; any other is listed only through a manual match. */
    private var withGuide = stored
    private val playlists = mutableMapOf(PARENT to listOf(1L), KIDS to listOf(1L), KIDS_2 to listOf(1L))
    private val kids = mutableSetOf(KIDS, KIDS_2)

    @Before fun setUpGuide() {
        for (profile in listOf(PARENT, KIDS, KIDS_2)) rules(profile)
        every { sourceDao.observeForProfile(any()) } answers { flowOf(playlists.getValue(firstArg()).map { source(it) }) }
        coEvery { sourceDao.sourceIdsForProfile(any()) } answers { playlists.getValue(firstArg()) }
        fun profile(id: Long) = if (id in profiles) ProfileEntity(id = id, name = "P$id", avatarColor = 0, isKids = id in kids) else null
        every { profileDao.observeById(any()) } answers { flowOf(profile(firstArg())) }
        coEvery { profileDao.getById(any()) } answers { profile(firstArg()) }
        coEvery { customMembers.itemIds(any(), MediaType.LIVE, folder.id) } returns stored.map { it.id }
        coEvery { channelDao.getById(any()) } answers { stored.firstOrNull { it.id == firstArg<Long>() } }
    }

    private fun rules(profile: Long, rules: SectionCustomizations = SectionCustomizations()) {
        customizations.value += (profile to MediaType.LIVE) to rules.copy(customCategories = listOf(folder))
        settle()
    }

    private fun guide(): EpgViewModel {
        val vm = epgVm()
        // As the real queries do: only channels of the playlists asked for.
        coEvery { channelDao.guideCandidates(any(), any()) } answers {
            withGuide.filter { it.sourceId in firstArg<List<Long>>() }.map { GuideChannelCandidate(it.id, "g") }
        }
        coEvery { channelDao.byIds(any()) } answers { stored.filter { it.id in firstArg<List<Long>>() } }
        coEvery { channelDao.findByRemoteIds(any<List<Long>>(), any()) } answers {
            stored.filter { it.sourceId in firstArg<List<Long>>() && it.remoteId in secondArg<List<String>>() }
        }
        watch(vm.guideCategories)
        return vm
    }

    /** What the Guide lists for [category] (null: all channels). */
    private fun listed(vm: EpgViewModel = guide(), category: String? = folder.id): Set<String> {
        vm.setCategoryFilter(category); settle()
        assertEquals("the category is offered", category, vm.guideCategories.value.map { it.key }.find { it == category })
        val job = startedBy(vm) { vm.load() }
        settleUntil("the guide") { job.isCompleted }
        return vm.state.value.channels.mapTo(mutableSetOf()) { it.name }
    }

    private fun names(vararg channels: ChannelEntity) = channels.mapTo(mutableSetOf()) { it.name }

    // ---- what the category lists ----

    @Test fun `Kids - the category keeps its allowed channels, without adult and unclassified ones`() {
        assertEquals("the parent's own is unchanged", names(bbc, adultCh, unsorted, unknown), listed())
        for (profile in listOf(KIDS, KIDS_2)) {
            switchTo(profile)
            assertEquals(names(bbc, unsorted), listed())
        }
    }

    @Test fun `a channel in a category the profile hid is left out, for that profile only`() {
        rules(PARENT, SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(news))))
        assertEquals(names(adultCh, unsorted, unknown), listed())
        switchTo(KIDS)
        assertEquals("Kids did not hide it", names(bbc, unsorted), listed())
        rules(KIDS, SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(news))))
        assertEquals("both rules together", names(unsorted), listed())
    }

    @Test fun `a hidden channel is left out, for that profile only, and a renamed one keeps its name`() {
        val renamed = mapOf(CustomizeKeys.channel(unsorted) to "Renamed")
        rules(PARENT, SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(bbc) to "BBC"), itemNames = renamed))
        assertEquals(setOf(adultCh.name, "Renamed", unknown.name), listed())
        switchTo(KIDS)
        assertEquals(names(bbc, unsorted), listed())
    }

    @Test fun `only its members are listed`() {
        coEvery { customMembers.itemIds(KIDS, MediaType.LIVE, folder.id) } returns listOf(adultCh.id, unsorted.id)
        assertEquals("the parent's members", names(bbc, adultCh, unsorted, unknown), listed())
        switchTo(KIDS)
        assertEquals("its own members", names(unsorted), listed())
        coEvery { customMembers.itemIds(KIDS, MediaType.LIVE, folder.id) } returns emptyList()
        assertEquals(emptySet<String>(), listed())
    }

    // ---- channels added by a manual guide match ----

    private fun matched(vararg channels: ChannelEntity) =
        SectionCustomizations(epgMatches = channels.associate { CustomizeKeys.channel(it) to "g" })

    @Test fun `Kids - a manual guide match does not add an adult or unclassified channel`() {
        withGuide = emptyList()
        val all = matched(bbc, adultCh, foreignCh, unsorted, unknown)
        rules(PARENT, all)
        rules(KIDS, all)
        assertEquals("the parent's own is unchanged", names(bbc, adultCh, unsorted, unknown), listed())
        switchTo(KIDS)
        assertEquals("its allowed matches stay", names(bbc, unsorted), listed())
    }

    @Test fun `Kids - a match does not bring back a channel the list left out`() {
        rules(KIDS, matched(bbc, adultCh, unknown))
        switchTo(KIDS)
        assertEquals(names(bbc, unsorted), listed())
    }

    @Test fun `a match does not bring a channel back into the whole list that categories are picked from`() {
        rules(KIDS, matched(bbc, adultCh))
        switchTo(KIDS)
        assertEquals("Kids", false, adultCh.name in listed(category = null))
        rules(PARENT, matched(bbc, adultCh).copy(hiddenCategories = setOf(CustomizeKeys.category(news))))
        switchTo(PARENT)
        assertEquals("its category is hidden", names(adultCh, unsorted, unknown), listed(category = null))
    }

    @Test fun `a manual guide match does not add a hidden channel or one in a hidden category`() {
        withGuide = emptyList()
        rules(PARENT, matched(bbc, adultCh, unsorted))
        assertEquals(names(bbc, adultCh, unsorted), listed())
        rules(PARENT, matched(bbc, adultCh, unsorted).copy(hiddenCategories = setOf(CustomizeKeys.category(news))))
        assertEquals("the category is hidden", names(adultCh, unsorted), listed())
        rules(PARENT, matched(bbc, adultCh, unsorted).copy(hiddenItems = mapOf(CustomizeKeys.channel(bbc) to "BBC")))
        assertEquals("the channel is hidden", names(adultCh, unsorted), listed())
    }

    // ---- playlists ----

    @Test fun `a channel from a playlist the profile does not have is never listed`() {
        for (match in listOf(false, true)) {
            withGuide = if (match) emptyList() else stored
            val found = if (match) matched(bbc, foreignCh) else SectionCustomizations()
            rules(PARENT, found); rules(KIDS, found)
            playlists[PARENT] = listOf(1L, 7L)
            switchTo(PARENT)
            assertEquals("match=$match, the parent has it", true, foreignCh.name in listed())
            switchTo(KIDS)
            assertEquals("match=$match, Kids does not", false, foreignCh.name in listed())
            assertEquals("match=$match, the others stay", true, bbc.name in listed())
            switchTo(PARENT)
            val vm = guide()
            assertEquals(true, foreignCh.name in listed(vm))
            playlists[PARENT] = listOf(1L)
            assertEquals("match=$match, removed from the profile since", false, foreignCh.name in listed(vm))
        }
    }

    // ---- the list kept on screen ----

    @Test fun `the list is not kept when the profile becomes a Kids profile`() {
        val vm = guide()
        assertEquals(names(bbc, adultCh, unsorted, unknown), listed(vm))
        kids += PARENT
        assertEquals(names(bbc, unsorted), listed(vm))
        kids -= PARENT
        assertEquals("and comes back when it is changed back", names(bbc, adultCh, unsorted, unknown), listed(vm))
    }

    @Test fun `the whole list is not kept either when the rules change`() {
        val vm = guide()
        assertEquals(true, adultCh.name in listed(vm, category = null))
        kids += PARENT
        assertEquals("the profile is now Kids", false, adultCh.name in listed(vm, category = null))
        assertEquals(true, bbc.name in listed(vm, category = null))
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(listOf(news.copy(name = "XXX Adults"), adultLive))
        assertEquals("its category is now adult", false, bbc.name in listed(vm, category = null))
    }

    @Test fun `the list is not kept when a category becomes adult`() {
        switchTo(KIDS)
        val vm = guide()
        assertEquals(names(bbc, unsorted), listed(vm))
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(listOf(news.copy(name = "XXX Adults"), adultLive))
        assertEquals(names(unsorted), listed(vm))
    }

    @Test fun `with nothing changed the list is kept`() {
        for (profile in listOf(PARENT, KIDS)) {
            switchTo(profile)
            val vm = guide()
            val first = listed(vm)
            val kept = vm.state.value.channels
            assertEquals(first, listed(vm))
            assertEquals("the same list, not read again", true, kept === vm.state.value.channels)
        }
    }

    // ---- rules that cannot be read ----

    @Test fun `nothing is listed when the profile goes during the load, or its rules cannot be read`() {
        switchTo(KIDS)
        val vm = guide()
        assertEquals(names(bbc, unsorted), listed(vm))
        val kidsProfile = ProfileEntity(id = KIDS, name = "P$KIDS", avatarColor = 0, isKids = true)
        coEvery { profileDao.getById(KIDS) } returnsMany listOf(kidsProfile, null)
        assertEquals("the profile went", emptySet<String>(), listed(vm))
        coEvery { profileDao.getById(KIDS) } returns kidsProfile
        assertEquals("readable again", names(bbc, unsorted), listed(vm))
        // The Guide's category picker has been read; only the read made for this load fails.
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flow { throw java.io.IOException("unreadable") }
        assertEquals("the categories are unreadable", emptySet<String>(), listed(vm))
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(listOf(news, adultLive))
        assertEquals("readable again", names(bbc, unsorted), listed(vm))
        coEvery { profileDao.getById(KIDS) } returnsMany listOf(kidsProfile) andThenThrows java.io.IOException("unreadable")
        assertEquals("the profile is unreadable", emptySet<String>(), listed(vm))
    }

    @Test fun `a category picked after a failed read loads again instead of staying empty`() {
        switchTo(KIDS)
        val vm = guide()
        assertEquals(names(bbc, unsorted), listed(vm, category = null))
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flow { throw java.io.IOException("unreadable") }
        assertEquals(emptySet<String>(), listed(vm, category = null))
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(listOf(news, adultLive))
        // Wait for what the customer sees, not for the reload's job: the job is launched while the category change is
        // settled and can finish on the real background threads before startedBy() looks for it (it then found no job:
        // "Collection is empty", about 1 run in 10 when warm). If it stayed empty, this times out instead.
        vm.setCategoryFilter(CustomizeKeys.category(news))
        settleUntil("the category") {
            val s = vm.state.value
            !s.loading && !s.refreshing && s.channels.mapTo(mutableSetOf()) { it.name } == names(bbc)
        }
        assertEquals(names(bbc), vm.state.value.channels.mapTo(mutableSetOf()) { it.name })
    }

    // ---- profile changes ----

    /** WP-D: each profile's last Guide category, kept as the real DataStore does (per profile id). */
    private fun savedCategories(vararg picks: Pair<Long, String>): MutableMap<Long, String> {
        val saved = java.util.concurrent.ConcurrentHashMap<Long, String>(picks.toMap())
        coEvery { settings.lastGuideCategory(any()) } answers { saved[firstArg()] ?: "" }
        coEvery { settings.setLastGuideCategory(any(), any()) } answers { saved[firstArg()] = secondArg() }
        return saved
    }

    @Test fun `the parent's category leaves at once, and Kids gets its own`() {
        savedCategories(KIDS to folder.id, KIDS_2 to folder.id) // each Kids profile picked the folder itself
        val vm = guide()
        vm.setScreenVisible(true)
        assertEquals(names(bbc, adultCh, unsorted, unknown), listed(vm))
        switchTo(KIDS)
        assertEquals(false, vm.state.value.channels.any { it.id == adultCh.id || it.id == unknown.id })
        settleUntil("the Kids guide") { vm.state.value.channels.mapTo(mutableSetOf()) { it.name } == names(bbc, unsorted) }
        switchTo(PARENT); switchTo(KIDS_2); switchTo(KIDS)
        settleUntil("the Kids guide") { vm.state.value.channels.mapTo(mutableSetOf()) { it.name } == names(bbc, unsorted) }
    }

    @Test fun `a custom category loaded late is not shown after away and back`() {
        val vm = guide()
        // WPF-D1: a profile change resets the category, so the folder is picked after the helper's own away-and-back;
        // the pick starts the slow members read. (Not saved here: a restored pick would load before the read is held.)
        late(4, 0, { pause ->
            coEvery { customMembers.itemIds(any(), MediaType.LIVE, folder.id) } coAnswers { pause(); stored.map { it.id } }
        }, { vm.setCategoryFilter(folder.id) }, { vm.state.value.channels.size })
    }

    @Test fun `WP-D - the guide opens on the category this profile last picked`() {
        val saved = java.util.concurrent.ConcurrentHashMap<Long, String>() // as the real DataStore does
        coEvery { settings.lastGuideCategory(any()) } answers { saved[firstArg()] ?: "" }
        coEvery { settings.setLastGuideCategory(any(), any()) } answers { saved[firstArg()] = secondArg() }
        guide().also { it.setScreenVisible(true); it.setCategoryFilter(folder.id) }
        settle()
        val reopened = guide().also { it.setScreenVisible(true) }
        settleUntil("the parent's category is back") { reopened.categoryFilter.value == folder.id }
        switchTo(KIDS)
        val kids = guide().also { it.setScreenVisible(true) }
        settle()
        assertEquals("Kids never picked one: All", null, kids.categoryFilter.value)
    }

    @Test fun `WPF-D1 - a profile switch without restarting gives each profile its own category, every time`() {
        val saved = savedCategories()
        val vm = guide().also { it.setScreenVisible(true) }
        settle()
        vm.setCategoryFilter(folder.id); settle() // the parent picks the folder
        assertEquals(folder.id, saved[PARENT])
        repeat(3) { round ->
            switchTo(KIDS)
            settle()
            assertEquals("round $round: Kids never picked one, so All, not the parent's", null, vm.categoryFilter.value)
            switchTo(PARENT)
            settleUntil("round $round: the parent's folder is back") { vm.categoryFilter.value == folder.id }
        }
        assertEquals("switching does not overwrite what Kids picked", null, saved[KIDS])
    }

    @Test fun `WPF-D1 - two profiles keep independent selections through repeated switches`() {
        val saved = savedCategories()
        val vm = guide().also { it.setScreenVisible(true) }
        settle()
        switchTo(KIDS); settle()
        vm.setCategoryFilter(folder.id); settle() // Kids picks the folder
        switchTo(PARENT); settle()
        assertEquals("the parent does not get Kids' pick", null, vm.categoryFilter.value)
        repeat(3) { round ->
            switchTo(KIDS)
            settleUntil("round $round: Kids' folder is back") { vm.categoryFilter.value == folder.id }
            switchTo(KIDS_2); settle()
            assertEquals("round $round: the second Kids profile has its own (none)", null, vm.categoryFilter.value)
            switchTo(PARENT); settle()
            assertEquals("round $round: the parent's own (All)", null, vm.categoryFilter.value)
        }
        assertEquals(mapOf(KIDS to folder.id), saved.filterValues { it.isNotBlank() })
    }

    @Test fun `WPF-D1 - a stored category the new profile no longer offers is not restored`() {
        savedCategories(KIDS to "custom:gone")
        val vm = guide().also { it.setScreenVisible(true) }
        settle()
        vm.setCategoryFilter(folder.id); settle()
        switchTo(KIDS); settle()
        assertEquals(null, vm.categoryFilter.value)
        switchTo(PARENT)
        settleUntil("the parent's folder is back") { vm.categoryFilter.value == folder.id }
    }

    // ---- playing one of its channels ----

    @Test fun `Kids - an adult or unclassified member given to the players is refused, an allowed one plays`() {
        val programme = EpgProgrammeEntity(id = 1, sourceId = 1, epgChannelId = "g", startMs = 0, stopMs = 1, title = "Earlier")
        sourceType = SourceType.STALKER
        coEvery { portal.resolveCatchup(any(), any(), any(), any()) } returns "http://late.invalid/c"
        val guide = guide()
        val starts = listOf<Pair<String, (LiveViewModel, ChannelEntity) -> Unit>>(
            "preview" to { vm, ch -> vm.previewFromGuide(ch) },
            "watch" to { vm, ch -> vm.watchFromGuide(ch) },
            "catch-up" to { vm, ch -> vm.playCatchupProgramme(ch, programme) },
            "catch-up in another app" to { _, ch -> guide.playCatchupExternal(ch, programme) },
        )
        for ((what, start) in starts) {
            /** Asks for [channel] and checks what played: for a refusal, once everything the start began has ended. */
            fun check(channel: ChannelEntity, plays: Boolean) {
                val vm = liveVm()
                started.clear()
                val before = allJobs()
                start(vm, channel)
                val begun = allJobs() - before
                assertEquals("$what began", true, begun.isNotEmpty())
                settleUntil("$what of ${channel.name}, plays=$plays") { if (plays) started.isNotEmpty() else begun.all { it.isCompleted } }
                assertEquals("$what of ${channel.name}", plays, started.isNotEmpty())
            }
            switchTo(PARENT)
            check(adultCh, plays = true)
            switchTo(KIDS)
            check(bbc, plays = true)
            for (refused in listOf(adultCh, unknown, foreignCh)) check(refused, plays = false)
        }
    }
}
