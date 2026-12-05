package tv.own.owntv.core.catalog

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.DatedTitleRow
import tv.own.owntv.core.database.dao.VodSortSql
import tv.own.owntv.core.database.recovery.RecoveryFixture
import tv.own.owntv.core.profiles.SectionRules
import tv.own.owntv.core.sync.ProviderPositions
import tv.own.owntv.features.settings.data.SettingsRepository.SortMode
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Movies / Series default sort (approved with Option 3): Date added (newest first) when the profile can see a dated
 * title, else playlist order; a saved choice always wins and skips the lookup; the default is decided once per screen
 * visit, never by a sync while browsing. Date added itself is unchanged and checked here on SQLite with the real
 * schema 39: ties, missing dates, new titles, recently updated series, the provider-position planner and paging.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VodDefaultSortTest {

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    // ---------- policy ----------

    @Test fun `missing or unknown saved values are 'not chosen', every real mode is a choice`() {
        assertNull(VodSortDefaults.parseSaved(null))
        assertNull("an invalid stored value is treated as not chosen", VodSortDefaults.parseSaved("NAME"))
        SortMode.entries.forEach { assertEquals(it, VodSortDefaults.parseSaved(it.name)) }
    }

    @Test fun `a saved choice always wins, otherwise the automatic default, unknown until known`() {
        SortMode.entries.forEach { assertEquals(it, VodSortDefaults.effective(saved = it, automatic = SortMode.DATE_ADDED)) }
        assertEquals(SortMode.DATE_ADDED, VodSortDefaults.effective(null, VodSortDefaults.automatic(true)))
        assertEquals(SortMode.PLAYLIST, VodSortDefaults.effective(null, VodSortDefaults.automatic(false)))
        assertNull(VodSortDefaults.effective(null, null))
    }

    private fun rules(hiddenItems: Set<String> = emptySet(), hiddenCategories: Set<Long> = emptySet(), sources: List<Long> = listOf(1), profile: Long = 1) =
        SectionRules(
            profileId = profile, sourceIds = sources,
            customizations = SectionCustomizations(hiddenItems = hiddenItems.associateWith { it }),
            hiddenCategoryIds = hiddenCategories, isKids = false, knownCategoryIds = emptySet(),
        )

    private fun row(remote: String, cat: Long? = null, source: Long = 1) = DatedTitleRow(source, remote, "n$remote", cat)

    @Test fun `individually hidden titles never count, and the read is bounded by their number`() = runTest {
        val r = rules(hiddenItems = setOf(CustomizeKeys.item(1, "a", "na"), CustomizeKeys.item(1, "b", "nb")))
        var askedFor = -1
        val onlyHidden = VodSortDefaults.hasVisibleDatedTitle(r.customizations.hiddenItems.size, { limit -> askedFor = limit; listOf(row("a"), row("b")) }, r::shows)
        assertFalse("the only dated titles are hidden one by one", onlyHidden)
        assertEquals("hidden + 1 rows: an existence check, never a scan", 3, askedFor)
        assertTrue(VodSortDefaults.hasVisibleDatedTitle(2, { listOf(row("a"), row("b"), row("c")) }, r::shows))
    }

    @Test fun `Kids or hidden categories - a dated title only there does not make the default Date added`() = runTest {
        val kids = rules(hiddenCategories = setOf(66))
        assertFalse(VodSortDefaults.hasVisibleDatedTitle(0, { listOf(row("x", cat = 66)) }, kids::shows))
        assertTrue(VodSortDefaults.hasVisibleDatedTitle(0, { listOf(row("x", cat = 5)) }, kids::shows))
        assertFalse("empty catalogue", VodSortDefaults.hasVisibleDatedTitle(0, { emptyList() }, kids::shows))
    }

    @Test fun `Move - Cancel restores a saved choice, forgets an automatic default, keeps a saved playlist order`() {
        assertEquals(VodSortBeforeMove.Restore.CHOICE, VodSortBeforeMove.onCancel(VodSortBeforeMove(SortMode.ALPHA, saved = true)))
        assertEquals(VodSortBeforeMove.Restore.AUTOMATIC, VodSortBeforeMove.onCancel(VodSortBeforeMove(SortMode.DATE_ADDED, saved = false)))
        assertEquals(VodSortBeforeMove.Restore.AUTOMATIC, VodSortBeforeMove.onCancel(VodSortBeforeMove(SortMode.PLAYLIST, saved = false)))
        assertEquals(VodSortBeforeMove.Restore.NOTHING, VodSortBeforeMove.onCancel(VodSortBeforeMove(SortMode.PLAYLIST, saved = true)))
    }

    @Test fun `button cycle is unchanged - Date added leads on to playlist order`() {
        listOf("features/movies/MovieViewModel.kt", "features/series/SeriesViewModel.kt").forEach { f ->
            val toggle = source(f).substringAfter("fun toggleSort()").substringBefore("\n    }\n")
            assertTrue(f, toggle.contains("SettingsRepository.SortMode.PLAYLIST -> SettingsRepository.SortMode.ALPHA"))
            assertTrue(f, toggle.contains("SettingsRepository.SortMode.ALPHA -> SettingsRepository.SortMode.RATING"))
            assertTrue(f, toggle.contains("SettingsRepository.SortMode.RATING -> SettingsRepository.SortMode.DATE_ADDED"))
            assertTrue(f, toggle.contains("SettingsRepository.SortMode.DATE_ADDED -> SettingsRepository.SortMode.PLAYLIST"))
        }
    }

    // ---------- the screens' flow ----------

    private data class Scoped(val profile: Long, val sources: List<Long>, val hidden: Set<Long> = emptySet())

    @Test fun `a saved choice skips the dated-title lookup entirely`() = runTest {
        var lookups = 0
        val out = VodSortDefaults.effectiveSort(
            saved = MutableStateFlow(SortMode.ALPHA), rules = MutableStateFlow(Scoped(1, listOf(1))),
            scopeOf = { it.profile to it.sources }, automatic = { lookups++; SortMode.DATE_ADDED },
        )
        val seen = mutableListOf<SortMode?>()
        val job = launch { out.toList(seen) }
        runCurrent(); job.cancel()
        assertEquals(listOf<SortMode?>(SortMode.ALPHA), seen)
        assertEquals(0, lookups)
    }

    @Test fun `a sync while browsing never changes the order, a profile or playlist change does`() = runTest {
        var lookups = 0
        var dated = true
        val rulesFlow = MutableStateFlow<Scoped?>(null)
        val out = VodSortDefaults.effectiveSort(
            saved = MutableStateFlow(null), rules = rulesFlow,
            scopeOf = { it.profile to it.sources }, automatic = { lookups++; VodSortDefaults.automatic(dated) },
        )
        val seen = mutableListOf<SortMode?>()
        val job = launch { out.toList(seen) }
        runCurrent()
        assertEquals("rules not loaded: the list waits", listOf<SortMode?>(null), seen)
        rulesFlow.value = Scoped(1, listOf(1)); runCurrent()
        dated = false // a sync removed every dated title...
        rulesFlow.value = Scoped(1, listOf(1), hidden = setOf(9)); runCurrent() // ...and its categories re-emitted the rules
        assertEquals("same profile and playlists: not looked up again", 1, lookups)
        assertEquals(SortMode.DATE_ADDED, seen.last())
        rulesFlow.value = Scoped(2, listOf(1)); runCurrent() // profile switch
        assertEquals(2, lookups)
        assertEquals(SortMode.PLAYLIST, seen.last())
        rulesFlow.value = Scoped(2, listOf(1, 3)); runCurrent() // a playlist added to the profile
        assertEquals(3, lookups)
        job.cancel()
    }

    @Test fun `the next screen visit re-evaluates (a fresh collection), and a saved choice cleared by Move-cancel returns to automatic`() = runTest {
        var lookups = 0
        val saved = MutableStateFlow<SortMode?>(SortMode.PLAYLIST)
        val rulesFlow = MutableStateFlow<Scoped?>(Scoped(1, listOf(1)))
        val out = VodSortDefaults.effectiveSort(saved, rulesFlow, { it.profile to it.sources }) { lookups++; SortMode.DATE_ADDED }
        val seen = mutableListOf<SortMode?>()
        val job = launch { out.toList(seen) }
        runCurrent()
        saved.value = null; runCurrent()
        assertEquals(SortMode.DATE_ADDED, seen.last())
        job.cancel()
        val visit2 = launch { out.toList(mutableListOf()) }
        runCurrent(); visit2.cancel()
        assertEquals("one lookup per visit", 2, lookups)
    }

    // ---------- SQLite, real schema 39 ----------

    companion object {
        private lateinit var conn: Connection

        @JvmStatic @BeforeClass fun open() {
            conn = DriverManager.getConnection("jdbc:sqlite::memory:")
            RecoveryFixture.createSchema(conn)
        }

        @JvmStatic @AfterClass fun close() = conn.close()

        const val MOVIES_DATE_ORDER = "ORDER BY addedAt DESC, sortOrder DESC, id DESC"
    }

    @Before fun clean() {
        conn.createStatement().use { it.executeUpdate("DELETE FROM movies"); it.executeUpdate("DELETE FROM series") }
    }

    private fun insert(table: String, id: Long, source: Long, addedAt: Long?, sortOrder: Int, cat: Long? = null, remote: String = "r$id") {
        val extra = if (table == "movies") ", streamUrl" else ""
        val extraVal = if (table == "movies") ", 'u'" else ""
        conn.prepareStatement("INSERT INTO $table (id, sourceId, categoryId, name, remoteId, addedAt, sortOrder$extra) VALUES (?, ?, ?, ?, ?, ?, ?$extraVal)").use { st ->
            st.setLong(1, id); st.setLong(2, source)
            if (cat == null) st.setNull(3, java.sql.Types.INTEGER) else st.setLong(3, cat)
            st.setString(4, "t$id"); st.setString(5, remote)
            if (addedAt == null) st.setNull(6, java.sql.Types.INTEGER) else st.setLong(6, addedAt)
            st.setInt(7, sortOrder)
            st.executeUpdate()
        }
    }

    private fun dated(sql: String, sources: List<Long>, hiddenCats: Collection<Long>, limit: Int): List<DatedTitleRow> {
        val hidden = VodSortDefaults.hiddenCategoryArg(hiddenCats)
        val expanded = sql.replace("(:sourceIds)", sources.joinToString(",", "(", ")") { "?" })
            .replace("(:hiddenCategoryIds)", hidden.joinToString(",", "(", ")") { "?" }).replace(":limit", "?")
        return conn.prepareStatement(expanded).use { st ->
            var i = 1
            sources.forEach { st.setLong(i++, it) }
            hidden.forEach { st.setLong(i++, it) }
            st.setInt(i, limit)
            st.executeQuery().use { rs ->
                buildList { while (rs.next()) add(DatedTitleRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4).takeIf { !rs.wasNull() })) }
            }
        }
    }

    private fun dateOrder(table: String, sources: List<Long>, limit: Int = 1000, offset: Int = 0): List<Long> =
        conn.prepareStatement("SELECT id FROM $table WHERE sourceId IN (${sources.joinToString(",")}) $MOVIES_DATE_ORDER LIMIT $limit OFFSET $offset")
            .use { st -> st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } } }

    private suspend fun automaticFor(sql: String, r: SectionRules) =
        VodSortDefaults.automatic(VodSortDefaults.hasVisibleDatedTitle(r.customizations.hiddenItems.size, { dated(sql, r.sourceIds, r.hiddenCategoryIds, it) }, r::shows))

    @Test fun `M3U-only (no dates) - playlist order, Xtream or Stalker (dated) - Date added, mixed - Date added`() = runTest {
        (1..5L).forEach { insert("movies", it, source = 1, addedAt = null, sortOrder = it.toInt()) } // M3U
        assertEquals(SortMode.PLAYLIST, automaticFor(VodSortSql.MOVIES_DATED, rules(sources = listOf(1))))
        insert("movies", 10, source = 2, addedAt = 1_700_000_000_000, sortOrder = 0) // Xtream/Stalker: provider "added"
        assertEquals(SortMode.DATE_ADDED, automaticFor(VodSortSql.MOVIES_DATED, rules(sources = listOf(2))))
        assertEquals("mixed playlists", SortMode.DATE_ADDED, automaticFor(VodSortSql.MOVIES_DATED, rules(sources = listOf(1, 2))))
        assertEquals("empty catalogue", SortMode.PLAYLIST, automaticFor(VodSortSql.MOVIES_DATED, rules(sources = listOf(9))))
    }

    @Test fun `Movies and Series are decided separately`() = runTest {
        insert("movies", 1, 1, addedAt = 1_000, sortOrder = 0)
        insert("series", 1, 1, addedAt = null, sortOrder = 0)
        assertEquals(SortMode.DATE_ADDED, automaticFor(VodSortSql.MOVIES_DATED, rules()))
        assertEquals(SortMode.PLAYLIST, automaticFor(VodSortSql.SERIES_DATED, rules()))
        clean()
        insert("movies", 1, 1, addedAt = null, sortOrder = 0)
        insert("series", 1, 1, addedAt = 1_000, sortOrder = 0)
        assertEquals(SortMode.PLAYLIST, automaticFor(VodSortSql.MOVIES_DATED, rules()))
        assertEquals(SortMode.DATE_ADDED, automaticFor(VodSortSql.SERIES_DATED, rules()))
    }

    @Test fun `a playlist gaining or losing dated content changes the default (at the next visit)`() = runTest {
        insert("movies", 1, 1, addedAt = null, sortOrder = 0)
        assertEquals(SortMode.PLAYLIST, automaticFor(VodSortSql.MOVIES_DATED, rules()))
        insert("movies", 2, 1, addedAt = 5_000, sortOrder = 1)
        assertEquals(SortMode.DATE_ADDED, automaticFor(VodSortSql.MOVIES_DATED, rules()))
        conn.createStatement().use { it.executeUpdate("DELETE FROM movies WHERE id = 2") }
        assertEquals(SortMode.PLAYLIST, automaticFor(VodSortSql.MOVIES_DATED, rules()))
    }

    @Test fun `hidden categories are excluded in SQL and hidden titles in the rule`() = runTest {
        insert("movies", 1, 1, addedAt = 1_000, sortOrder = 0, cat = 66, remote = "adult")
        insert("movies", 2, 1, addedAt = 1_000, sortOrder = 1, cat = 5, remote = "hid")
        assertEquals(1, dated(VodSortSql.MOVIES_DATED, listOf(1), setOf(66), 10).size)
        val r = rules(hiddenCategories = setOf(66), hiddenItems = setOf(CustomizeKeys.item(1, "hid", "t2")))
        assertEquals(SortMode.PLAYLIST, automaticFor(VodSortSql.MOVIES_DATED, r))
        assertEquals(SortMode.DATE_ADDED, automaticFor(VodSortSql.MOVIES_DATED, rules(hiddenCategories = setOf(66))))
    }

    @Test fun `the existence read uses the addedAt index and stops at its limit`() {
        (1..200L).forEach { insert("movies", it, 1, addedAt = it, sortOrder = it.toInt()) }
        assertEquals(3, dated(VodSortSql.MOVIES_DATED, listOf(1), emptySet(), 3).size)
        val plan = conn.createStatement().use { st ->
            st.executeQuery("EXPLAIN QUERY PLAN " + VodSortSql.MOVIES_DATED.replace("(:sourceIds)", "(1)").replace("(:hiddenCategoryIds)", "(-1)").replace(":limit", "3"))
                .use { rs -> buildList { while (rs.next()) add(rs.getString(4)) }.joinToString(" | ") }
        }
        assertTrue(plan, plan.contains("index_movies_sourceId_addedAt_sortOrder"))
        assertFalse(plan, plan.contains("SCAN movies"))
    }

    @Test fun `Date added - newest first, equal timestamps in reverse playlist order then id, undated last`() {
        insert("movies", 1, 1, addedAt = 100, sortOrder = 0)
        insert("movies", 2, 1, addedAt = 300, sortOrder = 1)
        insert("movies", 3, 1, addedAt = 300, sortOrder = 2)
        insert("movies", 4, 1, addedAt = null, sortOrder = 3)
        insert("movies", 5, 1, addedAt = null, sortOrder = 4)
        insert("movies", 6, 2, addedAt = 300, sortOrder = 2) // another playlist, same time and position
        assertEquals(listOf(6L, 3L, 2L, 1L, 5L, 4L), dateOrder("movies", listOf(1, 2)))
        assertEquals("deterministic", dateOrder("movies", listOf(1, 2)), dateOrder("movies", listOf(1, 2)))
        val newest = 400L
        insert("movies", 7, 1, addedAt = newest, sortOrder = 5) // newly added movie
        assertEquals(7L, dateOrder("movies", listOf(1, 2)).first())
    }

    @Test fun `a recently updated series (last_modified) moves up - Option A kept`() {
        insert("series", 1, 1, addedAt = 100, sortOrder = 0)
        insert("series", 2, 1, addedAt = 200, sortOrder = 1)
        assertEquals(listOf(2L, 1L), dateOrder("series", listOf(1)))
        conn.createStatement().use { it.executeUpdate("UPDATE series SET addedAt = 900 WHERE id = 1") } // a new episode
        assertEquals(listOf(1L, 2L), dateOrder("series", listOf(1)))
        val syncer = source("core/sync/XtreamSyncer.kt")
        assertTrue(syncer.contains("addedAt = (lastModified ?: added)?.takeIf { it > 0L }"))
        assertTrue(syncer.contains("addedAt = added?.takeIf { it > 0L }"))
    }

    @Test fun `the provider-position planner never changes the Date added order`() {
        val n = 60
        (0 until n).forEach { insert("movies", it + 1L, 1, addedAt = (it / 10) * 1_000L, sortOrder = it) } // ties of 10
        val before = dateOrder("movies", listOf(1))
        // The provider drops titles 3 and 4; the planner re-plans the stored positions of the rest.
        conn.createStatement().use { it.executeUpdate("DELETE FROM movies WHERE id IN (3, 4)") }
        val remaining = (0 until n).map { it + 1L }.filter { it != 3L && it != 4L }
        val stored = LongArray(remaining.size) { (remaining[it] - 1) }
        val plan = ProviderPositions.plan(stored, rewriteLimit = 0) // force a spacing pass: every value may move
        conn.prepareStatement("UPDATE movies SET sortOrder = ? WHERE id = ?").use { st ->
            remaining.forEachIndexed { i, id -> st.setInt(1, plan.values[i]); st.setLong(2, id); st.executeUpdate() }
        }
        assertEquals(before.filter { it != 3L && it != 4L }, dateOrder("movies", listOf(1)))
    }

    @Test fun `paging - pages of the Date added order never repeat or skip a title`() {
        (1..250L).forEach { insert("movies", it, 1 + it % 3, addedAt = (it % 7) * 10, sortOrder = (it % 11).toInt()) }
        val all = dateOrder("movies", listOf(1, 2, 3))
        val paged = (0 until 250 step 60).flatMap { dateOrder("movies", listOf(1, 2, 3), limit = 60, offset = it) }
        assertEquals(all, paged)
        assertEquals(250, paged.toSet().size)
    }

    // ---------- wiring ----------

    @Test fun `the Date added queries are unchanged`() {
        listOf("core/database/dao/MovieDao.kt", "core/database/dao/SeriesDao.kt").forEach { f ->
            val dao = source(f)
            val n = Regex(Regex.escape(MOVIES_DATE_ORDER)).findAll(dao).count()
            assertTrue("$f: browse, folder and folder-search Date added queries", n >= 3)
        }
    }

    @Test fun `wiring - screens list in the effective sort, wait while it is unknown, and never start as A-Z`() {
        listOf("features/movies/MovieViewModel.kt" to "savedSortMovies", "features/series/SeriesViewModel.kt" to "savedSortSeries").forEach { (f, saved) ->
            val vm = source(f)
            assertTrue(f, vm.contains("saved = settings.$saved,"))
            assertTrue(f, vm.contains("scopeOf = { it.profileId to it.sourceIds },"))
            assertTrue(f, vm.contains(").stateIn(viewModelScope, whileShown, null)"))
            assertTrue(f, vm.contains("distinctUntilChanged(), effectiveSort, _listRefresh,"))
            assertTrue(f, vm.contains("val sort = args.sort ?: return@currentPages flowOf()"))
            assertFalse("no A-Z starting value", vm.contains("SharingStarted.Eagerly, SettingsRepository.SortMode.ALPHA"))
            assertTrue(f, vm.contains("visible = r::shows,"))
        }
        val settings = source("features/settings/data/SettingsRepository.kt")
        assertTrue(settings.contains("val sortLive: Flow<SortMode> = prefsFlow { parseSort(it[Keys.SORT_LIVE], SortMode.PLAYLIST) }"))
        assertTrue("TV Guide unchanged", settings.contains("?: GuideSort.LIVE_TV"))
        val customize = source("features/customize/CustomizeViewModel.kt")
        assertTrue(customize.contains("MediaType.MOVIE -> vodSort(c, MediaType.MOVIE, settings.savedSortMovies)"))
        assertTrue(customize.contains("MediaType.LIVE -> settings.sortLive"))
    }

    @Test fun `backup keeps a saved choice and never invents one`() {
        val settings = source("features/settings/data/SettingsRepository.kt")
        assertTrue(settings.contains("Keys.SORT_MOVIES,") && settings.contains("Keys.SORT_SERIES, Keys.RESUME_MODE"))
        assertTrue("export writes only stored keys", settings.contains("backupStringKeys.forEach { k -> p[k]?.let { put(k.name, it) } }"))
        assertTrue("import writes only keys in the file", settings.contains("backupStringKeys.forEach { k -> if (o.has(k.name)) prefs[k] = o.getString(k.name) }"))
    }
}
