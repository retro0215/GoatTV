package tv.own.owntv.features.home

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.network.DnsAnswerCache
import tv.own.owntv.core.network.DnsConfig
import tv.own.owntv.core.network.DnsConfigHolder
import tv.own.owntv.features.sports.SportsSection
import tv.own.owntv.features.sports.SportsSectionData
import tv.own.owntv.features.sports.buildSportsSections
import tv.own.owntv.features.sports.matchSportsSection
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Phase 9A performance repairs: PERF-003, PERF-006, PERF-008, PERF-009, PERF-013, NET-004, NET-005 (in part).
 * Pure logic is exercised directly (Sports grouping on a large synthetic line-up, the DNS path against a fake
 * DoH server on localhost); Compose and ViewModel wiring, which cannot run on the JVM here, is checked in source.
 */
class Phase9APerformanceTest {

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    // ---- PERF-006: Sports rows ----------------------------------------------------------------------------

    private fun channel(id: Long, cat: Long) = ChannelEntity(id = id, sourceId = 1, categoryId = cat, name = "Synthetic $id", streamUrl = "http://provider.invalid/live/$id.ts")

    /** The grouping as it shipped before PERF-006 (quadratic dedupe), kept as the behavioural reference. */
    private suspend fun reference(categories: List<Pair<Long, String>>, channelsOf: suspend (Long) -> List<ChannelEntity>): List<SportsSectionData> {
        val sectionMap = mutableMapOf<SportsSection, MutableList<ChannelEntity>>()
        for ((id, name) in categories) {
            val section = matchSportsSection(name) ?: continue
            val channels = channelsOf(id)
            if (channels.isNotEmpty()) {
                val list = sectionMap.getOrPut(section) { mutableListOf() }
                for (ch in channels) if (list.none { it.id == ch.id }) list.add(ch)
            }
        }
        return SportsSection.entries.mapNotNull { sec -> sectionMap[sec]?.takeIf { it.isNotEmpty() }?.let { SportsSectionData(sec, it) } }
            .sortedBy { it.section.sortOrder }
    }

    private val sportsNames = listOf("Sports", "NBA League Pass", "NFL Sunday", "Soccer", "NHL", "MLB", "UFC PPV", "Boxing", "News", "Movies", "Kids")

    @Test fun `PERF-006 - same rows as before, each channel once per section, first occurrence wins`() = runBlocking {
        val rnd = Random(9)
        val categories = (1L..60L).map { it to sportsNames[rnd.nextInt(sportsNames.size)] + " $it" }
        // Channels shared between categories (the same channel listed under two league folders) included.
        val byCat = categories.associate { (id, _) -> id to List(rnd.nextInt(0, 80)) { channel(rnd.nextLong(1, 1_500), id) } }
        val expected = reference(categories) { byCat.getValue(it) }
        val actual = buildSportsSections(categories) { byCat.getValue(it) }
        assertEquals(expected, actual)
        actual.forEach { s -> assertEquals(s.channels.size, s.channels.map { it.id }.toSet().size) }
    }

    @Test fun `PERF-006 - a large line-up is grouped in linear time`() = runBlocking {
        // 40 soccer folders x 1,000 channels, half of them repeated across folders: 40,000 channels in.
        val categories = (1L..40L).map { it to "Soccer $it" }
        val byCat = categories.associate { (id, _) -> id to List(1_000) { i -> channel(if (i % 2 == 0) i.toLong() else id * 10_000 + i, id) } }
        var lookups = 0
        val t0 = System.nanoTime()
        val rows = buildSportsSections(categories) { lookups++; byCat.getValue(it) }
        val newMs = (System.nanoTime() - t0) / 1_000_000
        val t1 = System.nanoTime()
        val old = reference(categories) { byCat.getValue(it) }
        val oldMs = (System.nanoTime() - t1) / 1_000_000
        assertEquals(old, rows)
        assertEquals("one channel query per category, as before", 40, lookups)
        assertEquals(500 + 40 * 500, rows.single().channels.size)
        println("PERF-006 40k channels: before=${oldMs}ms after=${newMs}ms")
        assertTrue("grouping 40k channels took ${newMs}ms", newMs < 2_000)
    }

    @Test fun `PERF-006 wiring - the grouping runs off the main thread and uses the linear helper`() {
        val vm = source("features/sports/SportsViewModel.kt")
        assertTrue(vm.contains("profileSections().flowOn(rowsDispatcher)"))
        assertTrue("off the main thread unless a test says otherwise", vm.contains("internal var rowsDispatcher: CoroutineDispatcher = Dispatchers.Default"))
        assertTrue(vm.contains("buildSportsSections(categories.map { it.id to it.name })"))
        assertFalse(vm.contains("list.none { it.id == ch.id }"))
        // BUG-025 child safety still applies to what the grouping produces.
        assertTrue(vm.contains("rows.sections.filterChannels { rules.allows(it) && it.sourceId in own.sourceIds }"))
    }

    // ---- PERF-013: row keys -------------------------------------------------------------------------------

    private fun movie(id: Long) = MovieEntity(id = id, sourceId = 1, categoryId = 1, name = "M$id", streamUrl = "http://provider.invalid/movie/$id.mp4")
    private fun series(id: Long) = SeriesEntity(id = id, sourceId = 1, categoryId = 1, name = "S$id")

    @Test fun `PERF-013 - keys follow the title, not the position, and are unique`() {
        val before = HomeRowKeys.of(listOf(movie(1), movie(2), movie(3)))
        val after = HomeRowKeys.of(listOf(movie(9), movie(1), movie(2), movie(3)))
        assertEquals(before, after.drop(1)) // each card keeps its key when a title is inserted ahead of it
        assertEquals(listOf("movie:5", "series:5"), HomeRowKeys.of(listOf(movie(5), series(5))))
        val dup = HomeRowKeys.of(listOf(movie(4), movie(4), movie(4)))
        assertEquals(3, dup.toSet().size) // Compose rejects duplicate keys; a repeated title cannot crash the row
        assertEquals("movie", HomeRowKeys.contentType(movie(1)))
        assertEquals("series", HomeRowKeys.contentType(series(1)))
    }

    @Test fun `PERF-013 wiring - the expandable row is keyed`() {
        val home = source("features/home/HomeScreen.kt")
        assertTrue(home.contains("val itemKeys = remember(items) { HomeRowKeys.of(items) }"))
        assertTrue(home.contains("key = { index, _ -> itemKeys[index] },"))
        assertFalse(Regex("""itemsIndexed\(items\) \{""").containsMatchIn(home))
    }

    // ---- PERF-003: hero countdown --------------------------------------------------------------------------

    @Test fun `PERF-003 - the countdown bar fills from the start edge in both directions`() {
        assertEquals(0f to 25f, HeroProgressBar.span(0.25f, 100f, rtl = false))
        assertEquals(75f to 25f, HeroProgressBar.span(0.25f, 100f, rtl = true))
        assertEquals(0f to 100f, HeroProgressBar.span(1.7f, 100f, rtl = false))
        assertEquals(100f to 0f, HeroProgressBar.span(-1f, 100f, rtl = true))
    }

    @Test fun `PERF-003 wiring - the 80 ms progress is read only in the draw phase`() {
        val home = source("features/home/HomeScreen.kt")
        assertFalse("read in composition, it recomposes the hero every tick", home.contains("fillMaxWidth(progress.coerceIn"))
        val bar = home.substringAfter("val progressColor = colors.primary").take(600)
        assertTrue(bar.contains(".drawBehind {") && bar.indexOf("HeroProgressBar.span(progress,") > bar.indexOf(".drawBehind {"))
    }

    // ---- PERF-008 / PERF-009: Home loads -------------------------------------------------------------------

    @Test fun `PERF-009 - Home asks the provider about a title once per session`() {
        val lookups = HomeProviderLookups()
        assertTrue(lookups.begin("movie:1:42"))
        lookups.finish("movie:1:42", gotAnswer = true)
        assertFalse(lookups.begin("movie:1:42"))
        assertFalse(lookups.begin("movie:1:42"))
        assertTrue("another title still gets its first lookup", lookups.begin("series:1:42"))
    }

    @Test fun `PERF-009 wiring - the dwell fetch is gated`() {
        // Trailer Stage 1: the gate moved into HomeTrailerResolver, which the view model's lookups feed.
        val vm = source("features/home/HomeViewModel.kt")
        assertTrue(vm.contains("HomeTrailerResolver(lookups = providerLookups)"))
        val resolver = source("features/home/HomeTrailerPrefetch.kt")
        assertTrue(resolver.contains("if (!recentlyFailed(title.lookupKey) && lookups.begin(title.lookupKey)) {"))
    }

    @Test fun `PERF-008 - a reload keeps the hero on its card`() {
        assertEquals(2, HomeHeroIndex.keep("movie:7", listOf("movie:1", "episode:3", "movie:7")))
        assertEquals("the card is gone", 0, HomeHeroIndex.keep("movie:7", listOf("movie:1")))
        assertEquals(0, HomeHeroIndex.keep(null, listOf("movie:1")))
        assertEquals(0, HomeHeroIndex.keep("movie:7", emptyList()))
    }

    @Test fun `PERF-008 wiring - one Home load at a time, newest wins`() {
        val vm = source("features/home/HomeViewModel.kt")
        val launch = vm.substringAfter("private fun launchLoad(profileId: Long) {").substringBefore("\n    }")
        assertTrue(launch.indexOf("loadJob?.cancel()") in 0 until launch.indexOf("loadJob = viewModelScope.launch { loadHomeData(profileId) }"))
        assertEquals("every load goes through launchLoad", 1, Regex("""\bloadHomeData\(""").findAll(vm.substringBefore("private suspend fun loadHomeData(")).count())
        assertTrue(vm.contains("activeHeroIndex = HomeHeroIndex.keep("))
        assertFalse(vm.contains("activeHeroIndex = 0,"))
    }

    // ---- NET-005 (in part) ---------------------------------------------------------------------------------

    @Test fun `NET-005 wiring - one promotions client per process`() {
        val repo = source("core/promotions/HomePromotionRepository.kt")
        val cls = repo.substringAfter("class HomePromotionRepository {").substringBefore("internal object PromotionsClient")
        assertFalse("a client per repository is a client per HomeViewModel", cls.contains("createSupabaseClient"))
        assertTrue(cls.contains("private val publicClient get() = PromotionsClient.client"))
        assertTrue(repo.substringAfter("internal object PromotionsClient {").contains("val client by lazy {"))
    }

    // ---- NET-004: custom DNS -------------------------------------------------------------------------------

    /** A DNS answer for the query in [query] carrying one A record, built by hand (synthetic, TEST-NET-1). */
    private fun answerA(query: ByteArray, ip: ByteArray): ByteArray {
        val question = query.copyOfRange(12, query.size)
        val buf = ByteBuffer.allocate(12 + question.size + 16)
        buf.putShort(0).putShort(0x8180.toShort()).putShort(1).putShort(1).putShort(0).putShort(0)
        buf.put(question)
        buf.putShort(0xC00C.toShort()).putShort(1).putShort(1).putInt(60).putShort(4).put(ip)
        return buf.array()
    }

    private class FakeDoh(val refuseAaaa: Boolean, val refuseA: Boolean = false) : AutoCloseable {
        val requests = AtomicInteger()
        val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val url get() = "http://127.0.0.1:${server.address.port}/dns-query"
        var onWire: (ByteArray) -> ByteArray? = { null }
        init {
            server.createContext("/dns-query") { ex ->
                requests.incrementAndGet()
                val dns = ex.requestURI.rawQuery?.split('&')?.firstOrNull { it.startsWith("dns=") }?.removePrefix("dns=")
                val query = dns?.let { Base64.getUrlDecoder().decode(it) }
                val qtype = query?.let { ((it[it.size - 4].toInt() and 0xFF) shl 8) or (it[it.size - 3].toInt() and 0xFF) }
                val body = when {
                    query == null -> null // the JSON fallback: refused below
                    qtype == 28 && refuseAaaa -> null
                    qtype == 1 && refuseA -> null
                    else -> onWire(query)
                }
                if (body == null) {
                    ex.sendResponseHeaders(500, -1)
                } else {
                    ex.responseHeaders.add("Content-Type", "application/dns-message")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                ex.close()
            }
            server.start()
        }
        override fun close() = server.stop(0)
    }

    private val testNet = byteArrayOf(192.toByte(), 0, 2, 10)

    @Test fun `NET-004 - a refused AAAA question no longer throws away the A answers`() {
        FakeDoh(refuseAaaa = true).use { doh ->
            doh.onWire = { q -> answerA(q, testNet) }
            val holder = DnsConfigHolder(emptyFlow(), DnsConfig(enabled = true, dohUrl = doh.url), fallbackToSystem = false)
            val answer = holder.dns.lookup("synthetic-host.invalid")
            assertEquals(listOf("192.0.2.10"), answer.map { it.hostAddress })
        }
    }

    @Test fun `NET-004 - only when both questions fail is the lookup a failure`() {
        FakeDoh(refuseAaaa = true, refuseA = true).use { doh ->
            val holder = DnsConfigHolder(emptyFlow(), DnsConfig(enabled = true, dohUrl = doh.url), fallbackToSystem = false)
            assertThrows(java.io.IOException::class.java) { holder.dns.lookup("synthetic-host.invalid") }
            // A failure is not cached: the next lookup asks again.
            val before = doh.requests.get()
            runCatching { holder.dns.lookup("synthetic-host.invalid") }
            assertTrue(doh.requests.get() > before)
        }
    }

    @Test fun `NET-004 - repeated lookups of a host are answered from the cache`() {
        FakeDoh(refuseAaaa = true).use { doh ->
            doh.onWire = { q -> answerA(q, testNet) }
            val holder = DnsConfigHolder(emptyFlow(), DnsConfig(enabled = true, dohUrl = doh.url), fallbackToSystem = false)
            holder.dns.lookup("synthetic-host.invalid")
            val first = doh.requests.get()
            repeat(20) { holder.dns.lookup("synthetic-host.invalid") }
            println("NET-004 DoH requests: first lookup=$first, next 20 lookups=${doh.requests.get() - first}")
            assertEquals("20 more connections to the same host cost no DNS requests", first, doh.requests.get())
            holder.dns.lookup("other-host.invalid")
            assertTrue("another host is still resolved", doh.requests.get() > first)
        }
    }

    @Test fun `NET-004 - the cache expires, never keeps an empty answer, is keyed by server and bounded`() {
        var now = 0L
        val cache = DnsAnswerCache(ttlMs = 30_000, maxEntries = 2, nowMs = { now })
        val a = listOf(InetAddress.getByAddress(testNet))
        cache.put("doh|https://a.invalid|h", a)
        now = 29_999
        assertEquals(a, cache.get("doh|https://a.invalid|h"))
        assertNull("another server", cache.get("doh|https://b.invalid|h"))
        now = 30_000
        assertNull("expired", cache.get("doh|https://a.invalid|h"))
        cache.put("k", emptyList())
        assertNull(cache.get("k"))
        cache.put("1", a); cache.put("2", a); cache.put("3", a)
        assertNull("oldest dropped", cache.get("1"))
        assertEquals(a, cache.get("3"))
    }
}
