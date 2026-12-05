package tv.own.owntv.core.epg

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.repository.JdbcEpgDao
import tv.own.owntv.features.settings.data.SettingsRepository
import java.io.File

/**
 * STORAGE-005: a deleted playlist's guide, on the REAL [EpgRepository] over a real SQLite file ([JdbcEpgDao]) with a
 * temporary cache folder. Synthetic playlists, feeds, rows and cache files only.
 */
class GuideStorageCleanupTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dao: JdbcEpgDao
    private lateinit var repo: EpgRepository
    private lateinit var cache: File
    private val hour = 60 * 60 * 1000L
    private val now = System.currentTimeMillis()

    // Two playlists in different profiles share one provider account (same guide URL); one has its own.
    private val shared1 = playlist(1, "http://guide.invalid/xmltv.php?u=a")
    private val shared2 = playlist(2, "http://guide.invalid/xmltv.php?u=a")
    private val own = playlist(3, "http://guide.invalid/xmltv.php?u=b")
    private val playlists = mutableListOf(shared1, shared2, own)

    private val feedShared = EpgSource(-1, "Shared", "http://guide.invalid/xmltv.php?u=a")
    private val feedOwn = EpgSource(-2, "Own", "http://guide.invalid/xmltv.php?u=b")
    private val feedStandalone = EpgSource(-3, "Standalone XMLTV", "http://other.invalid/guide.xml")
    private val feeds = mutableListOf(feedShared, feedOwn, feedStandalone)
    private var feedsReadable = true
    private val cancelled = mutableListOf<Long>()
    private val ledgerSet = linkedSetOf<Long>()
    private val ledger = object : GuideStorageCleanup.Ledger {
        override fun add(ids: Collection<Long>) { ledgerSet += ids }
        override fun all(): Set<Long> = ledgerSet.toSet()
        override fun remove(id: Long) { ledgerSet -= id }
    }

    private fun playlist(id: Long, guide: String) =
        SourceEntity(id = id, name = "P$id", type = SourceType.M3U, url = "http://list.invalid/$id.m3u", epgUrl = guide)

    private lateinit var cleanup: GuideStorageCleanup

    @Before fun setUp() {
        dao = JdbcEpgDao(tmp.newFile("owntv-guide.db"))
        cache = tmp.newFolder("cache")
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns cache
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns flowOf(-1L)
        val bulk = mockk<BulkInsertHelper>(relaxed = true)
        coEvery { bulk.tableIsEmpty(any()) } coAnswers { dao.count() == 0L }
        repo = EpgRepository(dao, mockk<HttpClient>(), mockk<XtreamClient>(relaxed = true), mockk<ChannelDao>(relaxed = true),
            mockk<CustomizationStore>(relaxed = true), settings, context, mockk<OwnTVDatabase>(relaxed = true), bulk,
            walGuardOverride = tv.own.owntv.core.database.TestWalGuards.unlimited())
        cleanup = newCleanup()
        // Stored guides: the three feeds, plus playlist 3's own smart-match copy keyed by its playlist id.
        for (id in listOf(-1L, -2L, -3L, 3L)) seed(id)
    }

    @After fun tearDown() = dao.close()

    private fun newCleanup() = GuideStorageCleanup(
        feeds = object : GuideStorageCleanup.Feeds {
            override suspend fun all(): List<EpgSource>? = if (feedsReadable) feeds.toList() else null
            override suspend fun remove(id: Long) { feeds.removeAll { it.id == id } }
            // The store's own update rule (NET-002 hold reset), as EpgSourceStore.update applies it.
            override suspend fun update(source: EpgSource) { feeds.replaceAll { if (it.id == source.id) EpgSourceStore.applyUpdate(it, source) else it } }
        },
        guide = object : GuideStorageCleanup.Guide {
            override suspend fun <T : Any> whenNoImport(block: suspend () -> T): T? = repo.maintainWhenIdle(block)
            override suspend fun clear(storeId: Long): Int = repo.clearStoredGuide(storeId)
            override suspend fun storedIds(): Set<Long> = repo.storedGuideIds()
            override fun sweepExpiredCaches(now: Long): Int = repo.sweepExpiredGuideCaches(now)
            override fun cancelRefresh(storeId: Long) { cancelled += storeId }
        },
        playlists = { playlists.toList() },
        guideUrl = repo::guideUrl,
        ledger = ledger,
        clock = { now },
    )

    private fun seed(id: Long, rows: Int = 50) {
        repeat(rows) { i -> dao.insert(id, "ch${i % 5}", now + i * hour, now + (i + 1) * hour) }
        repeat(5) { dao.insertChannel(id, "ch$it") }
        cacheFile(id).writeText("<tv/>")
    }

    private fun cacheFile(id: Long) = File(cache, "epg_$id.xmltv")
    private fun rows(id: Long) = dao.count("sourceId = $id")
    private fun feedIds() = feeds.map { it.id }.toSet()

    /** The app's delete: record, delete the row, finish (SettingsViewModel.delete). */
    private fun deletePlaylist(p: SourceEntity) = runBlocking {
        cleanup.beforePlaylistDeleted(p)
        playlists.remove(p)
        cleanup.processLedger()
    }

    @Test fun `deleting a playlist removes its own guide - feed entry, programmes, channels and cache files`() {
        deletePlaylist(own)
        assertFalse(-2L in feedIds())
        assertEquals(0, rows(-2)); assertEquals(0, dao.channels(-2)); assertFalse(cacheFile(-2).exists())
        assertEquals("its smart-match copy keyed by the playlist id", 0, rows(3)); assertFalse(cacheFile(3).exists())
        assertEquals(listOf(-2L), cancelled)
        assertTrue(ledgerSet.isEmpty())
        // Everything else is untouched.
        for (id in listOf(-1L, -3L)) { assertEquals(50, rows(id)); assertEquals(5, dao.channels(id)); assertTrue(cacheFile(id).exists()) }
        assertEquals(setOf(-1L, -3L), feedIds())
    }

    @Test fun `a guide another playlist (another profile) still uses is kept - and goes with the last one`() {
        runBlocking { cleanup.beforePlaylistDeleted(shared1) }
        assertEquals("only the playlist's own id is recorded, not the shared feed", setOf(1L), ledgerSet)
        playlists.remove(shared1)
        runBlocking { cleanup.processLedger() }
        assertTrue(-1L in feedIds()); assertEquals(50, rows(-1)); assertTrue(cacheFile(-1).exists())
        deletePlaylist(shared2)
        assertFalse(-1L in feedIds()); assertEquals(0, rows(-1)); assertFalse(cacheFile(-1).exists())
        assertEquals("a standalone feed is never a playlist's", 50, rows(-3))
    }

    @Test fun `if the playlist delete failed nothing is removed`() = runBlocking {
        cleanup.beforePlaylistDeleted(own)
        // sourceRepository.deleteSource threw: the playlist is still there
        cleanup.processLedger()
        assertTrue(-2L in feedIds()); assertEquals(50, rows(-2)); assertEquals(50, rows(3)); assertTrue(cacheFile(-2).exists())
        assertTrue(ledgerSet.isEmpty())
    }

    @Test fun `while a guide import runs the rows wait - the feed is hidden at once and the next run finishes`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val importing = async { repo.maintainWhenIdle { release.await(); 1 } } // holds the import gate
        yield()
        cleanup.beforePlaylistDeleted(own)
        playlists.remove(own)
        assertEquals(0, cleanup.processLedger())
        assertFalse("hidden and no longer refreshed", -2L in feedIds())
        assertEquals("not deleted under a running import", 50, rows(-2))
        assertEquals(setOf(-2L, 3L), ledgerSet)
        release.complete(Unit); importing.await()
        assertEquals(100, cleanup.processLedger())
        assertEquals(0, rows(-2)); assertEquals(0, rows(3)); assertTrue(ledgerSet.isEmpty())
    }

    @Test fun `interrupted after the playlist delete - a new process finishes it, and again is a no-op`() = runBlocking {
        cleanup.beforePlaylistDeleted(own)
        playlists.remove(own) // ...and the process dies here
        val next = newCleanup()
        assertEquals(100, next.processLedger())
        assertEquals(0, rows(-2)); assertFalse(-2L in feedIds())
        assertEquals(0, next.processLedger())
        assertEquals(0, next.sweep().programmesRemoved)
    }

    @Test fun `bounded - a large guide is removed in batches of PRUNE_BATCH rows`() = runBlocking {
        repeat(12_000 - 50) { i -> dao.insert(-2, "big$i", now, now + hour) }
        deletePlaylist(own)
        assertEquals(0, rows(-2))
        // 12,000 rows of the feed in 5,000-row slices (3) plus the playlist-id copy (1).
        assertEquals(4, dao.clearSourceBatchCalls)
    }

    @Test fun `the daily sweep removes guide data no playlist or feed owns, and expired caches only`() = runBlocking {
        seed(-9) // a feed removed by an older version or replaced by a restore
        seed(7)  // a playlist deleted by an older version
        File(cache, "epg_-8.xmltv").writeText("<tv/>") // an orphan cache file only
        cacheFile(-1).setLastModified(now - 25 * hour) // a live feed's cache past its 24 h TTL: unreadable
        val inFlight = File(cache, "epg_-1.xmltv.tmp").apply { writeText("<tv>"); setLastModified(now - 25 * hour) }
        val report = cleanup.sweep()
        assertEquals(3, report.orphanGuides)
        assertEquals(0, rows(-9)); assertEquals(0, rows(7)); assertEquals(0, dao.channels(-9))
        assertFalse(cacheFile(-9).exists()); assertFalse(File(cache, "epg_-8.xmltv").exists())
        assertFalse("expired, never readable again", cacheFile(-1).exists())
        assertTrue("fresh cache kept", cacheFile(-3).exists())
        assertTrue("temp files are the import's (age sweep elsewhere)", inFlight.exists())
        for (id in listOf(-1L, -2L, -3L, 3L)) assertEquals("owned guide $id kept", 50, rows(id))
        assertEquals("idempotent", 0, cleanup.sweep().orphanGuides)
    }

    @Test fun `an unreadable feed list removes nothing`() = runBlocking {
        feedsReadable = false
        seed(-9)
        assertEquals(0, cleanup.sweep().orphanGuides)
        cleanup.beforePlaylistDeleted(own); playlists.remove(own); cleanup.processLedger()
        for (id in listOf(-1L, -2L, -3L, -9L)) assertEquals(50, rows(id))
        assertEquals("only its own playlist-id copy, which needs no feed list", 0, rows(3))
    }

    @Test fun `a new server address moves the playlist's feed instead of duplicating the guide`() = runBlocking {
        val moved = own.copy(epgUrl = "http://guide.invalid/xmltv.php?u=b2")
        playlists.replaceAll { if (it.id == own.id) moved else it }
        cleanup.playlistGuideChanged(own, moved)
        assertEquals("same feed, same rows, new address", "http://guide.invalid/xmltv.php?u=b2", feeds.single { it.id == -2L }.url)
        assertEquals(3, feeds.size); assertEquals(50, rows(-2))
        // A later semi-auto sync looks the feed up by the playlist's URL: it finds this one, no second copy.
        assertEquals(-2L, feeds.first { it.url == repo.guideUrl(moved) }.id)
    }

    @Test fun `NET-002 - a new password in the playlist edit lifts the guide's login hold, listings kept`() = runBlocking {
        feeds.replaceAll { if (it.id == -2L) it.copy(failCount = 4, nextAttemptAt = now + 20 * hour, lastError = "HTTP 401") else it }
        val newLogin = own.copy(epgUrl = "http://guide.invalid/xmltv.php?u=b&p=new")
        playlists.replaceAll { if (it.id == own.id) newLogin else it }
        cleanup.playlistGuideChanged(own, newLogin)
        val feed = feeds.single { it.id == -2L }
        assertEquals(0, feed.failCount)
        assertEquals("downloads at the next hourly check", null, feed.nextAttemptAt)
        assertEquals("existing listings stay until the refresh replaces them", 50, rows(-2))
        // A rename alone (same address and identity) keeps a hold.
        val held = feed.copy(failCount = 2, nextAttemptAt = now + hour)
        assertEquals(held.copy(name = "Renamed"), EpgSourceStore.applyUpdate(held, held.copy(name = "Renamed")))
    }

    @Test fun `a new address that already has its own feed drops the old duplicate - a shared old one stays`() = runBlocking {
        val toStandalone = own.copy(epgUrl = feedStandalone.url)
        playlists.replaceAll { if (it.id == own.id) toStandalone else it }
        cleanup.playlistGuideChanged(own, toStandalone)
        assertFalse(-2L in feedIds()); assertEquals(0, rows(-2)); assertEquals(50, rows(-3))

        val sharedMoved = shared1.copy(epgUrl = "http://guide.invalid/xmltv.php?u=a2")
        playlists.replaceAll { if (it.id == shared1.id) sharedMoved else it }
        cleanup.playlistGuideChanged(shared1, sharedMoved)
        assertEquals("playlist 2 still uses it", feedShared.url, feeds.single { it.id == -1L }.url)
        assertEquals(50, rows(-1))
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `playlist delete and edit are wired to the cleanup, and the sweep to daily maintenance`() {
        val vm = source("features/settings/SettingsViewModel.kt")
        val del = vm.substringAfter("    fun delete(source: SourceEntity) {").substringBefore("    fun resetImport()")
        assertTrue(del.indexOf("guideCleanup.beforePlaylistDeleted(source)") in 0 until del.indexOf("sourceRepository.deleteSource(source)"))
        assertTrue(del.indexOf("guideCleanup.processLedger()") > del.indexOf("sourceRepository.deleteSource(source)"))
        val upd = vm.substringAfter("    fun updateSource(")
        assertTrue(upd.indexOf("guideCleanup.playlistGuideChanged(existing, updated)") > upd.indexOf("sourceRepository.updateSource(updated)"))
        assertTrue(source("di/DataModule.kt").contains("guides = { get<tv.own.owntv.core.epg.GuideStorageCleanup>().sweep() }"))
    }
}
