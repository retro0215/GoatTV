package tv.own.owntv.core.profiles

import androidx.paging.PagingSource
import androidx.paging.PagingState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.customize.CustomCategory
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.RenameRules
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.util.PinAttemptLimiter
import tv.own.owntv.features.customize.BulkRenameSession
import tv.own.owntv.features.customize.CustomizeCatRow
import tv.own.owntv.features.customize.CustomizeItemRow
import tv.own.owntv.features.customize.CustomizeItemsViewModel
import tv.own.owntv.features.customize.CustomizeViewModel
import tv.own.owntv.features.customize.MoveKind

/**
 * Phase 10O: Settings → Customize across a profile change, with its two real view models. They outlive the screen and
 * Settings is not started over by the shell, so whatever they keep is what the next profile meets. All profiles share
 * one playlist here, so a category or channel has the same key in each: only its owner tells whose change it is.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CustomizeProfileTransitionTest : ProfileTransitionFixture() {

    private val parentsFolder = CustomCategory("custom:p", "Parent's folder")
    private val kidsFolder = CustomCategory("custom:k", "Kids' folder")
    private val pins = MutableStateFlow<Map<Long, String>>(emptyMap())
    private val limiter = mockk<PinAttemptLimiter>(relaxed = true)

    /** Everything written, as "what profile". */
    private val saved = mutableListOf<String>()

    @Before fun setUpCustomize() {
        every { settings.customizePin(any()) } answers { val id = firstArg<Long>(); pins.map { it[id] } }
        every { settings.hideNewCategoriesDefault(any()) } answers { flowOf(firstArg<Long>() == PARENT) }
        coEvery { settings.setCustomizePin(any(), any()) } answers { saved += "pin ${firstArg<Long>()}" }
        coEvery { settings.setHideNewCategoriesDefault(any(), any()) } answers { saved += "new categories ${firstArg<Long>()}" }
        customizations.value = mapOf(
            (PARENT to MediaType.LIVE) to SectionCustomizations(
                hiddenItems = mapOf(CustomizeKeys.channel(adultCh) to "Adult channel"), customCategories = listOf(parentsFolder),
            ),
            (KIDS to MediaType.LIVE) to SectionCustomizations(
                hiddenItems = mapOf(CustomizeKeys.channel(bbc) to "BBC"), customCategories = listOf(kidsFolder),
            ),
        )
        fun note(what: String, profile: Long) { saved += "$what $profile" }
        coEvery { customize.setCategoryHidden(any(), any(), any(), any()) } answers { note("hide", firstArg()) }
        coEvery { customize.setCategoriesHidden(any(), any(), any(), any()) } answers { note("hide range", firstArg()) }
        coEvery { customize.renameCategory(any(), any(), any(), any()) } answers { note("rename", firstArg()) }
        coEvery { customize.setCategoryOrder(any(), any(), any()) } answers { note("order", firstArg()) }
        coEvery { customize.setItemHidden(any(), any(), any(), any(), any()) } answers { note("hide item", firstArg()) }
        coEvery { customize.setItemsHidden(any(), any(), any(), any()) } answers { note("hide items", firstArg()) }
        coEvery { customize.renameItem(any(), any(), any(), any()) } answers { note("rename item", firstArg()) }
        coEvery { customize.applyBulkRenames(any(), any(), any()) } answers { note("bulk", firstArg()) }
        coEvery { customize.clearCategoryNames(any(), any(), any()) } answers { note("restore", firstArg()) }
        coEvery { customize.clearItemNames(any(), any(), any()) } answers { note("restore items", firstArg()) }
        coEvery { customize.createCustomCategory(any(), any(), any()) } answers { note("create", firstArg()); kidsFolder }
        coEvery { customize.deleteCustomCategory(any(), any(), any(), any()) } answers { note("delete", firstArg()) }
        coEvery { customize.setItemMovedFromOrigin(any(), any(), any(), any(), any()) } answers { note("moved", firstArg()) }
        coEvery { customMembers.appendItem(any(), any(), any(), any()) } answers { note("append", firstArg()) }
        coEvery { contentOrder.replaceContext(any(), any(), any(), any()) } answers { note("item order", firstArg()) }
        every { contentOrder.observeContextKeys(any(), any()) } returns flowOf(emptyList())

        every { channelDao.pagingByCategory(any()) } answers { channels(firstArg()) }
        every { channelDao.pagingByCategoryManual(any(), any(), any()) } answers { channels(firstArg()) }
        every { customMembers.pagingChannels(any(), any(), any()) } answers { channels(null) }
        coEvery { channelDao.snapshotByCategoryManual(any(), any(), any(), any()) } returns listOf(bbc, sport)
        coEvery { customMembers.snapshotChannels(any(), any(), any(), any()) } returns listOf(bbc, adultCh)
    }

    private val sport = bbc.copy(id = 4, name = "Sport", remoteId = "4")

    private fun channels(category: Long?, all: List<ChannelEntity> = listOf(bbc, sport, adultCh), before: suspend () -> Unit = {}) = object : PagingSource<Int, ChannelEntity>() {
        override fun getRefreshKey(state: PagingState<Int, ChannelEntity>): Int? = null
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ChannelEntity> {
            before()
            return LoadResult.Page(all.filter { category == null || it.categoryId == category }, null, null)
        }
    }

    private fun categoriesVm() = CustomizeViewModel(
        settings = settings, sourceDao = sourceDao, categoryDao = categoryDao, profileDao = profileDao,
        customCategoryDao = customMembers, contentOrderDao = contentOrder, customize = customize, pinLimiter = limiter,
        transitions = transitions,
    ).kept().also { watch(it.rows); watch(it.hiddenChannels); watch(it.pinLock); watch(it.hideNewCategories) }

    private fun itemsVm() = CustomizeItemsViewModel(
        settings = settings, sourceDao = sourceDao, channelDao = channelDao, movieDao = movieDao, seriesDao = seriesDao,
        contentOrderDao = contentOrder, customCategoryDao = customMembers, customize = customize,
        categoryDao = categoryDao, profileDao = profileDao, transitions = transitions,
    ).kept()

    /** Opens [row] as the items screen does. */
    private fun open(parent: CustomizeViewModel, items: CustomizeItemsViewModel, row: CustomizeCatRow) {
        parent.openItems(row)
        val ctx = parent.ctxForItems()!!
        items.open(CustomizeItemsViewModel.CatInfo(ctx.categoryId, row.key, ctx.mediaType, ctx.sourceIds, ctx.profileId))
        settle()
    }

    private val CustomizeViewModel.names get() = rows.value.map { it.displayName }
    private fun CustomizeViewModel.row(name: String) = rows.value.first { it.displayName == name }

    /** Runs each change on its own and lists what each one wrote. */
    private fun writes(vararg changes: () -> Unit): List<String> = changes.flatMap { saved.clear(); it(); settle(); saved.toList() }

    private val parentsList = listOf("Parent's folder", "News", "XXX Adults")
    private val kidsList = listOf("Kids' folder", "News")

    // ---- what is shown ----

    @Test fun `the parent's categories, hidden channels and setting go at once, and come back for the parent`() {
        val vm = categoriesVm()
        answer(PARENT)
        assertEquals(parentsList, vm.names)
        assertEquals(setOf("Adult channel"), vm.hiddenChannels.value.values.toSet())
        assertTrue(vm.hideNewCategories.value)
        switchTo(KIDS)
        assertEquals("while the Kids playlists load", emptyList<String>(), vm.names)
        assertEquals(emptyMap<String, String>(), vm.hiddenChannels.value)
        assertEquals(false, vm.hideNewCategories.value)
        answer(KIDS)
        assertEquals(kidsList, vm.names)
        assertEquals(setOf("BBC"), vm.hiddenChannels.value.values.toSet())
        switchTo(PARENT)
        assertEquals(parentsList, vm.names)
    }

    @Test fun `rapid switching ends with the last profile's list only`() {
        val vm = categoriesVm()
        answer(PARENT)
        switchTo(KIDS); switchTo(PARENT); switchTo(KIDS); switchTo(KIDS_2)
        answer(KIDS) // late
        assertEquals(emptyList<String>(), vm.names)
        answer(KIDS_2)
        assertEquals(listOf("News"), vm.names)
    }

    @Test fun `a failed load shows nothing, does not end the app, and the next change still works`() {
        val vm = categoriesVm()
        answer(PARENT)
        switchTo(KIDS)
        fail(KIDS)
        assertEquals(emptyList<String>(), vm.names)
        switchTo(PARENT)
        assertEquals(parentsList, vm.names)
        every { categoryDao.observe(any(), any()) } answers { flow { throw java.io.IOException("unreadable") } }
        switchTo(KIDS_2); answer(KIDS_2)
        assertEquals(emptyList<String>(), vm.names)
    }

    @Test fun `unreadable customizations show nothing, and everything comes back with the next profile`() {
        val parent = categoriesVm()
        val vm = itemsVm()
        val shown = Rows(vm.items)
        answer(PARENT); answer(KIDS)
        every { customize.observe(KIDS, any()) } answers { flow { throw java.io.IOException("unreadable") } }
        every { contentOrder.observeContextKeys(KIDS, any()) } answers { flow { throw java.io.IOException("unreadable") } }
        switchTo(KIDS)
        assertEquals(emptyList<String>(), parent.names)
        assertEquals(emptyMap<String, String>(), parent.hiddenChannels.value)
        vm.open(CustomizeItemsViewModel.CatInfo(news.id, CustomizeKeys.category(news), MediaType.LIVE, listOf(1L), KIDS))
        elapse(SEARCH_DEBOUNCE)
        switchTo(PARENT)
        assertEquals(parentsList, parent.names)
        assertEquals(setOf("Adult channel"), parent.hiddenChannels.value.values.toSet())
        open(parent, vm, parent.row("XXX Adults")); elapse(SEARCH_DEBOUNCE)
        assertEquals("with the parent's own settings", listOf("Adult channel" to true), shown.items.map { it.displayName to it.hidden })
    }

    @Test fun `a list kept while no screen shows it does not greet the next profile`() {
        val vm = CustomizeViewModel(
            settings, sourceDao, categoryDao, profileDao, customMembers, contentOrder, customize, limiter, transitions,
        ).kept()
        val screen = background.launch {
            for (kept in listOf(vm.rows, vm.hiddenChannels, vm.pinLock, vm.hideNewCategories)) launch { kept.collect {} }
        }
        answer(PARENT)
        assertEquals(parentsList, vm.names)
        assertTrue(vm.pinLock.value.loaded)
        assertTrue(vm.hideNewCategories.value)
        screen.cancel(); elapse(10_000)
        assertEquals("kept between visits, as before", parentsList, vm.names)
        switchTo(KIDS); answer(KIDS)
        assertEquals(emptyList<String>(), vm.names)
        assertEquals(emptyMap<String, String>(), vm.hiddenChannels.value)
        assertEquals("not unlocked by the parent's answer", false, vm.pinLock.value.loaded)
        assertEquals(false, vm.hideNewCategories.value)
    }

    @Test fun `a Kids profile whose row was just deleted shows no adult category`() {
        val row = MutableStateFlow<ProfileEntity?>(ProfileEntity(id = KIDS, name = "Kids", avatarColor = 0, isKids = true))
        every { profileDao.observeById(KIDS) } returns row
        val vm = categoriesVm()
        switchTo(KIDS); answer(KIDS)
        assertEquals(kidsList, vm.names)
        row.value = null; settle()
        assertEquals(emptyList<String>(), vm.names)
    }

    // ---- the lock ----

    @Test fun `the lock is the profile's own, also while its playlists load`() {
        pins.value = mapOf(KIDS to "kids-pin")
        val vm = categoriesVm()
        answer(PARENT)
        assertEquals(CustomizeViewModel.PinLock(loaded = true, pin = null), vm.lock())
        switchTo(KIDS)
        assertTrue("never open with the parent's answer", !vm.pinLock.value.loaded || vm.pinLock.value.pin == "kids-pin")
        answer(KIDS)
        assertEquals(CustomizeViewModel.PinLock(loaded = true, pin = "kids-pin"), vm.lock())
        every { limiter.verify(any(), any(), any()) } answers {
            saved += "${firstArg<String>()} ${thirdArg<(String) -> Boolean>()("kids-pin")}"
            PinAttemptLimiter.Result.Accepted
        }
        saved.clear()
        vm.verifyPinLock("kids-pin")
        assertEquals(listOf("${PinAttemptLimiter.customizeKey(KIDS)} true"), saved)
    }

    private fun CustomizeViewModel.lock() = pinLock.value.let { CustomizeViewModel.PinLock(it.loaded, it.pin) }

    @Test fun `a locked profile is not shown unlocked before its playlists have loaded`() {
        pins.value = mapOf(PARENT to "parent-pin")
        val vm = categoriesVm() // the playlists have not loaded
        assertTrue(!vm.pinLock.value.loaded || vm.pinLock.value.pin == "parent-pin")
        answer(PARENT)
        assertEquals("parent-pin", vm.pinLock.value.pin)
    }

    @Test fun `the parent's answer does not unlock the next profile while its own lock is still being read`() {
        val slow = gate()
        every { settings.customizePin(KIDS) } answers { flow { slow.await(); emit("kids-pin") } }
        val vm = categoriesVm()
        answer(PARENT); answer(KIDS)
        assertEquals(CustomizeViewModel.PinLock(loaded = true, pin = null), vm.lock())
        switchTo(KIDS)
        assertEquals(CustomizeViewModel.PinLock(loaded = false, pin = null), vm.lock())
        slow.complete(Unit); settle()
        assertEquals(CustomizeViewModel.PinLock(loaded = true, pin = "kids-pin"), vm.lock())
    }

    // ---- what is saved ----

    @Test fun `a change made on the parent's row is never saved for Kids, whose own rows still save`() {
        val vm = categoriesVm()
        answer(PARENT); answer(KIDS)
        val news = vm.row("News")
        val folder = vm.row("Parent's folder")
        fun each(news: CustomizeCatRow, folder: CustomizeCatRow) = writes(
            { vm.setCategoryHidden(news, true) }, { vm.renameCategory(news, "x") }, { vm.moveToEdge(news, top = true) },
            { vm.deleteCustomCategory(folder) },
        )
        assertEquals(listOf("hide 1", "rename 1", "order 1", "delete 1"), each(news, folder))
        switchTo(KIDS)
        assertEquals("the parent's rows", emptyList<String>(), each(news, folder))
        assertEquals("their own", listOf("hide 2", "rename 2", "order 2", "delete 2"), each(vm.row("News"), vm.row("Kids' folder")))
    }

    @Test fun `nothing is saved while the new profile loads`() {
        val vm = categoriesVm()
        answer(PARENT)
        fun each() = writes(
            { vm.setPin("1234") }, { vm.setHideNewCategories(true) }, { vm.createCustomCategory("x") },
            { vm.unhideChannel(CustomizeKeys.channel(adultCh)) },
        )
        assertEquals(listOf("pin 1", "new categories 1", "create 1", "hide item 1"), each())
        switchTo(KIDS)
        assertEquals(emptyList<String>(), each())
        answer(KIDS)
        // Phase 10O Stage 6A (KIDS-SETTINGS-ACCESS-001): a Kids profile sets its Customize lock only after a parent's
        // profile PIN (see ParentAccessGuardTest); no parent here has one, so the lock is not saved.
        assertEquals("the parent's hidden channel is not Kids' to show", listOf("new categories 2", "create 2"), each())
        assertEquals(listOf("hide item 2"), writes({ vm.unhideChannel(CustomizeKeys.channel(bbc)) }))
    }

    @Test fun `a range ended on the parent's row changes nothing for Kids, one on their own row does`() {
        val vm = categoriesVm()
        answer(PARENT); answer(KIDS)
        val parents = vm.row("News")
        switchTo(KIDS)
        val own = vm.row("News")
        fun each(end: CustomizeCatRow) = writes(
            { vm.beginRange(own); vm.applyRange(end, true); vm.cancelRange() },
            { vm.beginMoveRange(own); vm.moveRange(end, MoveKind.TOP); vm.cancelRange() },
        )
        fun renamed(end: CustomizeCatRow): Int { vm.beginRenameRange(own); return (vm.finishRenameRange(end)?.size ?: 0).also { vm.cancelRange() } }
        assertEquals(emptyList<String>() to 0, each(parents) to renamed(parents))
        assertEquals(listOf("hide range 2", "order 2") to 1, each(own) to renamed(own))
    }

    @Test fun `the screen is started over on every change, which closes its dialogs and locks it again`() {
        val vm = categoriesVm()
        val before = vm.profileStops.value
        switchTo(KIDS)
        assertEquals(before + 1, vm.profileStops.value)
        background.launch { transitions.changing(KIDS, KIDS) {} }; settle()
        assertEquals("the same profile again is no change", before + 1, vm.profileStops.value)
        switchTo(PARENT)
        assertEquals(before + 2, vm.profileStops.value)
    }

    // ---- selections ----

    @Test fun `an open category, a range and a bulk rename end with the profile, also away and back`() {
        for (away in listOf(listOf(KIDS), listOf(KIDS, PARENT), listOf(KIDS, KIDS_2, PARENT))) {
            answer(PARENT); answer(KIDS); answer(KIDS_2)
            val vm = categoriesVm()
            watch(vm.rangeAnchorKey)
            vm.openItems(vm.row("XXX Adults"))
            vm.beginRenameRange(vm.row("News"))
            vm.finishRenameRange(vm.row("XXX Adults"))
            vm.beginRange(vm.row("News"))
            settle()
            assertEquals("XXX Adults", vm.selectedCategory.value?.displayName)
            assertEquals(BulkRenameSession.Screen.CHOICE, vm.bulk.screen.value)
            assertEquals(2, vm.bulk.entries.value.size)
            away.forEach(::switchTo)
            assertNull("$away", vm.selectedCategory.value)
            assertNull("$away", vm.rangeAnchorKey.value)
            assertEquals("$away", BulkRenameSession.Screen.NONE, vm.bulk.screen.value)
            assertEquals("$away", 0, vm.bulk.entries.value.size)
            switchTo(PARENT)
        }
    }

    @Test fun `accepted bulk renames and a bulk restore are not saved for the next profile`() {
        for (switched in listOf(false, true)) {
            switchTo(PARENT); answer(PARENT); answer(KIDS)
            val vm = categoriesVm()
            fun begin() { vm.beginRenameRange(vm.row("News")); vm.finishRenameRange(vm.row("News")); settle() }
            begin()
            vm.bulk.submitRules(listOf(addPrefix), RenameRules.Options())
            settleUntil("the review") { vm.bulk.screen.value == BulkRenameSession.Screen.REVIEW }
            vm.bulk.applyAll()
            assertEquals(1, vm.bulk.accepted.value.size)
            if (switched) switchTo(KIDS)
            assertEquals("switched=$switched", if (switched) 0 else 1, vm.bulk.accepted.value.size)
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("bulk 1"), writes({ vm.bulk.done() }))
            if (switched) switchTo(PARENT)
            begin()
            if (switched) switchTo(KIDS)
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("restore 1"), writes({ vm.bulk.confirmRestore() }))
        }
    }

    @Test fun `an ended bulk rename saves nothing, also after away and back`() {
        val vm = categoriesVm()
        answer(PARENT); answer(KIDS)
        fun each() = writes({ vm.bulk.done() }, { vm.bulk.confirmRestore() })
        fun begin() {
            vm.beginRenameRange(vm.row("News")); vm.finishRenameRange(vm.row("News")); settle()
            vm.bulk.submitRules(listOf(addPrefix), RenameRules.Options())
            settleUntil("the review") { vm.bulk.screen.value == BulkRenameSession.Screen.REVIEW }
            vm.bulk.applyAll()
        }
        begin()
        switchTo(KIDS); switchTo(PARENT)
        assertEquals(emptyList<String>(), each())
        begin()
        assertEquals("a new one", listOf("bulk 1", "restore 1"), each())
    }

    @Test fun `accepted item renames and an item restore are not saved for the next profile, with the same category open`() {
        for (switched in listOf(false, true)) {
            switchTo(PARENT); answer(PARENT); answer(KIDS)
            val parent = categoriesVm()
            val vm = itemsVm()
            val shown = Rows(vm.items)
            fun openNews() { open(parent, vm, parent.row("News")); elapse(SEARCH_DEBOUNCE) }
            fun begin() { vm.beginRenameRange(shown.items[0]); vm.finishRenameRange(shown.items[0]); settle() }
            openNews(); begin()
            vm.bulk.submitRules(listOf(addPrefix), RenameRules.Options())
            settleUntil("the review") { vm.bulk.screen.value == BulkRenameSession.Screen.REVIEW }
            vm.bulk.applyAll()
            assertEquals(1, vm.bulk.accepted.value.size)
            if (switched) { switchTo(KIDS); openNews() }
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("bulk 1"), writes({ vm.bulk.done() }))
            if (switched) { switchTo(PARENT); openNews() }
            begin()
            if (switched) { switchTo(KIDS); openNews() }
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("restore items 1"), writes({ vm.bulk.confirmRestore() }))
        }
    }

    private val addPrefix = RenameRules.Rule(RenameRules.Action.ADD, RenameRules.Placement.PREFIX, value = "New ")

    @Test fun `a bulk rename preview still being worked out does not open for the next profile`() {
        val vm = categoriesVm()
        answer(PARENT); answer(KIDS)
        var hold: (suspend () -> Unit)? = null
        val stored = customizations
        every { customize.observe(PARENT, MediaType.LIVE) } answers {
            flow { hold?.also { hold = null }?.invoke(); stored.collect { emit(it.getValue(PARENT to MediaType.LIVE)) } }
        }
        late(
            expected = BulkRenameSession.Screen.REVIEW, nothing = BulkRenameSession.Screen.NONE,
            hold = { pause ->
                vm.bulk.close()
                vm.beginRenameRange(vm.row("News")); vm.finishRenameRange(vm.row("News")); settle()
                hold = pause
            },
            begin = { vm.bulk.autoCleanup() },
            result = { vm.bulk.screen.value.takeIf { it != BulkRenameSession.Screen.CHOICE } ?: BulkRenameSession.Screen.NONE },
        )
    }

    // ---- one category's items ----

    @Test fun `the parent's open category shows Kids nothing, while they load and after`() {
        val parent = categoriesVm()
        answer(PARENT)
        val vm = itemsVm()
        val shown = Rows(vm.items)
        open(parent, vm, parent.row("XXX Adults"))
        elapse(SEARCH_DEBOUNCE)
        assertEquals(listOf("Adult channel"), shown.items.map { it.displayName })
        switchTo(KIDS); elapse(SEARCH_DEBOUNCE)
        assertEquals("while they load", emptyList<String>(), shown.items.map { it.displayName })
        answer(KIDS); elapse(SEARCH_DEBOUNCE)
        assertEquals(emptyList<String>(), shown.items.map { it.displayName })
        assertNull(vm.catInfo.value)
        open(parent, vm, parent.row("News")); elapse(SEARCH_DEBOUNCE)
        assertEquals("Kids' own", listOf("BBC", "Sport"), shown.items.map { it.displayName })
    }

    @Test fun `an item change made on the parent's row is never saved for Kids, whose own rows still save`() {
        val parent = categoriesVm()
        answer(PARENT); answer(KIDS)
        val vm = itemsVm()
        val shown = Rows(vm.items)
        fun openNews(): CustomizeItemRow {
            open(parent, vm, parent.row("News")); elapse(SEARCH_DEBOUNCE)
            return shown.items.first()
        }
        fun each(row: CustomizeItemRow) = writes(
            { vm.setItemHidden(row, true) }, { vm.renameItem(row, "x") }, { vm.moveTo(row, "custom:p", keepInOrigin = false) },
            { vm.moveToEdge(row, top = false) },
        )
        val parentsRow = openNews()
        assertEquals(listOf("hide item 1", "rename item 1", "append 1", "moved 1", "item order 1"), each(parentsRow))
        switchTo(KIDS)
        assertEquals("nothing open", emptyList<String>(), each(parentsRow))
        assertEquals(emptyList<String>(), writes({ vm.createCustomCategory("x") }))
        val kidsRow = openNews()
        assertEquals("the parent's row, with the same category open", emptyList<String>(), each(parentsRow))
        assertEquals(listOf("hide item 2", "rename item 2", "append 2", "moved 2", "item order 2"), each(kidsRow))
        assertEquals(listOf("create 2"), writes({ vm.createCustomCategory("x") }))
    }

    @Test fun `nothing is saved in a category another profile opened, also while the next profile loads`() {
        val parent = categoriesVm()
        answer(PARENT)
        val vm = itemsVm()
        val shown = Rows(vm.items)
        val parents = CustomizeItemsViewModel.CatInfo(news.id, CustomizeKeys.category(news), MediaType.LIVE, listOf(1L), PARENT)
        open(parent, vm, parent.row("News")); elapse(SEARCH_DEBOUNCE)
        val row = shown.items.first()
        fun each() = writes({ vm.setItemHidden(row, true) }, { vm.createCustomCategory("x") })
        fun renaming(): Boolean {
            vm.bulkRenameAll(autocleanup = false); settle()
            return (vm.bulk.screen.value != BulkRenameSession.Screen.NONE).also { vm.bulk.close() }
        }
        assertEquals(listOf("hide item 1", "create 1") to true, each() to renaming())
        switchTo(KIDS)
        vm.open(parents); settle()
        assertEquals("while they load", emptyList<String>() to false, each() to renaming())
        answer(KIDS)
        assertEquals("loaded", emptyList<String>() to false, each() to renaming())
        vm.open(parents.copy(profileId = KIDS)); settle()
        assertEquals("their own category, the parent's row", listOf("create 2") to true, each() to renaming())
    }

    @Test fun `a move still being worked out is not saved for another profile`() {
        for (to in listOf(null, KIDS)) {
            switchTo(PARENT); answer(PARENT); answer(KIDS)
            val parent = categoriesVm()
            val vm = itemsVm()
            val shown = Rows(vm.items)
            open(parent, vm, parent.row("News")); elapse(SEARCH_DEBOUNCE)
            val slow = gate()
            coEvery { channelDao.snapshotByCategoryManual(any(), any(), any(), any()) } coAnswers {
                withContext(NonCancellable) { slow.await() }
                listOf(bbc, sport)
            }
            saved.clear()
            val job = startedBy(vm) { vm.moveToEdge(shown.items.first(), top = false); settle() }
            if (to != null) switchTo(to)
            slow.complete(Unit)
            settleUntil("the move to finish") { job.isCompleted }
            assertEquals("to=$to", if (to == null) listOf("item order 1") else emptyList(), saved)
        }
    }

    @Test fun `a whole-category rename still being read does not open for the next profile`() {
        answer(PARENT); answer(KIDS)
        val parent = categoriesVm()
        val vm = itemsVm()
        late(
            expected = listOf("BBC", "Sport"), nothing = emptyList(),
            hold = { pause ->
                vm.bulk.close()
                coEvery { channelDao.snapshotByCategoryManual(any(), any(), any(), any()) } coAnswers { pause(); listOf(bbc, sport) }
                open(parent, vm, parent.row("News"))
            },
            begin = { vm.bulkRenameAll(autocleanup = false); settle() },
            result = { if (vm.bulk.screen.value == BulkRenameSession.Screen.NONE) emptyList() else vm.bulk.entries.value.map { it.second } },
        )
    }

    @Test fun `a range in the items list and its bulk rename end with the profile`() {
        val parent = categoriesVm()
        answer(PARENT); answer(KIDS)
        val vm = itemsVm()
        val shown = Rows(vm.items)
        open(parent, vm, parent.row("News")); elapse(SEARCH_DEBOUNCE)
        vm.beginRenameRange(shown.items[0]); vm.finishRenameRange(shown.items[1])
        vm.beginRange(shown.items[0]); settle()
        assertEquals(2, vm.bulk.entries.value.size)
        switchTo(KIDS); switchTo(PARENT)
        assertNull(vm.catInfo.value)
        assertNull(vm.rangeAnchorKey.value)
        assertEquals(0, vm.bulk.entries.value.size)
        assertEquals(BulkRenameSession.Screen.NONE, vm.bulk.screen.value)
    }

    @Test fun `Kids do not see adult titles in their own folder, the parent does`() {
        val parent = categoriesVm()
        answer(PARENT); answer(KIDS)
        val vm = itemsVm()
        val shown = Rows(vm.items)
        open(parent, vm, parent.row("Parent's folder")); elapse(SEARCH_DEBOUNCE)
        assertEquals(listOf("BBC", "Sport", "Adult channel"), shown.items.map { it.displayName })
        vm.bulkRenameAll(autocleanup = false); settle()
        assertEquals(listOf("BBC", "Adult channel"), vm.bulk.entries.value.map { it.second })
        vm.bulk.close()
        switchTo(KIDS)
        open(parent, vm, parent.row("Kids' folder")); elapse(SEARCH_DEBOUNCE)
        assertEquals(listOf("BBC", "Sport"), shown.items.map { it.displayName })
        vm.bulkRenameAll(autocleanup = false); settle()
        assertEquals(listOf("BBC"), vm.bulk.entries.value.map { it.second })
    }

    @Test fun `an item range ended on the parent's row changes nothing for Kids, one on their own row does`() {
        val parent = categoriesVm()
        answer(PARENT); answer(KIDS)
        val vm = itemsVm()
        val shown = Rows(vm.items)
        open(parent, vm, parent.row("News")); elapse(SEARCH_DEBOUNCE)
        val parents = shown.items.first()
        switchTo(KIDS)
        open(parent, vm, parent.row("News")); elapse(SEARCH_DEBOUNCE)
        val own = shown.items.first()
        fun each(end: CustomizeItemRow) = writes(
            { vm.beginRange(own); vm.applyRange(end, true); vm.cancelRange() },
            { vm.beginMoveRange(own); vm.moveRange(end, MoveKind.BOTTOM); vm.cancelRange() },
        )
        fun renamed(end: CustomizeItemRow): Int { vm.beginRenameRange(own); return (vm.finishRenameRange(end)?.size ?: 0).also { vm.cancelRange() } }
        assertEquals(emptyList<String>() to 0, each(parents) to renamed(parents))
        assertEquals(listOf("hide items 2", "item order 2") to 1, each(own) to renamed(own))
    }

    @Test fun `Kids do not see a title that cannot be classified, a deleted Kids profile sees none, and unreadable rules show none`() {
        val row = MutableStateFlow<ProfileEntity?>(ProfileEntity(id = KIDS, name = "Kids", avatarColor = 0, isKids = true))
        every { profileDao.observeById(KIDS) } returns row
        every { customMembers.pagingChannels(any(), any(), any()) } answers { channels(null, listOf(bbc, sport.copy(categoryId = 99), bbc.copy(id = 9, name = "No group", categoryId = null, remoteId = "9"))) }
        val vm = itemsVm()
        val shown = Rows(vm.items)
        answer(PARENT); answer(KIDS)
        fun list(profile: Long): List<String> {
            vm.open(CustomizeItemsViewModel.CatInfo(null, "custom:k", MediaType.LIVE, listOf(1L), profile)); elapse(SEARCH_DEBOUNCE)
            return shown.items.map { it.displayName }
        }
        assertEquals("the parent", listOf("BBC", "Sport", "No group"), list(PARENT))
        assertEquals("a category opened by another profile", emptyList<String>(), list(KIDS))
        switchTo(KIDS)
        assertEquals(listOf("BBC", "No group"), list(KIDS))
        row.value = null; elapse(SEARCH_DEBOUNCE)
        assertEquals("deleted", emptyList<String>(), shown.items.map { it.displayName })
        val readable = flowOf(listOf(news))
        every { categoryDao.observe(any(), any()) } answers { flow { throw java.io.IOException("unreadable") } }
        switchTo(PARENT)
        assertEquals("unreadable", emptyList<String>(), list(PARENT))
        vm.close(); settle(); every { categoryDao.observe(any(), any()) } returns readable
        assertEquals("readable again", listOf("BBC", "Sport", "No group"), list(PARENT))
    }

    /** Opens one category straight after another. [hold] makes one of the second one's reads wait. */
    private fun straightAfter(hold: (slow: suspend () -> Unit) -> Unit, check: (List<CustomizeItemRow>) -> Unit, then: (List<CustomizeItemRow>) -> Unit) {
        every { contentOrder.observeContextKeys(any(), any()) } returns flowOf(listOf("custom:p", "custom:q"))
        val vm = itemsVm()
        val shown = Rows(vm.items)
        answer(PARENT)
        fun go(key: String, category: Long?) {
            vm.open(CustomizeItemsViewModel.CatInfo(category, key, MediaType.LIVE, listOf(1L), PARENT)); elapse(SEARCH_DEBOUNCE)
        }
        go("custom:p", null)
        assertEquals(listOf("BBC" to false, "Sport" to false, "Adult channel" to true), shown.items.map { it.displayName to it.hidden })
        val slow = gate()
        hold { slow.await() }
        go(CustomizeKeys.category(adultLive), adultLive.id)
        check(shown.items)
        slow.complete(Unit); elapse(SEARCH_DEBOUNCE)
        then(shown.items)
    }

    @Test fun `one category's items are not shown while the next one's rules are read`() = straightAfter(
        hold = { slow ->
            val categories = listOf(news, adultLive)
            every { categoryDao.observe(any(), any()) } answers { flow { slow(); emit(categories) } }
        },
        check = { assertEquals(emptyList<String>(), it.map { row -> row.displayName }) },
        then = { assertEquals(listOf("Adult channel"), it.map { row -> row.displayName }) },
    )

    @Test fun `one category's items are not shown while the next one's page is read`() = straightAfter(
        hold = { slow ->
            every { channelDao.pagingByCategory(any()) } answers { channels(firstArg(), before = slow) }
            every { channelDao.pagingByCategoryManual(any(), any(), any()) } answers { channels(firstArg(), before = slow) }
        },
        check = { assertEquals(emptyList<String>(), it.map { row -> row.displayName }) },
        then = { assertEquals(listOf("Adult channel"), it.map { row -> row.displayName }) },
    )

    @Test fun `one category's settings are not used while the next one's are read`() = straightAfter(
        hold = { slow ->
            val own = customizations.value.getValue(PARENT to MediaType.LIVE)
            every { customize.observe(any(), any()) } answers { flow { slow(); emit(own) } }
        },
        check = { assertEquals(listOf("Adult channel" to false), it.map { row -> row.displayName to row.hidden }) },
        then = { assertEquals(listOf("Adult channel" to true), it.map { row -> row.displayName to row.hidden }) },
    )

    @Test fun `one category's manual order is not used while the next one's is read`() {
        every { channelDao.pagingByCategoryManual(any(), any(), any()) } answers { channels(firstArg(), listOf(adultCh.copy(name = "Manual order"))) }
        // The first category is a provider one here: a custom one always has its own order.
        every { contentOrder.observeContextKeys(any(), any()) } returns flowOf(listOf(CustomizeKeys.category(adultLive)))
        val vm = itemsVm()
        val shown = Rows(vm.items)
        answer(PARENT)
        fun go(category: Long, key: String) {
            vm.open(CustomizeItemsViewModel.CatInfo(category, key, MediaType.LIVE, listOf(1L), PARENT)); elapse(SEARCH_DEBOUNCE)
        }
        go(adultLive.id, CustomizeKeys.category(adultLive))
        assertEquals(listOf("Manual order"), shown.items.map { it.displayName })
        val slow = gate()
        every { contentOrder.observeContextKeys(any(), any()) } answers { flow { slow.await(); emit(listOf("other")) } }
        go(adultLive.id, "other")
        assertEquals("not known yet", listOf("Adult channel"), shown.items.map { it.displayName })
        slow.complete(Unit); elapse(SEARCH_DEBOUNCE)
        assertEquals("its own", listOf("Manual order"), shown.items.map { it.displayName })
    }

    @Test fun `a category's manual order comes back after it could not be read`() {
        every { channelDao.pagingByCategoryManual(any(), any(), any()) } answers { channels(firstArg(), listOf(bbc.copy(name = "Manual order"))) }
        every { contentOrder.observeContextKeys(any(), any()) } answers { flow { throw java.io.IOException("unreadable") } }
        val vm = itemsVm()
        val shown = Rows(vm.items)
        answer(PARENT)
        val key = CustomizeKeys.category(news)
        fun list(): List<String> {
            vm.open(CustomizeItemsViewModel.CatInfo(news.id, key, MediaType.LIVE, listOf(1L), PARENT)); elapse(SEARCH_DEBOUNCE)
            return shown.items.map { it.displayName }
        }
        assertEquals("the provider's order", listOf("BBC", "Sport"), list())
        vm.close(); settle()
        every { contentOrder.observeContextKeys(any(), any()) } returns flowOf(listOf(key))
        assertEquals(listOf("Manual order"), list())
    }

    @Test fun `the parent's Move to list is not kept for Kids`() {
        every { customMembers.observeCountsByContexts(any(), any(), any(), any()) } returns flowOf(emptyList())
        val parent = categoriesVm()
        answer(PARENT); answer(KIDS)
        val vm = itemsVm()
        Rows(vm.items)
        open(parent, vm, parent.row("News"))
        val dialog = background.launch { vm.moveTargets.collect {} }; settle()
        assertEquals(listOf("Parent's folder"), vm.moveTargets.value.map { it.displayName })
        dialog.cancel(); elapse(10_000)
        switchTo(KIDS)
        assertEquals(emptyList<String>(), vm.moveTargets.value.map { it.displayName })
        open(parent, vm, parent.row("News"))
        watch(vm.moveTargets)
        assertEquals(listOf("Kids' folder"), vm.moveTargets.value.map { it.displayName })
    }
}
