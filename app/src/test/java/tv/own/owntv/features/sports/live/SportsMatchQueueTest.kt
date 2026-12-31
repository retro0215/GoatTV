package tv.own.owntv.features.sports.live

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

/**
 * 4.6.6 MATCH-LATENCY (owner, 16 Dec 2026, release-blocking): the channel-match queue. Selected game first, live and
 * visible before the rest, attempted only when sent, bounded retries instead of 5 min lock-outs, answers kept across
 * refreshes and restarts, statuses for the dialog, and a budget that 100-130 games cannot starve the selected game of.
 */
class SportsMatchQueueTest {
    private val now0 = Instant.parse("2026-12-16T00:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val hour = 60 * minute
    private var now = now0

    private fun comp(name: String, abbr: String?) = NativeCompetitor(name, null, abbr, null)

    private val slugs = mapOf("ncaab" to "mens-college-basketball", "nba" to "nba", "nfl" to "nfl", "nhl" to "nhl")

    private fun want(
        id: String,
        league: String = "ncaab",
        start: Long = now0 + 5 * hour,
        state: NativeMatchState = NativeMatchState.PRE,
    ): SportsMatchQueue.Want {
        val m = NativeSportsMatch(id, slugs.getValue(league), start, state, null, comp("Home $id", "H$id"), comp("Away $id", "A$id"), now0, emptyList())
        val e = SportsHybridDiscovery.toEvent(m, league)!!
        return SportsMatchQueue.Want(SportsLinkCandidate(e, m), "k$id")
    }

    private fun ref(id: String) = SportsChannelRef(id, "r$id", null, "Channel $id", "USA | Sports", null, "espn", 90, "network_exact")

    /** A linker with the real rate cap's shape: [perMinute] requests a minute, optional failures, records each batch. */
    private inner class FakeLinker(
        var perMinute: Int = 4,
        var reply: (List<SportsLinkCandidate>) -> Map<String, SportsLinkAnswer>? = { c -> c.associate { it.event.id to SportsLinkAnswer.Channels(listOf(ref(it.match.providerEventId))) } },
    ) : SportsDiscoveryLinker {
        val batches = mutableListOf<List<String>>()
        private val sentAt = ArrayDeque<Long>()
        var blockedUntil = Long.MIN_VALUE
        var off = false
        private var last: Set<String> = emptySet()

        override fun readyAtMs(now: Long): Long {
            while (sentAt.isNotEmpty() && now - sentAt.first() >= minute) sentAt.removeFirst()
            var at = maxOf(now, blockedUntil)
            if (sentAt.size >= perMinute) at = maxOf(at, sentAt.first() + minute)
            return at
        }

        override fun lastSentIds(): Set<String> = last
        override fun featureOff(now: Long): Boolean = off

        override suspend fun link(candidates: List<SportsLinkCandidate>): Map<String, SportsLinkAnswer> {
            last = emptySet()
            if (readyAtMs(now) > now) return emptyMap()
            sentAt.addLast(now)
            last = candidates.mapTo(HashSet()) { it.event.id }
            batches += candidates.map { it.event.id }
            return reply(candidates) ?: emptyMap()
        }
    }

    private fun queue(linker: SportsDiscoveryLinker, cache: SportsLinkCache = SportsLinkCache.None) =
        SportsMatchQueue(linker, { now }, cache, log = {})

    @Test fun theSelectedGameIsAskedFirstEvenBehindAFullSlate() = runBlocking {
        val linker = FakeLinker()
        val q = queue(linker)
        // 130 games, 13 batches of background work; the customer then opens one game far down the list.
        val all = (1..120).map { want("$it", start = now0 + (it % 10) * hour) } + (121..130).map { want("$it", league = "nba", start = now0 + 20 * hour) }
        q.offer(all, emptySet())
        q.step(); q.step(); q.step() // three background requests this minute
        val selected = all.last().id
        q.prioritize(setOf(selected))
        q.step()
        assertEquals("the selected game's request used the minute's reserved slot", selected, linker.batches.last().first())
        assertTrue(q.answer(selected, "k130") is SportsLinkAnswer.Channels)
        assertEquals(4, linker.batches.size)
    }

    @Test fun backgroundWorkNeverTakesTheLastRequestOfTheMinute() = runBlocking {
        val linker = FakeLinker()
        val q = queue(linker)
        q.offer((1..60).map { want("$it") }, emptySet())
        repeat(5) { q.step() }
        assertEquals("3 a minute for background work, 1 kept for the selected game", 3, linker.batches.size)
        now += minute
        repeat(5) { q.step() }
        assertEquals(6, linker.batches.size)
    }

    @Test fun liveAndInViewGamesComeBeforeLaterOnes() = runBlocking {
        val linker = FakeLinker()
        val q = queue(linker)
        val games = mapOf(
            "later" to want("10", league = "nba", start = now0 + 20 * hour),
            "soon" to want("11", league = "nhl", start = now0 + hour),
            "inview" to want("12", league = "nfl", start = now0 + 30 * hour),
            "live" to want("13", league = "ncaab", start = now0 - hour, state = NativeMatchState.IN),
        )
        q.offer(games.values.toList(), focus = setOf("nfl"))
        repeat(3) { q.step() }
        now += minute
        q.step()
        val label = games.entries.associate { (k, v) -> v.id to k }
        assertEquals(listOf("live", "inview", "soon", "later"), linker.batches.map { label.getValue(it.single()) })
    }

    @Test fun aGameIsAttemptedOnlyWhenItsRequestIsSent() = runBlocking {
        val linker = FakeLinker().apply { blockedUntil = now0 + 30_000 }
        val q = queue(linker)
        val w = want("1")
        q.offer(listOf(w), emptySet())
        val wait = q.step()
        assertEquals("waits for the linker instead of asking it", 30_000L, wait)
        assertTrue(linker.batches.isEmpty())
        assertEquals("never sent: still finding, not retrying", SportsChannelStatus.PENDING, q.status(w.id, w.key))
        now += 30_000
        q.step()
        assertEquals(1, linker.batches.size)
        assertNull("matched: no status", q.status(w.id, w.key))
    }

    @Test fun failedGamesAreRetriedWithinSecondsNotMinutes() = runBlocking {
        val linker = FakeLinker(perMinute = 100) { null } // sent, no answer (5xx / timeout)
        val q = queue(linker)
        val w = want("1")
        q.offer(listOf(w), emptySet())
        val retries = mutableListOf<Long>()
        var last = now
        repeat(6) {
            while (true) {
                val before = linker.batches.size
                q.step()
                if (linker.batches.size > before) break
                now += 1_000
            }
            retries += now - last
            last = now
        }
        assertEquals(listOf(0L, 15_000L, 30_000L, 60_000L, 120_000L, 120_000L), retries)
        assertEquals(SportsChannelStatus.RETRYING, q.status(w.id, w.key))
    }

    @Test fun answersStayThroughRefreshesAndAreRecheckedInTheBackground() = runBlocking {
        val linker = FakeLinker()
        val q = queue(linker)
        val w = want("1")
        q.offer(listOf(w), emptySet())
        q.step()
        // The same game offered again on every refresh: no new request while the answer is fresh.
        repeat(5) { now += minute; q.offer(listOf(w), emptySet()); q.step() }
        assertEquals(1, linker.batches.size)
        // After 10 min it is re-checked, and shown meanwhile.
        now = now0 + SportsMatchQueue.REVALIDATE_MS
        assertTrue(q.answer(w.id, w.key) is SportsLinkAnswer.Channels)
        linker.reply = { null }
        q.step()
        assertEquals(2, linker.batches.size)
        assertTrue("a failed re-check keeps the answer on screen", q.answer(w.id, w.key) is SportsLinkAnswer.Channels)
        // Never shown past its limit without a fresh confirmation.
        now = now0 + SportsMatchQueue.SHOW_MS + 1
        assertNull(q.answer(w.id, w.key))
        assertEquals(SportsChannelStatus.RETRYING, q.status(w.id, w.key))
    }

    @Test fun aChangedGameIsNeverShownAnOlderAnswer() = runBlocking {
        val linker = FakeLinker()
        val q = queue(linker)
        val w = want("1")
        q.offer(listOf(w), emptySet())
        q.step()
        val moved = w.copy(key = "k1-new-start")
        q.offer(listOf(moved), emptySet())
        assertNull(q.answer(moved.id, moved.key))
        assertEquals(SportsChannelStatus.PENDING, q.status(moved.id, moved.key))
        q.step()
        assertEquals(2, linker.batches.size)
    }

    @Test fun statusesSayFindingRetryingOrNone() = runBlocking {
        val linker = FakeLinker { c -> c.associate { it.event.id to SportsLinkAnswer.Channels(emptyList()) } }
        val q = queue(linker)
        val w = want("1")
        assertNull("not offered: no status", q.status(w.id, w.key))
        q.offer(listOf(w), emptySet())
        assertEquals(SportsChannelStatus.PENDING, q.status(w.id, w.key))
        q.step()
        assertEquals(SportsChannelStatus.NONE, q.status(w.id, w.key))
        val other = want("2")
        q.offer(listOf(w, other), emptySet())
        linker.off = true
        assertEquals("matching off on the backend: no endless spinner", SportsChannelStatus.NONE, q.status(other.id, other.key))
    }

    @Test fun answersSurviveARestartWithoutAnyRequest() = runBlocking {
        val dir = Files.createTempDirectory("links").toFile()
        try {
            val cache = FileSportsLinkCache(File(dir, FileSportsLinkCache.FILE_NAME))
            val first = queue(FakeLinker(), cache)
            val w = want("1")
            first.offer(listOf(w), emptySet())
            first.step()
            // App restarted 3 min later: the answer is shown at once, nothing is asked.
            now += 3 * minute
            val linker = FakeLinker()
            val second = queue(linker, cache)
            second.offer(listOf(w), emptySet())
            assertEquals(SportsLinkAnswer.Channels(listOf(ref("1"))), second.answer(w.id, w.key))
            second.step()
            assertTrue(linker.batches.isEmpty())
            // Past the show limit it is not restored.
            now = now0 + SportsMatchQueue.SHOW_MS + minute
            val third = queue(FakeLinker(), cache)
            third.offer(listOf(w), emptySet())
            assertNull(third.answer(w.id, w.key))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun theDiskCacheRestoresOnlyContractAnswers() {
        val a = "dev_0123456789abcdef0123"; val b = "dev_fedcba98765432100123"
        val good = SportsLinkCacheEntry(a, "k", now0, listOf(ref("7")))
        val text = FileSportsLinkCache.encode(listOf(good, SportsLinkCacheEntry(b, "k", now0, null)))
        assertEquals(listOf(good, SportsLinkCacheEntry(b, "k", now0, null)), FileSportsLinkCache.decode(text))
        for (bad in listOf(
            text.replace("network_exact", "fuzzy"), // a reason outside the contract
            text.replace("\"confidence\":90", "\"confidence\":50"), // below the floor
            text.replace(a, "evt_0123456789abcdef0123"), // not a device game
            text.replace("\"v\":1", "\"v\":9"),
        )) {
            assertTrue(runCatching { FileSportsLinkCache.decode(bad) }.isFailure)
        }
    }

    @Test fun twoGamesOpenedInOneMinuteAreBothAnsweredAtOnce() = runBlocking {
        // On the onn (16 Dec 2026) a game opened right after another waited 5.1 s for the minute's only reserved request.
        val linker = FakeLinker(perMinute = BackendChannelMatchLinker.MAX_REQUESTS_PER_MINUTE)
        val q = queue(linker)
        val all = (1..60).map { want("$it") } + listOf(want("a", league = "nba"), want("b", league = "nhl"))
        q.offer(all, emptySet())
        repeat(3) { q.step() } // background: its 3
        q.prioritize(setOf(all[60].id)); q.step()
        q.prioritize(setOf(all[61].id)); q.step()
        assertTrue(q.answer(all[60].id, all[60].key) != null && q.answer(all[61].id, all[61].key) != null)
        assertEquals(5, linker.batches.size)
    }

    @Test fun aRowNotEnteredYetStaysAtItsFirstCard() {
        // SPORTS-ROW-START-001: games added in front of the first card slid NCAAB's start near its end.
        assertTrue(SportsBrowseRestoration.keepsStart(entered = false, rowFocused = false, firstIndex = 87, firstOffset = 0, size = 111))
        assertTrue(SportsBrowseRestoration.keepsStart(entered = false, rowFocused = false, firstIndex = 0, firstOffset = 40, size = 111))
        assertTrue("already at the start", !SportsBrowseRestoration.keepsStart(false, false, 0, 0, 111))
        assertTrue("the customer is in it", !SportsBrowseRestoration.keepsStart(false, true, 87, 0, 111))
        assertTrue("entered before / restored place", !SportsBrowseRestoration.keepsStart(true, false, 87, 0, 111))
        assertTrue("empty row", !SportsBrowseRestoration.keepsStart(false, false, 3, 0, 0))
    }

    @Test fun theRunLoopAnswersTheSelectedGameAndAnnouncesIt() = runBlocking {
        val linker = FakeLinker()
        val q = SportsMatchQueue(linker, { now }, SportsLinkCache.None, log = {})
        val job = launch { q.run() }
        try {
            withTimeout(5_000) { while (!q.running) delay(10) }
            val w = want("1")
            val before = q.revision.value
            q.offer(listOf(w), emptySet())
            q.prioritize(setOf(w.id))
            withTimeout(5_000) { while (q.revision.value == before) delay(10) }
            assertTrue(q.answer(w.id, w.key) is SportsLinkAnswer.Channels)
        } finally {
            job.cancel()
        }
    }

    @Test fun theLinkerWaitsAreBounded() = runBlocking {
        val calls = mutableListOf<String>()
        var reply: SportsApiResult<List<SportsChannelMatch.Answer>> = SportsApiResult.Unavailable(SportsApiResult.Reason.SERVER)
        val l = BackendChannelMatchLinker({ q -> calls += q; reply }) { now }
        val c = listOf(want("1").candidate)
        val waits = mutableListOf<Long>()
        repeat(7) {
            l.link(c)
            waits += l.readyAtMs(now) - now
            now = l.readyAtMs(now).coerceAtLeast(now + minute) // past the per-minute cap too
        }
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L, 120_000L, 120_000L), waits)
        assertEquals(c.map { it.event.id }.toSet(), l.lastSentIds())
        reply = SportsApiResult.Success(listOf(SportsChannelMatch.Answer.NoChannels))
        l.link(c)
        assertEquals("a success resets the back-off", now, l.readyAtMs(now))
        // Blocked: nothing sent, and the queue is told so.
        reply = SportsApiResult.RateLimited(30)
        now += minute; l.link(c)
        assertEquals(30_000L, l.readyAtMs(now) - now)
        val sentBefore = calls.size
        assertTrue(l.link(c).isEmpty())
        assertEquals(sentBefore, calls.size)
        assertTrue(l.lastSentIds().isEmpty())
    }

    // ---- 4.6.7 background initialization ----

    @Test fun firstPassPendingUntilEveryOfferedGameWasAskedOnce() = runBlocking {
        val linker = FakeLinker()
        val q = queue(linker)
        assertTrue("nothing offered: nothing pending", !q.firstPassPending())
        q.offer(listOf(want("1"), want("2")), emptySet())
        assertTrue(q.firstPassPending())
        while (q.firstPassPending()) { q.step(); now += minute }
        assertEquals("each game asked once", 2, linker.batches.flatten().toSet().size)
    }

    @Test fun aPausedQueueSendsNothing_andGoesOnWhenLoadingResumes() = runBlocking {
        val linker = FakeLinker()
        val q = queue(linker)
        q.offer(listOf(want("1")), emptySet())
        var paused = true
        val job = launch { q.run(paused = { paused }) }
        delay(300)
        assertTrue("no match request while background loading waits for playback", linker.batches.isEmpty())
        paused = false
        withTimeout(5_000) { while (linker.batches.isEmpty()) delay(50) }
        job.cancel()
        assertEquals(1, linker.batches.size)
    }
}
