package tv.own.owntv.features.live

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.customize.CustomCategory
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CustomizeKeySql
import tv.own.owntv.core.database.dao.HiddenKeyRow
import tv.own.owntv.core.profiles.SectionRules

/**
 * Phase 10O Stage 6A (CHILD-FOLDER-COUNT-001 / FAV-COUNT-HIDDEN-001): the one rule Live TV, Movies and Series apply
 * before they list, count or label a rail key, and the counts that leave out what the list leaves out.
 */
class SectionAccessTest {
    // Kids profile 2 owns playlist 1 (categories 10 "Drama", 11 "XXX Adults" — adult, so hidden for Kids).
    private val kidsRules = SectionRules(
        profileId = 2, sourceIds = listOf(1), customizations = SectionCustomizations(
            customCategories = listOf(CustomCategory("custom:a", "Cartoons"), CustomCategory("custom:x", "XXX mix")),
        ),
        hiddenCategoryIds = setOf(11), isKids = true, knownCategoryIds = setOf(10, 11),
    )
    private val parentRules = SectionRules(
        profileId = 1, sourceIds = listOf(1, 7), customizations = SectionCustomizations(),
        hiddenCategoryIds = emptySet(), isKids = false, knownCategoryIds = setOf(10, 11, 12),
    )

    @Test fun `a folder of a playlist the profile does not own is never opened`() {
        assertFalse(kidsRules.authorizes(LiveKey.Folder(12)))
        assertEquals(LiveKey.All, effectiveKey(LiveKey.Folder(12), kidsRules))
        assertTrue(parentRules.authorizes(LiveKey.Folder(12)))
    }

    @Test fun `a hidden or Kids-adult folder is never opened`() {
        assertEquals(LiveKey.All, effectiveKey(LiveKey.Folder(11), kidsRules))
        assertEquals(LiveKey.Folder(10), effectiveKey(LiveKey.Folder(10), kidsRules))
        val hidden = parentRules.copy(hiddenCategoryIds = setOf(10))
        assertEquals(LiveKey.All, effectiveKey(LiveKey.Folder(10), hidden))
    }

    @Test fun `custom categories must be the profile's own, shown, and for Kids not adult-named`() {
        assertEquals(LiveKey.Custom("custom:a"), effectiveKey(LiveKey.Custom("custom:a"), kidsRules))
        assertEquals("adult name on Kids", LiveKey.All, effectiveKey(LiveKey.Custom("custom:x"), kidsRules))
        assertEquals("another profile's", LiveKey.All, effectiveKey(LiveKey.Custom("custom:a"), parentRules))
        val hidden = kidsRules.copy(customizations = kidsRules.customizations.copy(hiddenCategories = setOf("custom:a")))
        assertEquals("hidden", LiveKey.All, effectiveKey(LiveKey.Custom("custom:a"), hidden))
    }

    @Test fun `nothing but virtual lists is used while the rules are unknown`() {
        assertEquals(LiveKey.All, effectiveKey(LiveKey.Folder(10), null))
        assertEquals(LiveKey.All, effectiveKey(LiveKey.Custom("custom:a"), null))
        listOf(LiveKey.All, LiveKey.Favorites, LiveKey.History, LiveKey.Catchup).forEach { assertEquals(it, effectiveKey(it, null)) }
    }

    private fun row(id: Long, remoteId: String?, name: String, categoryId: Long?) = HiddenKeyRow(id, 1, remoteId, name, categoryId)

    @Test fun `hidden titles in scope are subtracted, once each, unless their category is already left out`() = runBlocking {
        val rules = parentRules.copy(
            hiddenCategoryIds = setOf(11),
            customizations = SectionCustomizations(hiddenItems = mapOf("1:r1" to "A", "1:r2" to "B", "1:Named" to "C", "1:r9" to "D")),
        )
        val rows = listOf(
            row(1, "r1", "A", 10), row(1, "r1", "A", 10), // the same row twice (two chunks): counted once
            row(2, "r2", "B", 11), // its category is hidden: the base count already left it out
            row(3, null, "Named", null), // keyed by name, no category: in scope
            row(4, "Named", "Other", 10), // provider id "Named": the same key "1:Named", hidden by the list too
        )
        assertEquals(3, hiddenRowsInScope(rules, emptyList(), { rows }) { { true } }) // rows 1, 3 and 4
    }

    @Test fun `only rows whose key really is a hidden key count, and the scope decides`() = runBlocking {
        val rules = parentRules.copy(customizations = SectionCustomizations(hiddenItems = mapOf("1:r1" to "A")))
        val rows = listOf(row(1, "r1", "A", 10), row(5, null, "r1", 10), row(6, "x", "r1", 10))
        // row 6's key is "1:x": a provider id that differs, although its name equals the hidden key's id.
        assertEquals(2, hiddenRowsInScope(rules, emptyList(), { rows }) { { true } })
        assertEquals(1, hiddenRowsInScope(rules, emptyList(), { rows }) { { it.id == 1L } })
    }

    @Test fun `moved-out titles leave their origin folder's count`() = runBlocking {
        val rules = parentRules.copy(customizations = SectionCustomizations(movedFromOrigin = mapOf("1:m1" to "1:drama")))
        val rows = listOf(row(7, "m1", "Moved", 10))
        assertEquals(1, hiddenRowsInScope(rules, listOf("1:m1"), { rows }) { { it.categoryId == 10L } })
        assertEquals("not counted out anywhere else", 0, hiddenRowsInScope(rules, emptyList(), { rows }) { { true } })
    }

    @Test fun `keys are looked up in chunks the database accepts`() = runBlocking {
        val many = (1..(CustomizeKeySql.CHUNK * 2 + 5)).associate { "1:r$it" to "T$it" }
        val rules = parentRules.copy(customizations = SectionCustomizations(hiddenItems = many))
        val sizes = mutableListOf<Int>()
        hiddenRowsInScope(rules, emptyList(), { keys -> sizes += keys.size; emptyList() }) { { true } }
        assertEquals(listOf(CustomizeKeySql.CHUNK, CustomizeKeySql.CHUNK, 5), sizes)
    }

    @Test fun `nothing is looked up when nothing is hidden or moved`() = runBlocking {
        var asked = false
        assertEquals(0, hiddenRowsInScope(parentRules, emptyList(), { asked = true; emptyList() }) { { true } })
        assertFalse(asked)
    }

    @Test fun `a visible count follows its base and never goes negative`() = runBlocking {
        val base = MutableStateFlow(6)
        assertEquals(5, visibleCount(base) { 1 }.first())
        assertEquals(0, visibleCount(flowOf(1)) { 3 }.first())
        assertEquals(listOf(0), visibleCount(flowOf(0)) { error("not asked for an empty base") }.toList())
    }
}
