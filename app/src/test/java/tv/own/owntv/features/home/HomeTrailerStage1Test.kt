package tv.own.owntv.features.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.model.MediaType
import java.io.File

/**
 * Trailer Stage 1: the lookup runs during the dwell (P1), local caches answer before the provider (P2), resolved
 * trailers are remembered per profile, playlist and title (P3), a result that lands after focus, the profile, its
 * rules or Home's lifecycle changed is dropped (P6), the row spinner follows the trailer's engine (D1), a direct-link
 * trailer no longer needs Keep Watching items (D2), and the start timings (P5).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeTrailerStage1Test {

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    // ---------- P5: timings ----------

    @Test fun `P5 - row dwell 1,2 s with the 250 ms settle inside it, Keep Watching 1,5 s in all`() {
        assertEquals(250L, HomeTrailerTiming.FOCUS_SETTLE_MS)
        assertEquals(1_200L, HomeTrailerTiming.dwellMs(HomeRow.TOP_RATED_MOVIES))
        assertEquals(1_200L, HomeTrailerTiming.dwellMs(HomeRow.RECENT_SERIES))
        assertTrue(HomeTrailerTiming.FOCUS_SETTLE_MS < HomeTrailerTiming.ROW_DWELL_MS)
        assertEquals(1_000L, HomeTrailerTiming.dwellMs(HomeRow.HERO))
        val keepWatching = HeroItem.LiveHero(tv.own.owntv.core.database.entity.ChannelEntity(sourceId = 1, name = "c", streamUrl = "u"), 0L)
        assertEquals(
            "Keep Watching prepares 1.5 s after focus",
            1_500L,
            HomeTrailerTiming.dwellMs(HomeRow.HERO) + HomeTrailerTiming.previewStartDelayMs(keepWatching),
        )
        assertEquals("a resolved row trailer starts at once", 0L, HomeTrailerTiming.previewStartDelayMs(trailerHero()))
    }

    // ---------- P1: the dwell ----------

    private class DwellProbe {
        var resolveStartedAt = -1L
        var expandedAt = -1L
        var lookupCancelled = false
    }

    @Test fun `P1 - nothing is looked up before focus settles, the lookup runs during the dwell, the card expands at 1,2 s`() = runTest {
        val probe = DwellProbe()
        var result: String? = null
        val job = launch {
            result = HomeTrailerDwell.run(
                settleMs = 250, dwellMs = 1_200,
                stillFocused = { true }, mayShow = { true },
                onExpand = { probe.expandedAt = currentTime },
                resolve = { probe.resolveStartedAt = currentTime; delay(400); "trailer" },
            )
        }
        advanceTimeBy(249); runCurrent()
        assertEquals("no lookup while focus may still be passing through", -1L, probe.resolveStartedAt)
        advanceTimeBy(2); runCurrent()
        assertEquals(250L, probe.resolveStartedAt)
        job.join()
        assertEquals(1_200L, probe.expandedAt)
        assertEquals("ready at the end of the dwell, not 400 ms after it", 1_200L, currentTime)
        assertEquals("trailer", result)
    }

    @Test fun `P1 - rapid D-pad navigation - a card passed over within the settle asks for nothing`() = runTest {
        var resolves = 0
        repeat(20) {
            val job = launch {
                HomeTrailerDwell.run(250, 1_200, { true }, { true }, {}, { resolves++; "t" })
            }
            advanceTimeBy(120); runCurrent()
            job.cancel() // focus moved to the next card
        }
        assertEquals(0, resolves)
    }

    @Test fun `P1 - a focus change after the settle cancels the lookup in flight, nothing expands`() = runTest {
        val probe = DwellProbe()
        val job = launch {
            HomeTrailerDwell.run(
                250, 1_200, { true }, { true }, { probe.expandedAt = currentTime },
                resolve = {
                    try { awaitCancellation() } finally { probe.lookupCancelled = true }
                },
            )
        }
        advanceTimeBy(600); runCurrent()
        job.cancel(); job.join()
        assertTrue("the lookup (and its provider request) is cancelled", probe.lookupCancelled)
        assertEquals(-1L, probe.expandedAt)
    }

    @Test fun `P1 - focus gone by the end of the dwell - no expansion, the lookup is cancelled`() = runTest {
        val probe = DwellProbe()
        var focused = true
        var result: String? = "x"
        launch {
            result = HomeTrailerDwell.run(
                250, 1_200, { focused }, { true }, { probe.expandedAt = currentTime },
                resolve = { try { awaitCancellation() } finally { probe.lookupCancelled = true } },
            )
        }
        advanceTimeBy(800); focused = false
        advanceTimeBy(1_000); runCurrent()
        assertNull(result)
        assertEquals(-1L, probe.expandedAt)
        assertTrue(probe.lookupCancelled)
    }

    @Test fun `P1 - a slow lookup expands the card on time and shows the trailer when it lands`() = runTest {
        val gate = CompletableDeferred<String>()
        val probe = DwellProbe()
        var result: String? = null
        val job = launch {
            result = HomeTrailerDwell.run(250, 1_200, { true }, { true }, { probe.expandedAt = currentTime }, { gate.await() })
        }
        advanceTimeBy(1_300); runCurrent()
        assertEquals(1_200L, probe.expandedAt)
        assertNull(result)
        advanceTimeBy(1_700); gate.complete("late"); job.join()
        assertEquals("late", result)
    }

    @Test fun `P6 - a trailer landing after previews were disabled, Home was backgrounded or the fullscreen trailer opened is dropped`() = runTest {
        var mayShow = true
        val gate = CompletableDeferred<String>()
        var result: String? = "x"
        val job = launch { result = HomeTrailerDwell.run(250, 1_200, { true }, { mayShow }, {}, { gate.await() }) }
        advanceTimeBy(1_500); runCurrent()
        mayShow = false // mini player opened / Home stopped / trailer screen open
        gate.complete("trailer"); job.join()
        assertNull(result)
    }

    @Test fun `P1 - a lookup that throws is no trailer, not a crash`() = runTest {
        val result = HomeTrailerDwell.run<String>(250, 1_200, { true }, { true }, {}, { error("database closed") })
        assertNull(result)
    }

    // ---------- P2/P3/P6: the resolver ----------

    private class FakeReads(
        var allowed: Boolean = true,
        var provider: HomeTrailerResolver.Provider? = null,
        var tmdb: String? = null,
        var fetchResult: HomeTrailerResolver.Fetch = HomeTrailerResolver.Fetch(null, answered = true),
        var epoch: Int = 1,
    ) : HomeTrailerResolver.Reads {
        var allowedReads = 0
        var providerReads = 0
        var tmdbReads = 0
        var fetches = 0
        var duringFetch: suspend () -> Unit = {}

        override suspend fun allowed(): Boolean { allowedReads++; return allowed }
        override suspend fun cachedProvider(): HomeTrailerResolver.Provider? { providerReads++; return provider }
        override suspend fun cachedTmdbTrailer(): String? { tmdbReads++; return tmdb }
        override suspend fun fetchProvider(): HomeTrailerResolver.Fetch { fetches++; duringFetch(); return fetchResult }
        override fun epoch(): Int = epoch
    }

    private var clock = 0L
    private fun resolver(cache: HomeTrailerCache = HomeTrailerCache(now = { clock }), lookups: HomeProviderLookups = HomeProviderLookups()) =
        HomeTrailerResolver(cache, lookups, now = { clock })

    private fun title(profile: Long = 1, type: MediaType = MediaType.SERIES, source: Long = 7, id: String = "42") =
        HomeTrailerResolver.Title(HomeTrailerCache.Key(profile, type, source, id), "${if (type == MediaType.MOVIE) "movie" else "series"}:$source:$id")

    @Test fun `P2 - a stored provider trailer answers without TMDB or the provider`() = runTest {
        val reads = FakeReads(provider = HomeTrailerResolver.Provider("https://www.youtube.com/watch?v=abcdefghijk", 5400))
        val source = resolver().resolve(title(), reads)
        assertEquals("abcdefghijk", source?.youtubeId)
        assertEquals(5400, source?.durationSecs)
        assertEquals(0, reads.tmdbReads)
        assertEquals(0, reads.fetches)
    }

    @Test fun `P2 - a stored TMDB trailer answers without the provider (no series download, no episode writes)`() = runTest {
        val reads = FakeReads(tmdb = "abcdefghijk")
        val source = resolver().resolve(title(type = MediaType.SERIES), reads)
        assertEquals("abcdefghijk", source?.youtubeId)
        assertEquals("the full get_series_info is not downloaded", 0, reads.fetches)
    }

    @Test fun `P2 - a stored provider trailer wins over a stored TMDB one`() = runTest {
        val reads = FakeReads(provider = HomeTrailerResolver.Provider("providerid1", null), tmdb = "tmdbtrailer")
        assertEquals("providerid1", resolver().resolve(title(), reads)?.youtubeId)
    }

    @Test fun `P2 - only when nothing stored has a trailer is the provider asked, and its trailer used`() = runTest {
        val lookups = HomeProviderLookups()
        val reads = FakeReads(fetchResult = HomeTrailerResolver.Fetch(HomeTrailerResolver.Provider("http://cdn.example/t.mp4", 90), answered = true))
        val source = resolver(lookups = lookups).resolve(title(), reads)
        assertEquals(1, reads.fetches)
        assertNull(source?.youtubeId)
        assertEquals("http://cdn.example/t.mp4", source?.streamUrl)
        assertTrue("an answer ends the lookups for this title", lookups.isAnswered("series:7:42"))
    }

    @Test fun `P3 - a resolved trailer is reused without reading the database again`() = runTest {
        val r = resolver()
        val reads = FakeReads(provider = HomeTrailerResolver.Provider("abcdefghijk", null))
        r.resolve(title(), reads)
        val again = FakeReads(provider = null, tmdb = null)
        assertEquals("abcdefghijk", r.resolve(title(), again)?.youtubeId)
        assertEquals(0, again.providerReads + again.tmdbReads + again.fetches)
        assertEquals("the rules are still read for a cached trailer", 1, again.allowedReads)
    }

    @Test fun `P3 - cache identity - another profile, playlist or type never reuses an entry`() = runTest {
        val r = resolver()
        r.resolve(title(), FakeReads(provider = HomeTrailerResolver.Provider("abcdefghijk", null)))
        listOf(title(profile = 2), title(source = 8), title(type = MediaType.MOVIE)).forEach { other ->
            val reads = FakeReads(provider = null, tmdb = null)
            r.resolve(other, reads)
            assertEquals("$other read again", 1, reads.providerReads)
        }
    }

    @Test fun `P3 - a direct link expires after 5 minutes, a YouTube id after 30`() = runTest {
        val r = resolver()
        r.resolve(title(id = "direct"), FakeReads(provider = HomeTrailerResolver.Provider("http://cdn.example/t.mp4", null)))
        r.resolve(title(id = "yt"), FakeReads(provider = HomeTrailerResolver.Provider("abcdefghijk", null)))
        clock += 5 * 60_000L
        val direct = FakeReads(provider = HomeTrailerResolver.Provider("http://cdn.example/new.mp4", null))
        assertEquals("http://cdn.example/new.mp4", r.resolve(title(id = "direct"), direct)?.streamUrl)
        assertEquals(1, direct.providerReads)
        val yt = FakeReads()
        r.resolve(title(id = "yt"), yt)
        assertEquals("still cached", 0, yt.providerReads)
        clock += 25 * 60_000L
        val ytLater = FakeReads()
        r.resolve(title(id = "yt"), ytLater)
        assertEquals(1, ytLater.providerReads)
    }

    @Test fun `P6 - a title the profile may not see resolves to nothing and is never cached`() = runTest {
        val r = resolver()
        val reads = FakeReads(allowed = false, provider = HomeTrailerResolver.Provider("abcdefghijk", null))
        assertNull(r.resolve(title(), reads))
        assertEquals(0, reads.providerReads)
        val now = FakeReads(provider = null)
        r.resolve(title(), now)
        assertEquals("nothing was remembered", 1, now.providerReads)
    }

    @Test fun `P6 - Kids or a hidden rule applied during the provider request - dropped, not cached`() = runTest {
        val r = resolver()
        val reads = FakeReads(fetchResult = HomeTrailerResolver.Fetch(HomeTrailerResolver.Provider("abcdefghijk", null), answered = true))
        reads.duringFetch = { reads.allowed = false }
        assertNull(r.resolve(title(), reads))
        reads.allowed = true
        val again = FakeReads(provider = null)
        r.resolve(title(), again)
        assertEquals(1, again.providerReads)
    }

    @Test fun `P6 - a profile switch during the lookup - the previous profile's trailer is dropped`() = runTest {
        val r = resolver()
        val reads = FakeReads(fetchResult = HomeTrailerResolver.Fetch(HomeTrailerResolver.Provider("abcdefghijk", null), answered = true))
        reads.duringFetch = { reads.epoch++ }
        assertNull(r.resolve(title(), reads))
    }

    @Test fun `P6 - a cancelled lookup caches nothing, is not an answer and may be retried at once`() = runTest {
        val lookups = HomeProviderLookups()
        val r = resolver(lookups = lookups)
        val reads = FakeReads()
        reads.duringFetch = { awaitCancellation() }
        val job = launch { r.resolve(title(), reads) }
        runCurrent(); job.cancel(); job.join()
        assertFalse(lookups.isAnswered("series:7:42"))
        val retry = FakeReads()
        r.resolve(title(), retry)
        assertEquals("no back-off after a cancellation", 1, retry.fetches)
    }

    @Test fun `C - a failed provider request is not repeated for 30 s while browsing, then tried again`() = runTest {
        val r = resolver()
        val failing = FakeReads(fetchResult = HomeTrailerResolver.Fetch(null, answered = false))
        assertNotNull("artwork-only result, not an error", r.resolve(title(), failing))
        assertEquals(1, failing.fetches)
        clock += 29_000
        val soon = FakeReads(fetchResult = HomeTrailerResolver.Fetch(null, answered = false))
        r.resolve(title(), soon)
        assertEquals(0, soon.fetches)
        assertEquals("a failure is not remembered as 'no trailer'", 1, soon.providerReads)
        clock += 2_000
        val later = FakeReads(fetchResult = HomeTrailerResolver.Fetch(HomeTrailerResolver.Provider("abcdefghijk", null), answered = true))
        assertEquals("abcdefghijk", r.resolve(title(), later)?.youtubeId)
        assertEquals(1, later.fetches)
    }

    @Test fun `C - while another dwell asks the provider, nothing is fetched twice and no 'none' is remembered`() = runTest {
        val lookups = HomeProviderLookups()
        assertTrue(lookups.begin("series:7:42"))
        val r = resolver(lookups = lookups)
        val reads = FakeReads()
        r.resolve(title(), reads)
        assertEquals(0, reads.fetches)
        lookups.finish("series:7:42", gotAnswer = false)
        val next = FakeReads()
        r.resolve(title(), next)
        assertEquals(1, next.fetches)
    }

    @Test fun `P3 - an answered title with no trailer is remembered as artwork-only`() = runTest {
        val r = resolver()
        r.resolve(title(), FakeReads(fetchResult = HomeTrailerResolver.Fetch(HomeTrailerResolver.Provider(null, null), answered = true)))
        val again = FakeReads()
        val source = r.resolve(title(), again)
        assertNull(source?.youtubeId); assertNull(source?.streamUrl)
        assertEquals(0, again.providerReads + again.fetches)
    }

    @Test fun `P3 - clear forgets every trailer and failure (profile or rule change)`() = runTest {
        val r = resolver()
        r.resolve(title(id = "a"), FakeReads(provider = HomeTrailerResolver.Provider("abcdefghijk", null)))
        r.resolve(title(id = "b"), FakeReads(fetchResult = HomeTrailerResolver.Fetch(null, answered = false)))
        r.clear()
        val a = FakeReads(); r.resolve(title(id = "a"), a)
        assertEquals(1, a.providerReads)
        val b = FakeReads(); r.resolve(title(id = "b"), b)
        assertEquals(1, b.fetches)
    }

    @Test fun `P3 - the cache holds 64 entries and drops the least recently used first`() {
        val cache = HomeTrailerCache(now = { 0L })
        fun key(i: Int) = HomeTrailerCache.Key(1, MediaType.MOVIE, 1, "t$i")
        val src = HomeTrailerCache.Source("abcdefghijk", null, null)
        (0 until 64).forEach { cache.put(key(it), src) }
        assertNotNull(cache.get(key(0))) // touched: now the most recent
        cache.put(key(64), src)
        assertEquals(64, cache.size())
        assertNotNull(cache.get(key(0)))
        assertNull("the least recently used goes first", cache.get(key(1)))
    }

    @Test fun `YouTube ids are read from every supported link shape`() {
        assertEquals("abcdefghijk", HomeTrailerResolver.youtubeIdOf("abcdefghijk"))
        assertEquals("abcdefghijk", HomeTrailerResolver.youtubeIdOf("https://www.youtube.com/watch?v=abcdefghijk&t=3"))
        assertEquals("abcdefghijk", HomeTrailerResolver.youtubeIdOf("https://www.youtube.com/embed/abcdefghijk"))
        assertEquals("abcdefghijk", HomeTrailerResolver.youtubeIdOf("https://youtube.com/shorts/abcdefghijk"))
        assertEquals("abcdefghijk", HomeTrailerResolver.youtubeIdOf("https://youtu.be/abcdefghijk"))
        assertEquals("abcdefghijk", HomeTrailerResolver.youtubeIdOf("https://www.youtube.com/watch?v=abcdefghijk&x=a|b"))
        assertNull(HomeTrailerResolver.youtubeIdOf("http://cdn.example/trailer.mp4"))
    }

    // ---------- D1 / D2 / P6 gates ----------

    @Test fun `D1 - the row spinner follows the trailer's own engine`() {
        assertTrue(HomeAutoPreview.rowLoading(youtubeTrailer = true, youtubeLoading = true, engineLoading = false))
        assertFalse(HomeAutoPreview.rowLoading(youtubeTrailer = true, youtubeLoading = false, engineLoading = true))
        assertTrue(HomeAutoPreview.rowLoading(youtubeTrailer = false, youtubeLoading = false, engineLoading = true))
    }

    @Test fun `D2 - a focused card may preview with no Keep Watching history, never with previews off`() {
        assertTrue(HomeAutoPreview.previewActive(cardFocused = true, previewEnabled = true))
        assertFalse(HomeAutoPreview.previewActive(cardFocused = true, previewEnabled = false))
        assertFalse(HomeAutoPreview.previewActive(cardFocused = false, previewEnabled = true))
        val vm = source("features/home/HomeViewModel.kt")
        val active = vm.substringAfter("val isPreviewActive").substringBefore(".stateIn(")
        assertTrue(active.contains("HomeAutoPreview.previewActive(focused, enabled)"))
        assertFalse("no longer tied to the Keep Watching row", active.contains("heroItems"))
    }

    @Test fun `P6 - nothing automatic while Home is stopped`() {
        assertFalse(HomeAutoPreview.foreground(started = false))
        assertTrue(HomeAutoPreview.foreground(started = true))
    }

    // ---------- wiring ----------

    @Test fun `wiring - the dwell is cancelled by focus, profile and lifecycle changes and re-checks every gate`() {
        val home = source("features/home/HomeScreen.kt")
        assertTrue(home.contains("LaunchedEffect(focusedRow, focusedIndex, state.profileId, homeStarted) {"))
        val dwell = home.substringAfter("LaunchedEffect(focusedRow, focusedIndex, state.profileId, homeStarted) {").substringBefore("LaunchedEffect(previewEnabled)")
        assertTrue(dwell.contains("HomeTrailerDwell.run("))
        assertTrue("mini player / audio bar / fullscreen (previewEnabled), Home stopped, trailer screen open",
            dwell.contains("mayShow = { previewEnabledNow && homeStartedNow && !trailerOpenNow }"))
        assertTrue(dwell.contains("resolve = { item?.let { vm.resolveTrailerHero(it) as? HeroItem.TrailerHero } }"))
        assertTrue(dwell.contains("HomeAutoPreview.afterDwell(resolved, previewEnabledNow)"))
        assertFalse("no fixed 1.5 s / 3 s waits left", dwell.contains("1_500L") || dwell.contains("3_000L"))
        val start = home.substringAfter("LaunchedEffect(isPreviewActive, activeExpandedItem").substringBefore("// Debug-only timing")
        assertTrue(start.contains("homeStarted) {") && start.contains("!homeStarted ||") && start.contains("!homeStartedNow ||"))
        assertTrue(start.contains("HomeTrailerTiming.previewStartDelayMs(scheduledHero)"))
        assertFalse(start.contains("520L"))
        val surface = home.substringAfter("private fun HeroPreviewSurface(")
        assertTrue(surface.indexOf("HomeAutoPreview.foreground(") in 0 until surface.indexOf("YouTubePlayerView(context)"))
        val row = home.substringAfter("private fun ExpandableRowSection(")
        assertTrue(row.contains("HomeAutoPreview.rowLoading("))
    }

    @Test fun `wiring - the view model resolves through the cached resolver and clears it on profile and rule changes`() {
        val vm = source("features/home/HomeViewModel.kt")
        val resolve = vm.substringAfter("suspend fun resolveTrailerHero(").substringBefore("\n    }\n")
        assertTrue(resolve.contains("trailerResolver.resolve("))
        assertTrue(resolve.contains("override fun epoch(): Int = transitions.epoch"))
        assertTrue(resolve.contains("allowNetwork = false"))
        val init = vm.substringAfter("init {").substringBefore("// --- Batch 7")
        assertEquals("cleared on a profile switch and on a hidden/Kids/playlist change", 2, Regex("trailerResolver\\.clear\\(\\)").findAll(init).count())
        assertTrue("declared before the init blocks that clear it",
            vm.indexOf("private val trailerResolver") in 0 until vm.indexOf("init {"))
    }

    private fun trailerHero() = HeroItem.TrailerHero(itemId = 1, type = MediaType.MOVIE, title = "t", sourceId = 1, streamUrl = "")
}
