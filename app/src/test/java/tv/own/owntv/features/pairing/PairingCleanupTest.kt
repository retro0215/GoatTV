package tv.own.owntv.features.pairing

import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.rooms.RoomResult
import tv.own.owntv.rooms.TvPairingInfo
import tv.own.owntv.rooms.TvPairingService
import java.io.File

/** BUG-040: the pairing session is tidied up however the screen is left, with the Back button's rules. */
class PairingCleanupTest {

    private class FakeService : TvPairingService {
        val calls = mutableListOf<String>()
        override suspend fun createPairingSession(roomId: String?): RoomResult<TvPairingInfo> = RoomResult.Error("n/a")
        override fun observePairingStatus(): Flow<TvPairingInfo?> = emptyFlow()
        override suspend fun cancelPairing(): RoomResult<Boolean> { calls += "cancel"; return RoomResult.Success(true) }
        override suspend fun clear() { calls += "clear" }
        override fun observeRoomConnection(roomId: String): Flow<Boolean> = emptyFlow()
    }

    private val now = CoroutineScope(Dispatchers.Unconfined)

    @Test fun `an open code is cancelled and cleared, a finished one cleared, a claimed one kept`() {
        val info = mockk<TvPairingInfo>(relaxed = true)
        val cases = mapOf(
            ConnectPhoneUiState.Active(info, 60) to listOf("cancel", "clear"),
            ConnectPhoneUiState.Expired to listOf("clear"),
            ConnectPhoneUiState.Cancelled to listOf("clear"),
            ConnectPhoneUiState.Error("x") to listOf("clear"),
            ConnectPhoneUiState.Claimed(info) to emptyList(),
            ConnectPhoneUiState.Loading to emptyList(),
        )
        for ((state, expected) in cases) {
            val service = FakeService()
            PairingCleanup.run(service, PairingCleanup.actionFor(state), now)
            assertEquals(state.toString(), expected, service.calls)
        }
    }

    @Test fun `a failing cancel still clears locally`() {
        val service = object : TvPairingService by FakeService() {
            val calls = mutableListOf<String>()
            override suspend fun cancelPairing(): RoomResult<Boolean> = throw IllegalStateException("offline")
            override suspend fun clear() { calls += "clear" }
        }
        PairingCleanup.run(service, PairingCleanup.Action.CANCEL_AND_CLEAR, now)
        assertEquals(listOf("clear"), service.calls)
    }

    @Test fun `wiring - cleanup on dispose, requests in the screen's scope, no detached scopes`() {
        val screen = (File("src/main/java/tv/own/owntv/features/pairing/ConnectPhoneScreen.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/pairing/ConnectPhoneScreen.kt")).readText()
        assertTrue(screen.contains("onDispose { PairingCleanup.run(pairingService, PairingCleanup.actionFor(latestState)) }"))
        assertFalse(screen.contains("kotlinx.coroutines.CoroutineScope("))
        assertEquals(2, Regex("screenScope\\.launch \\{").findAll(screen).count())
        assertTrue("Back no longer cleans up on its own (it would run twice)", screen.contains("val handleBack: () -> Unit = { onBack() }"))
    }
}
