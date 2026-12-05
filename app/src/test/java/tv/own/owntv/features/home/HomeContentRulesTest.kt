package tv.own.owntv.features.home

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.model.MediaType
import java.io.File

/**
 * BUG-018 (Phase 10A): Home's rails, the Top-10 cache, trailers and every Home action apply the profile's
 * hidden titles, hidden categories and Kids restrictions. Synthetic catalogue only.
 */
class HomeContentRulesTest {

    // ---- a synthetic catalogue: playlist 1, three movie and two series categories ----
    private val drama = CategoryEntity(id = 10, sourceId = 1, mediaType = MediaType.MOVIE, name = "Drama", remoteId = "d")
    private val adultMovies = CategoryEntity(id = 11, sourceId = 1, mediaType = MediaType.MOVIE, name = "XXX | Adults 18+", remoteId = "x")
    private val comedy = CategoryEntity(id = 12, sourceId = 1, mediaType = MediaType.MOVIE, name = "Comedy", remoteId = "c")
    private val kidsSeries = CategoryEntity(id = 20, sourceId = 1, mediaType = MediaType.SERIES, name = "Cartoons", remoteId = "k")
    private val adultSeries = CategoryEntity(id = 21, sourceId = 1, mediaType = MediaType.SERIES, name = "XXX | Adults 18+ Series", remoteId = "as")
    private val news = CategoryEntity(id = 30, sourceId = 1, mediaType = MediaType.LIVE, name = "News", remoteId = "n")
    private val adultLive = CategoryEntity(id = 31, sourceId = 1, mediaType = MediaType.LIVE, name = "XXX | Adults 18+ Live", remoteId = "xl")

    private fun movie(id: Long, cat: Long?) = MovieEntity(id = id, sourceId = 1, categoryId = cat, name = "Movie $id", remoteId = "m$id", streamUrl = "")
    private fun series(id: Long, cat: Long?) = SeriesEntity(id = id, sourceId = 1, categoryId = cat, name = "Show $id", remoteId = "s$id")
    private fun channel(id: Long, cat: Long?) = ChannelEntity(id = id, sourceId = 1, categoryId = cat, name = "Ch $id", streamUrl = "", remoteId = "c$id")

    private val dramaFilm = movie(1, drama.id)
    private val adultFilm = movie(2, adultMovies.id)
    private val comedyFilm = movie(3, comedy.id)
    private val uncategorised = movie(4, null)
    private val orphanFilm = movie(5, 999L) // category not among the profile's playlists
    private val cartoon = series(1, kidsSeries.id)
    private val adultShow = series(2, adultSeries.id)

    private fun rules(
        isKids: Boolean,
        movie: SectionCustomizations = SectionCustomizations(),
        series: SectionCustomizations = SectionCustomizations(),
        live: SectionCustomizations = SectionCustomizations(),
    ) = HomeContentRules.of(
        profileId = if (isKids) 2 else 1,
        isKids = isKids,
        liveCategories = listOf(news, adultLive),
        movieCategories = listOf(drama, adultMovies, comedy),
        seriesCategories = listOf(kidsSeries, adultSeries),
        live = live, movie = movie, series = series,
    )

    // ---- the shared rules ----

    @Test fun `a hidden title is refused on every rail, discovery and history alike`() {
        val r = rules(isKids = false, movie = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.movie(dramaFilm) to "Movie 1")))
        assertFalse(r.allowsMovie(dramaFilm))
        assertFalse(r.allowsMovieInDiscovery(dramaFilm))
        assertTrue(r.allowsMovieInDiscovery(comedyFilm))
        val s = rules(isKids = false, series = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.series(cartoon) to "Show 1")))
        assertFalse(s.allowsSeries(cartoon))
        assertFalse(s.allowsSeriesInDiscovery(cartoon))
    }

    @Test fun `a hidden category refuses every title in it`() {
        val r = rules(isKids = false, movie = SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(comedy))))
        assertFalse(r.allowsMovie(comedyFilm))
        assertFalse(r.allowsMovieInDiscovery(comedyFilm))
        assertTrue(r.allowsMovie(dramaFilm))
        val s = rules(isKids = false, series = SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(kidsSeries))))
        assertFalse(s.allowsSeriesInDiscovery(cartoon))
    }

    @Test fun `a Kids profile never gets an adult or unclassifiable title, on any rail`() {
        val k = rules(isKids = true)
        assertFalse(k.allowsMovie(adultFilm))
        assertFalse(k.allowsMovieInDiscovery(adultFilm))
        assertFalse(k.allowsSeries(adultShow))
        assertFalse("unknown category fails closed", k.allowsMovie(orphanFilm))
        assertTrue(k.allowsMovie(dramaFilm))
        assertTrue("no category stays allowed, as in Movies", k.allowsMovie(uncategorised))
        assertTrue(k.allowsSeriesInDiscovery(cartoon))
        assertFalse(k.allowsChannel(channel(7, adultLive.id)))
        assertTrue(k.allowsChannel(channel(8, news.id)))
    }

    @Test fun `an unrestricted profile keeps its authorized content - adult only leaves the discovery rails`() {
        val p = rules(isKids = false)
        assertTrue("history rails keep it", p.allowsMovie(adultFilm))
        assertFalse("discovery rails never show adult", p.allowsMovieInDiscovery(adultFilm))
        assertTrue(p.allowsMovie(orphanFilm))
        assertTrue(p.allowsChannel(channel(7, adultLive.id)))
        listOf(dramaFilm, comedyFilm, uncategorised).forEach { assertTrue(p.allowsMovieInDiscovery(it)) }
    }

    @Test fun `hidden channels use Live TV's own rules`() {
        val ch = channel(9, news.id)
        val r = rules(isKids = false, live = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(ch) to "Ch 9")))
        assertFalse(r.allowsChannel(ch))
        assertEquals(tv.own.owntv.core.content.LiveChannelAccess::class, r.live::class)
    }

    // ---- reading the rules: fresh, and fail closed ----

    private fun reader(
        profile: ProfileEntity?,
        movieCust: SectionCustomizations = SectionCustomizations(),
        failCustomizations: Boolean = false,
    ): HomeContentRulesReader {
        val profileDao = mockk<ProfileDao> { coEvery { getById(any()) } returns profile }
        val sourceDao = mockk<SourceDao> { coEvery { sourceIdsForProfile(any()) } returns listOf(1L) }
        val categoryDao = mockk<CategoryDao> {
            every { observe(any(), MediaType.MOVIE) } returns flowOf(listOf(drama, adultMovies, comedy))
            every { observe(any(), MediaType.SERIES) } returns flowOf(listOf(kidsSeries, adultSeries))
            every { observe(any(), MediaType.LIVE) } returns flowOf(listOf(news, adultLive))
        }
        val customize = mockk<CustomizationStore> {
            every { observe(any(), MediaType.MOVIE) } returns
                if (failCustomizations) flow { throw java.io.IOException("unreadable") } else flowOf(movieCust)
            every { observe(any(), MediaType.SERIES) } returns flowOf(SectionCustomizations())
            every { observe(any(), MediaType.LIVE) } returns flowOf(SectionCustomizations())
        }
        return HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao)
    }

    @Test fun `rules that cannot be established fail closed`() = runBlocking {
        assertNull("profile gone", reader(profile = null).forProfile(1))
        assertNull("no profile", reader(profile = ProfileEntity(id = 1, name = "P", avatarColor = 0)).forProfile(-1))
        assertNull("read failure", reader(ProfileEntity(id = 1, name = "P", avatarColor = 0), failCustomizations = true).forProfile(1))
    }

    @Test fun `rules are read from the database each time, Kids flag included`() = runBlocking {
        val kids = reader(ProfileEntity(id = 2, name = "Kids", avatarColor = 0, isKids = true)).forProfile(2)
        assertNotNull(kids)
        assertTrue(kids!!.isKids)
        assertFalse(kids.allowsMovieInDiscovery(adultFilm))
        val hidden = reader(
            ProfileEntity(id = 1, name = "P", avatarColor = 0),
            movieCust = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.movie(comedyFilm) to "x")),
        ).forProfile(1)!!
        assertFalse(hidden.allowsMovie(comedyFilm))
    }

    // ---- the Top-10 cache ----

    private fun key(rules: HomeContentRules, version: Long? = 1L, profile: Long = rules.profileId) =
        HomeTop10Cache.Key(profile, listOf(setOf(1L), setOf(1L), rules), version)

    @Test fun `a cached Top 10 is re-read and re-checked - a title a sync moved into a hidden category is dropped`() = runBlocking {
        val cached = listOf(dramaFilm, comedyFilm, uncategorised)
        // Since the ranking was cached, a sync moved the comedy title into the adult category and deleted another.
        val db = mapOf(dramaFilm.id to dramaFilm, comedyFilm.id to comedyFilm.copy(categoryId = adultMovies.id))
        val k = rules(isKids = true)
        val shown = HomeTop10Cache.revalidate(cached, { it.id }, { ids -> ids.mapNotNull(db::get) }, k::allowsMovieInDiscovery)
        assertEquals(listOf(dramaFilm), shown)
    }

    @Test fun `revalidation keeps the ranked order and costs one lookup`() = runBlocking {
        val cached = listOf(comedyFilm, dramaFilm, uncategorised)
        var lookups = 0
        val shown = HomeTop10Cache.revalidate(cached, { it.id }, { ids -> lookups++; listOf(uncategorised, dramaFilm, comedyFilm).filter { it.id in ids } }) { true }
        assertEquals(cached, shown)
        assertEquals(1, lookups)
        assertEquals(emptyList<MovieEntity>(), HomeTop10Cache.revalidate(emptyList<MovieEntity>(), { it.id }, { error("no lookup") }) { true })
    }

    @Test fun `a change to any rule, a profile switch or a Kids change makes the cache miss`() = runBlocking {
        val cache = HomeTop10Cache<List<MovieEntity>>()
        val base = rules(isKids = false)
        cache.getOrCompute(key(base)) { listOf(dramaFilm) }
        cache.getOrCompute(key(base)) { listOf(dramaFilm) }
        assertEquals(1, cache.computations)
        cache.getOrCompute(key(rules(isKids = false, movie = SectionCustomizations(hiddenItems = mapOf("k" to "v"))))) { emptyList() }
        assertEquals("hidden title", 2, cache.computations)
        cache.getOrCompute(key(rules(isKids = false, movie = SectionCustomizations(hiddenCategories = setOf("1:c"))))) { emptyList() }
        assertEquals("hidden category", 3, cache.computations)
        cache.getOrCompute(key(rules(isKids = true))) { emptyList() }
        assertEquals("Kids profile", 4, cache.computations)
        cache.getOrCompute(key(base, profile = 7)) { emptyList() }
        assertEquals("another profile", 5, cache.computations)
    }

    @Test fun `an older calculation never replaces a newer one`() = runBlocking {
        val cache = HomeTop10Cache<List<MovieEntity>>()
        val before = key(rules(isKids = false))
        val after = key(rules(isKids = false, movie = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.movie(adultFilm) to "x"))))
        val release = CompletableDeferred<Unit>()
        val older = async { cache.getOrCompute(before) { release.await(); listOf(adultFilm, dramaFilm) } }
        yield() // the older calculation has started and is waiting
        assertEquals(listOf(dramaFilm), cache.getOrCompute(after) { listOf(dramaFilm) })
        release.complete(Unit)
        older.await()
        assertEquals(listOf(dramaFilm), cache.getOrCompute(after) { error("the newer entry must still be cached") })
        assertEquals(2, cache.computations)
    }

    @Test fun `a manual refresh still recomputes, and a computation during a sync is never kept`() = runBlocking {
        val cache = HomeTop10Cache<List<MovieEntity>>()
        val k = key(rules(isKids = false))
        cache.getOrCompute(k) { listOf(dramaFilm) }
        cache.invalidate()
        cache.getOrCompute(k) { listOf(dramaFilm) }
        assertEquals(2, cache.computations)
        val syncing = key(rules(isKids = false), version = null)
        cache.getOrCompute(syncing) { listOf(dramaFilm) }
        cache.getOrCompute(syncing) { listOf(dramaFilm) }
        assertEquals(4, cache.computations)
    }

    // ---- wiring: every rail, every action ----

    private val vmSource by lazy { File("src/main/java/tv/own/owntv/features/home/HomeViewModel.kt").readText() }
    private val screenSource by lazy { File("src/main/java/tv/own/owntv/features/home/HomeScreen.kt").readText() }
    private val loadBody by lazy { vmSource.substringAfter("private suspend fun loadHomeData(").substringBefore("private fun resolveHeroMetadata(") }

    @Test fun `every Home rail is built through the rules - Top 10, Recently Added, Trending, Continue, live rows`() {
        val topMovies = vmSource.substringAfter("private suspend fun getDynamicTopMovies(").substringBefore("val watchedIds")
        val topSeries = vmSource.substringAfter("private suspend fun getDynamicTopSeries(").substringBefore("val watchedIds")
        for (body in listOf(topMovies, topSeries)) {
            assertTrue(body.contains("rules.allows"))
            assertEquals("top rated, recently added and watched all excluded", 3, Regex("""\(TOP_CANDIDATES, excluded\)|\.filterNot\(excluded\)""").findAll(body).count())
        }
        // BUG-038 (Phase 10J) folds versions in the same predicate; the rules stay its FIRST condition.
        assertTrue(loadBody.contains("RECENT_ROW_LIMIT, { m: MovieEntity -> !rules.allowsMovieInDiscovery(m) || "))
        assertTrue(loadBody.contains("RECENT_ROW_LIMIT, { s: SeriesEntity -> !rules.allowsSeriesInDiscovery(s) || "))
        assertTrue(loadBody.contains(".filter { isContinuationAllowed(it, rules) }"))
        assertEquals("both live rows", 2, Regex("""rules\.allowsChannel\(""").findAll(loadBody).count())
        val trending = vmSource.substringAfter("private suspend fun buildTrendingItems(").substringBefore("val sourceRanks")
        assertTrue(trending.contains("rules.allowsMovieInDiscovery(it)") && trending.contains("rules.allowsSeriesInDiscovery(it)"))
        assertFalse("the old partial filter is gone", vmSource.contains("HiddenState"))
    }

    @Test fun `the Top 10 shown is always the revalidated list, keyed by the whole rule set`() {
        assertTrue(loadBody.contains("inputs = listOf(movieIds, seriesIds, rules)"))
        assertTrue(loadBody.contains("val topMovies = HomeTop10Cache.revalidate(cachedTopMovies"))
        assertTrue(loadBody.contains("val topSeries = HomeTop10Cache.revalidate(cachedTopSeries"))
        assertTrue(loadBody.contains("topRatedMovies = topMovies,") && loadBody.contains("topRatedSeries = topSeries,"))
    }

    @Test fun `rules are applied before anything is published, and unknown rules publish an empty Home`() {
        val rulesAt = loadBody.indexOf("contentRules.forProfile(profileId)")
        assertTrue(rulesAt in 0 until loadBody.indexOf("buildTrendingItems("))
        assertTrue(loadBody.contains("?: return@withContext HomeUiState(config = config, profileId = profileId, isLoading = false)"))
        assertTrue("a load for a profile no longer active is dropped", loadBody.contains("if (currentProfileId() != profileId) return\n        _uiState.value = state"))
    }

    @Test fun `a profile switch clears the previous profile's rails and a rule change reloads Home`() {
        val init = vmSource.substringAfter("// BUG-018: a profile switch drops").substringBefore("promotionRepository.fetchEligiblePromotions()")
        assertTrue(init.contains("restrictionInputs(pid)"))
        assertTrue(init.contains("if (shown != -1L && shown != pid)") && init.contains("_uiState.value = HomeUiState()"))
        assertTrue(init.contains("if (lastProfile == pid) currentProfileId()?.let { launchLoad(it) }"))
        val inputs = vmSource.substringAfter("private fun restrictionInputs(").substringBefore("\n    }\n")
        listOf("MediaType.LIVE", "MediaType.MOVIE", "MediaType.SERIES", "profileDao.observeById(profileId)", "profile?.isKids").forEach {
            assertTrue(it, inputs.contains(it))
        }
    }

    @Test fun `automatic trailers and previews re-check the title first`() {
        val trailer = vmSource.substringAfter("suspend fun resolveTrailerHero(").substringBefore("val typeKey")
        assertTrue(trailer.contains("allowedMovie(item.id) != null") && trailer.contains("if (!allowed) return@withContext null"))
        val preview = vmSource.substringAfter("suspend fun startPreview(").substringBefore("val ua =")
        assertTrue(preview.contains("if (!heroAllowed(hero)) return"))
        val trending = vmSource.substringAfter("suspend fun revalidateTrendingItem(").substringBefore("suspend fun allowedMovie(")
        assertTrue(trending.contains("val rules = activeRules() ?: return@withContext null"))
    }

    @Test fun `every Home card action - open, play, resume, channel, hero, trailer - is checked again when pressed`() {
        val body = screenSource.substringAfter("vm.allowedChannels(zap)) }").substringBefore("trailerVideoKey?.let { key ->")
        // The raw callbacks are used only inside the checked wrappers.
        listOf("onOpenMovie(", "onOpenSeries(", "onPlayMovie(", "onPlayEpisode(", "onPlayChannel(").forEach {
            assertFalse("$it called unchecked", body.contains(it))
        }
        assertFalse(body.contains("onChannelClick = onPlayChannel"))
        assertEquals(4, Regex("""openMovieChecked\(it as MovieEntity\)""").findAll(body).count())
        assertEquals(4, Regex("""openSeriesChecked\(it as SeriesEntity\)""").findAll(body).count())
        assertEquals(2, Regex("""onChannelClick = playChannelChecked""").findAll(body).count())
        val wrappers = screenSource.substringAfter("val openMovieChecked").substringBefore("val heroFocus")
        listOf("vm.allowedMovie(m.id)", "vm.allowedSeries(s.id)", "vm.allowedMovie(id) != null", "vm.allowsEpisode(episodeId)", "vm.allowedChannel(id) != null", "vm.allowedChannels(zap)").forEach {
            assertTrue(it, wrappers.contains(it))
        }
        val trailer = screenSource.substringAfter("onTrailer = { item ->").substringBefore("onDetails")
        assertTrue(trailer.contains("vm.revalidateTrendingItem(item) ?: return@launch"))
    }

    @Test fun `action checks re-read the title and the active profile's rules, failing closed`() {
        val checks = vmSource.substringAfter("suspend fun allowedMovie(").substringBefore("private suspend fun activeRules()")
        assertEquals(5, Regex("""val rules = activeRules\(\) \?: return@withContext""").findAll("suspend fun allowedMovie(" + checks).count())
        assertTrue(vmSource.contains("private suspend fun activeRules(): HomeContentRules? = currentProfileId()?.let { contentRules.forProfile(it) }"))
    }
}
