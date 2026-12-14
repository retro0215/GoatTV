package tv.own.owntv.rooms

import android.view.Surface
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.rooms.RoomPlayback
import tv.own.owntv.player.RoomSyncStamp
import tv.own.owntv.player.SyncConfidence
import tv.own.owntv.player.SyncedRoomMessage
import tv.own.owntv.player.SyncedRoomReaction
import java.io.File

/**
 * Phase 7 Rooms lifecycle on the JVM: ROOMS-001 (player follows the activity), ROOMS-003 (join/leave/release),
 * ROOMS-005 (reconnect catch-up, own channel only), ROOMS-002 and ROOMS-004 (wiring). The lifecycle events and the
 * realtime client are simulated; what Android TV does on Home/screensaver and with real sockets needs a device.
 */
class RoomLifecycleTest {

    // ---------- ROOMS-001: playback lifecycle ----------

    private class FakePlayer(val log: MutableList<String>, val id: Int) : RoomPlayback.Player {
        var released = false
        var attached: Surface? = null
        override fun start(request: RoomPlayback.Request) { log += "start#$id ${request.url}" }
        override fun setSurface(surface: Surface?) { attached = surface }
        override fun release() { released = true; log += "release#$id" }
    }

    private val log = mutableListOf<String>()
    private val created = mutableListOf<FakePlayer>()
    private fun playback(foreground: Boolean = true) = RoomPlayback({ FakePlayer(log, created.size + 1).also { created += it } }, foreground)
    private val request = RoomPlayback.Request("http://provider.invalid/live/1.ts", emptyMap(), null, null)
    private fun live() = created.filterNot { it.released }

    @Test fun `Home releases the player - sound, decoder and provider connection go with it`() {
        val p = playback()
        p.play(request)
        assertEquals(1, live().size)
        p.onBackground()
        assertTrue(live().isEmpty())
        assertFalse(p.isPlaying)
    }

    @Test fun `returning builds one fresh player for the same channel - repeated Home never stacks players`() {
        val p = playback()
        p.play(request)
        repeat(5) { p.onBackground(); p.onForeground() }
        assertEquals(1, live().size)
        assertEquals(6, created.size)
        assertTrue(log.last().startsWith("start#6 ") && log.last().endsWith(request.url))
        p.onForeground() // a duplicate ON_START changes nothing
        assertEquals(6, created.size)
    }

    @Test fun `play twice keeps one player (the old one released first)`() {
        val p = playback()
        p.play(request); p.play(request.copy(url = "http://provider.invalid/live/2.ts"))
        assertEquals(1, live().size)
        assertEquals(listOf("start#1 http://provider.invalid/live/1.ts", "release#1", "start#2 http://provider.invalid/live/2.ts"), log)
    }

    @Test fun `a restricted channel or a profile switch stops playback, and returning does not bring it back`() {
        val p = playback()
        p.play(request)
        p.stop() // ROOMS-008: re-resolved for the new profile, now Restricted
        p.onBackground(); p.onForeground()
        assertTrue(live().isEmpty())
    }

    @Test fun `a channel resolved while the app is in the background waits for the app to return`() {
        val p = playback(foreground = false)
        p.play(request)
        assertTrue(created.isEmpty())
        p.onForeground()
        assertEquals(1, live().size)
    }

    @Test fun `the surface follows to a recreated player, and release ends everything`() {
        val p = playback()
        val surface = mockk<Surface>(relaxed = true)
        p.setSurface(surface)
        p.play(request); p.onBackground(); p.onForeground()
        assertEquals(surface, live().single().attached)
        p.release()
        assertTrue(live().isEmpty())
        p.onForeground()
        assertTrue("released means nothing restarts", live().isEmpty())
    }

    // ---------- ROOMS-003 / ROOMS-005: realtime session ----------

    private fun msg(id: String, room: String = "r1", at: Long) = SyncedRoomMessage(
        id = id, roomId = room, userId = "u", displayName = null, body = id, createdAtMs = at,
        senderContentTimestampMs = null, senderWallClockMs = at, senderLiveOffsetMs = null,
        senderConfidence = SyncConfidence.FALLBACK, senderPlayerType = tv.own.owntv.player.PlayerType.EXOPLAYER,
    )

    private class ControlledRepo : RoomRepository {
        val history = mutableListOf<SyncedRoomMessage>()
        var historyGate: CompletableDeferred<Unit>? = null
        var subscribeFails = false
        // Thread-safe: the real-dispatcher test writes these on the session's thread while the test thread polls them
        // (a plain ArrayList threw ConcurrentModificationException in waitFor, seen once on Supreme 2026-12-13).
        val subscribed: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        val left: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        @Volatile var historyFetches = 0
        val connected = MutableStateFlow(true)
        val live = MutableSharedFlow<SyncedRoomMessage>(extraBufferCapacity = 16)
        override suspend fun fetchHistoryMessages(roomId: String): RoomResult<List<SyncedRoomMessage>> {
            historyFetches++
            historyGate?.await()
            return RoomResult.Success(history.filter { it.roomId == roomId })
        }
        override suspend fun fetchHistoryReactions(roomId: String): RoomResult<List<SyncedRoomReaction>> = RoomResult.Success(emptyList())
        override suspend fun insertMessage(roomId: String, body: String, displayName: String?, stamp: RoomSyncStamp) = RoomResult.Error("n/a")
        override suspend fun insertReaction(roomId: String, emoji: String, stamp: RoomSyncStamp) = RoomResult.Error("n/a")
        override suspend fun fetchRoomsForBrand(brandId: String): RoomResult<List<SocialRoom>> = RoomResult.Success(emptyList())
        override suspend fun fetchDisplayName(userId: String): String? = null
        override fun subscribeRoom(roomId: String): RoomRealtimeStream {
            if (subscribeFails) throw IllegalStateException("socket closed")
            subscribed += roomId
            return RoomRealtimeStream(live, MutableSharedFlow())
        }
        override fun subscribeMessages(roomId: String): Flow<SyncedRoomMessage> = live
        override fun subscribeReactions(roomId: String): Flow<SyncedRoomReaction> = MutableSharedFlow()
        override suspend fun leaveRoom(roomId: String) { left += roomId }
        override fun realtimeConnected(): Flow<Boolean> = connected
    }

    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private fun session(repo: RoomRepository) = RoomRealtimeSession(repo, Dispatchers.Unconfined, cleanup)

    @Test fun `leaving while the join is still loading history never subscribes, and the room is left`() = runBlocking {
        val repo = ControlledRepo().apply { historyGate = CompletableDeferred() }
        val s = session(repo)
        s.joinRoom("r1")
        s.leaveRoom()
        // The stuck join is cancelled, so the room is left without waiting for the history that never came.
        assertEquals(listOf("r1"), repo.left)
        repo.historyGate!!.complete(Unit)
        assertTrue("no leaked subscription", repo.subscribed.isEmpty())
        assertTrue(s.deliveredMessages.value.isEmpty())
    }

    @Test fun `release still removes the room - its clean-up is not cancelled with the session`() = runBlocking {
        val repo = ControlledRepo()
        val s = session(repo)
        s.joinRoom("r1")
        assertEquals(listOf("r1"), repo.subscribed)
        s.release()
        assertEquals(listOf("r1"), repo.left)
    }

    @Test fun `releasing the screen while the join is still loading still leaves the room`() = runBlocking {
        val repo = ControlledRepo().apply { historyGate = CompletableDeferred() }
        val s = session(repo)
        s.joinRoom("r1")
        s.release()
        assertEquals(listOf("r1"), repo.left)
        repo.historyGate!!.complete(Unit)
        assertTrue(repo.subscribed.isEmpty())
    }

    @Test fun `on a real dispatcher, the room is still left after release cancels the session`() {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val repo = ControlledRepo().apply { historyGate = CompletableDeferred() }
            val s = RoomRealtimeSession(repo, executor.asCoroutineDispatcher(), cleanup)
            s.joinRoom("r1")
            waitFor { repo.historyFetches == 1 }
            s.release() // the screen leaves while the join is suspended on the history request
            waitFor { repo.left == listOf("r1") }
            assertTrue(repo.subscribed.isEmpty())
        } finally {
            executor.shutdownNow()
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met in time" }
            Thread.sleep(10)
        }
    }

    @Test fun `switching rooms quickly subscribes only the last one and leaves the first`() = runBlocking {
        val repo = ControlledRepo().apply { historyGate = CompletableDeferred() }
        val s = session(repo)
        s.joinRoom("r1")
        s.joinRoom("r2")
        repo.historyGate!!.complete(Unit)
        assertEquals(listOf("r2"), repo.subscribed)
        repo.live.emit(msg("m-r1", room = "r1", at = 1)); repo.live.emit(msg("m-r2", room = "r2", at = 2))
        assertEquals(listOf("m-r2"), s.deliveredMessages.value.map { it.message.id })
    }

    @Test fun `a failing subscription is contained - history still shows, nothing crashes`() = runBlocking {
        val repo = ControlledRepo().apply { subscribeFails = true; history += msg("h1", at = 1) }
        val s = session(repo)
        // An uncaught exception in the session's scope would crash the app; on the JVM it reaches this handler.
        val crashes = mutableListOf<Throwable>()
        val thread = Thread.currentThread()
        val previous = thread.uncaughtExceptionHandler
        thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e -> crashes += e }
        try { s.joinRoom("r1") } finally { thread.uncaughtExceptionHandler = previous }
        assertTrue("subscription failure escaped: $crashes", crashes.isEmpty())
        assertEquals(listOf("h1"), s.deliveredMessages.value.map { it.message.id })
        s.leaveRoom()
        assertEquals(listOf("r1"), repo.left)
    }

    @Test fun `after a dropped connection comes back, missed messages are fetched once and merged`() = runBlocking {
        val repo = ControlledRepo().apply { history += msg("h1", at = 1) }
        val s = session(repo)
        s.joinRoom("r1")
        assertEquals(1, repo.historyFetches)
        repo.connected.value = true // no drop: nothing refetched
        assertEquals(1, repo.historyFetches)
        repo.connected.value = false
        repo.history += msg("sent-while-offline", at = 5)
        repo.connected.value = true
        assertEquals(2, repo.historyFetches)
        assertEquals(listOf("h1", "sent-while-offline"), s.deliveredMessages.value.map { it.message.id })
        repo.live.emit(msg("sent-while-offline", at = 5)) // also arrives as an event: never duplicated
        assertEquals(2, s.deliveredMessages.value.size)
        s.leaveRoom()
        repo.connected.value = false; repo.connected.value = true
        assertEquals("no catch-up after leaving", 2, repo.historyFetches)
    }

    // ---------- wiring (ROOMS-001/002/003/004/005) ----------

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `wiring - lifecycle observer, single player, release on dispose, own channel only, newest history, room link`() {
        val screen = source("features/rooms/RoomExperienceScreen.kt")
        assertTrue(screen.contains("Lifecycle.Event.ON_STOP -> roomPlayback.onBackground()"))
        assertTrue(screen.contains("Lifecycle.Event.ON_START -> roomPlayback.onForeground()"))
        val effect = screen.substringAfter("LaunchedEffect(room.id, activeProfileId) {")
        assertTrue("ROOMS-008: the old stream stops before re-resolving", effect.trimStart().startsWith("roomPlayback.stop()"))
        assertTrue(screen.contains("realtimeSession.release()"))
        assertFalse(screen.contains("roomExoEngine"))
        assertTrue(source("features/rooms/RoomExoEngine.kt").contains("release() // never two players"))

        val repo = source("rooms/SupabaseRoomRepository.kt")
        assertTrue("pairing channels survive leaving a room",
            repo.lines().filter { it.contains("removeAllChannels(") }.all { it.trimStart().startsWith("//") })
        assertFalse(repo.contains("isRealtimeConnected = true"))
        assertFalse("ROOMS-002: newest first", repo.contains("Order.ASCENDING"))
        assertEquals(2, Regex("order\\(\"created_at\", Order.DESCENDING\\)").findAll(repo).count())

        val rooms = source("features/rooms/SocialRoomsScreen.kt")
        assertFalse("ROOMS-004: no invented open room", rooms.contains("status = \"open\""))
        assertTrue(rooms.contains("R.string.room_unavailable") && rooms.contains("else noticeMessage = roomUnavailableText"))
        val shell = source("features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("onOpenRoom = { roomId -> pendingRoomId = roomId;"))
        assertTrue(shell.contains("initialRoomId = pendingRoomId,"))
    }

    @Test fun `scheduled rooms keep their schedule, which a promoted link can no longer bypass`() {
        val now = 1_000_000L
        assertEquals(RoomAccessState.UPCOMING, RoomAccessPolicy.evaluate("scheduled", now + 60_000, null, now))
        assertEquals(RoomAccessState.OPEN, RoomAccessPolicy.evaluate("scheduled", now - 1, null, now))
        assertEquals(RoomAccessState.CLOSED, RoomAccessPolicy.evaluate("live", null, now - 1, now))
    }
}
