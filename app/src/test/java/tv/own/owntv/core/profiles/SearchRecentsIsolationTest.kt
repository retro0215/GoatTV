package tv.own.owntv.core.profiles

import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Phase 10O Stage 6A — SEARCH-RECENT-SHARED-001: the device showed the customer's search terms on a Kids profile and
 * offered to clear them for everyone. Recent searches now belong to one profile each.
 */
class SearchRecentsIsolationTest : ProfileTransitionFixture() {
    private fun recents() {
        every { settings.recentSearches(PARENT) } returns flowOf(listOf("home alone", "Severance"))
        every { settings.recentSearches(KIDS) } returns flowOf(listOf("cartoons"))
    }

    @Test fun `each profile sees only its own recent searches, also right after a switch`() {
        recents()
        val vm = searchVm()
        answer(PARENT); answer(KIDS)
        watch(vm.recentSearches)
        assertEquals(listOf("home alone", "Severance"), vm.recentSearches.value)
        switchTo(KIDS)
        assertEquals(listOf("cartoons"), vm.recentSearches.value)
    }

    @Test fun `only a non-Kids profile adopts the old device-wide list`() {
        recents()
        val vm = searchVm()
        answer(PARENT); answer(KIDS)
        watch(vm.recentSearches)
        switchTo(KIDS)
        coVerify { settings.adoptLegacyRecentSearches(PARENT) }
        coVerify(exactly = 0) { settings.adoptLegacyRecentSearches(KIDS) }
    }

    @Test fun `clearing on Kids clears Kids' list only`() {
        recents()
        val vm = searchVm()
        answer(KIDS); switchTo(KIDS)
        watch(vm.recentSearches)
        vm.clearRecentSearches(); settle()
        coVerify { settings.clearRecentSearches(KIDS) }
        coVerify(exactly = 0) { settings.clearRecentSearches(PARENT) }
    }

    @Test fun `a search is filed under the profile that made it, even if a switch follows at once`() {
        recents()
        val vm = searchVm()
        answer(PARENT); answer(KIDS)
        watch(vm.recentSearches)
        vm.setQuery("Dune")
        vm.rememberCurrentQuery()
        switchTo(KIDS); settle()
        coVerify { settings.addRecentSearch(PARENT, "Dune") }
        coVerify(exactly = 0) { settings.addRecentSearch(KIDS, any()) }
    }

    @Test fun `the next profile starts with an empty query`() {
        recents()
        val vm = searchVm()
        answer(PARENT); answer(KIDS)
        watch(vm.query)
        vm.setQuery("Adult film")
        switchTo(KIDS)
        assertEquals("", vm.query.value)
    }
}
