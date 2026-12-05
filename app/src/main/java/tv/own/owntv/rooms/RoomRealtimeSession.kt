package tv.own.owntv.rooms

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import tv.own.owntv.player.DeliveredMessage
import tv.own.owntv.player.DeliveredReaction
import tv.own.owntv.player.PlayerType
import tv.own.owntv.player.RoomSyncStamp
import tv.own.owntv.player.SyncConfidence
import tv.own.owntv.player.SyncDeliveryDecision
import tv.own.owntv.player.SyncedRoomMessage
import tv.own.owntv.player.SyncedRoomReaction
import kotlin.coroutines.CoroutineContext

/**
 * A room's chat and reactions for one screen.
 *
 * ROOMS-003: the join ran in an untracked coroutine. Leaving while it was still fetching history cancelled nothing,
 * so the join went on to subscribe — a realtime channel nobody would ever remove — and the screen never called
 * [release], so this scope lived on. Now the join is one tracked job: [leaveRoom] cancels it and removes the room's
 * channel only after that job has finished (so a subscription made in the meantime is removed too), every step
 * re-checks that the room is still the active one, a failing subscription is contained, and the clean-up runs in
 * [cleanupScope], which [release] does not cancel.
 *
 * ROOMS-005 (session part): the realtime client reconnects and rejoins on its own; messages sent while this TV was
 * offline never arrive as events. After a drop and reconnect the history is fetched once and merged (by id).
 */
class RoomRealtimeSession(
    private val repository: RoomRepository,
    private val dispatcher: CoroutineContext = Dispatchers.Main.immediate,
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var activeRoomId: String? = null
    private var joiningRoomId: String? = null
    private var joinJob: Job? = null
    private var messageSubJob: Job? = null
    private var reactionSubJob: Job? = null
    private var reconnectJob: Job? = null

    private val _deliveredMessages = MutableStateFlow<List<DeliveredMessage>>(emptyList())
    val deliveredMessages: StateFlow<List<DeliveredMessage>> = _deliveredMessages.asStateFlow()

    private val _deliveredReactions = MutableStateFlow<List<DeliveredReaction>>(emptyList())
    val deliveredReactions: StateFlow<List<DeliveredReaction>> = _deliveredReactions.asStateFlow()

    fun joinRoom(roomId: String) {
        val previous = joinJob
        joiningRoomId = roomId
        joinJob = scope.launch {
            previous?.cancelAndJoin()
            val oldRoom = activeRoomId
            activeRoomId = null
            cancelSubscriptions()

            if (oldRoom != null && oldRoom != roomId) {
                repository.leaveRoom(oldRoom)
            }
            clearRoomInternal()

            activeRoomId = roomId

            // 1. Fetch history
            loadHistory(roomId)
            if (activeRoomId != roomId) return@launch

            // 2. Subscribe. A failure here is contained: chat stays empty, nothing crashes or leaks.
            val stream = try {
                repository.subscribeRoom(roomId)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                tv.own.owntv.core.diagnostics.SafeLog.e("RoomRealtimeSession", "Room subscription failed: ${e.message}", e)
                return@launch
            }
            if (!isActive || activeRoomId != roomId) return@launch

            messageSubJob = stream.messages
                .onEach { msg ->
                    if (activeRoomId == roomId) {
                        try {
                            if (msg.roomId == roomId) {
                                appendMessage(msg)
                            }
                        } catch (e: Exception) {
                            tv.own.owntv.core.diagnostics.SafeLog.e("RoomRealtimeSession", "Error processing realtime message: ${e.message}", e)
                        }
                    }
                }
                .launchIn(scope)

            reactionSubJob = stream.reactions
                .onEach { react ->
                    if (activeRoomId == roomId) {
                        try {
                            if (react.roomId == roomId) {
                                appendReaction(react)
                            }
                        } catch (e: Exception) {
                            tv.own.owntv.core.diagnostics.SafeLog.e("RoomRealtimeSession", "Error processing realtime reaction: ${e.message}", e)
                        }
                    }
                }
                .launchIn(scope)

            // 3. After a dropped connection comes back, catch up once on what was missed (no reconnect loop of our
            // own: the realtime client reconnects with its own delay).
            reconnectJob = scope.launch {
                var connectedBefore = false
                var dropped = false
                repository.realtimeConnected().collect { connected ->
                    if (!connected && connectedBefore) dropped = true
                    if (connected) {
                        if (dropped && activeRoomId == roomId) {
                            dropped = false
                            loadHistory(roomId, merge = true)
                        }
                        connectedBefore = true
                    }
                }
            }
        }
    }

    private suspend fun loadHistory(roomId: String, merge: Boolean = false) {
        val msgResult = repository.fetchHistoryMessages(roomId)
        if (activeRoomId != roomId) return
        if (msgResult is RoomResult.Success) {
            if (merge) msgResult.data.forEach(::appendMessage)
            else _deliveredMessages.value = msgResult.data
                .sortedBy { it.createdAtMs }
                .takeLast(100)
                .map { DeliveredMessage(it, SyncDeliveryDecision.SHOW_NOW) }
        }

        val reactResult = repository.fetchHistoryReactions(roomId)
        if (activeRoomId != roomId) return
        if (reactResult is RoomResult.Success) {
            if (merge) reactResult.data.forEach(::appendReaction)
            else _deliveredReactions.value = reactResult.data
                .sortedBy { it.createdAtMs }
                .takeLast(200)
                .map { DeliveredReaction(it, SyncDeliveryDecision.SHOW_NOW) }
        }
    }

    private fun cancelSubscriptions() {
        messageSubJob?.cancel()
        reactionSubJob?.cancel()
        reconnectJob?.cancel()
        messageSubJob = null
        reactionSubJob = null
        reconnectJob = null
    }

    private fun appendMessage(message: SyncedRoomMessage) {
        val current = _deliveredMessages.value
        if (current.any { it.message.id == message.id }) return
        val updated = (current + DeliveredMessage(message, SyncDeliveryDecision.SHOW_NOW))
            .sortedBy { it.message.createdAtMs }
            .takeLast(100)
        _deliveredMessages.value = updated
    }

    private fun appendReaction(reaction: SyncedRoomReaction) {
        val current = _deliveredReactions.value
        if (current.any { it.reaction.id == reaction.id }) return
        val updated = (current + DeliveredReaction(reaction, SyncDeliveryDecision.SHOW_NOW))
            .sortedBy { it.reaction.createdAtMs }
            .takeLast(200)
        _deliveredReactions.value = updated
    }

    private fun clearRoomInternal() {
        _deliveredMessages.value = emptyList()
        _deliveredReactions.value = emptyList()
    }

    fun leaveRoom() {
        val oldRoom = activeRoomId ?: joiningRoomId
        activeRoomId = null
        joiningRoomId = null
        val pendingJoin = joinJob
        pendingJoin?.cancel()
        joinJob = null
        cancelSubscriptions()
        clearRoomInternal()

        if (oldRoom != null) {
            // After the join has really stopped: a subscription it made meanwhile is removed as well.
            cleanupScope.launch {
                pendingJoin?.join()
                repository.leaveRoom(oldRoom)
            }
        }
    }

    suspend fun sendMessage(roomId: String, body: String, displayName: String?): RoomResult<SyncedRoomMessage> {
        if (body.isBlank()) {
            return RoomResult.Error("Message body cannot be blank")
        }
        val stamp = RoomSyncStamp(
            contentTimestampMs = null,
            wallClockMs = System.currentTimeMillis(),
            liveOffsetMs = null,
            confidence = SyncConfidence.FALLBACK,
            playerType = PlayerType.EXOPLAYER
        )
        val result = repository.insertMessage(roomId, body, displayName, stamp)
        if (result is RoomResult.Success) {
            if (activeRoomId == roomId) {
                appendMessage(result.data)
            }
        }
        return result
    }

    suspend fun sendReaction(roomId: String, emoji: String): RoomResult<SyncedRoomReaction> {
        if (emoji.isBlank()) {
            return RoomResult.Error("Reaction emoji cannot be blank")
        }
        val stamp = RoomSyncStamp(
            contentTimestampMs = null,
            wallClockMs = System.currentTimeMillis(),
            liveOffsetMs = null,
            confidence = SyncConfidence.FALLBACK,
            playerType = PlayerType.EXOPLAYER
        )
        val result = repository.insertReaction(roomId, emoji, stamp)
        if (result is RoomResult.Success) {
            if (activeRoomId == roomId) {
                appendReaction(result.data)
            }
        }
        return result
    }

    /** When the screen leaves: the clean-up started by [leaveRoom] runs in [cleanupScope] and is not cancelled. */
    fun release() {
        leaveRoom()
        scope.cancel()
    }
}
