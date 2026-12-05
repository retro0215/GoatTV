package tv.own.owntv.features.pairing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import tv.own.owntv.rooms.TvPairingService

/**
 * BUG-040: what leaving the pairing screen must tidy up, however it is left. Cleanup used to happen only on its Back
 * button; leaving through the sidebar, Home or a profile switch left the pairing session open (and its realtime
 * channel subscribed), and the Retry / New-code requests ran in detached scopes that outlived the screen.
 *
 * The rules are the Back button's, unchanged: an open code is cancelled on the server and cleared; a finished one
 * (expired, cancelled, failed) is only cleared; a CLAIMED pairing is kept — the room needs that connection.
 */
internal object PairingCleanup {
    enum class Action { NONE, CLEAR, CANCEL_AND_CLEAR }

    fun actionFor(state: ConnectPhoneUiState): Action = when (state) {
        is ConnectPhoneUiState.Active -> Action.CANCEL_AND_CLEAR
        ConnectPhoneUiState.Expired, ConnectPhoneUiState.Cancelled, is ConnectPhoneUiState.Error -> Action.CLEAR
        ConnectPhoneUiState.Loading, is ConnectPhoneUiState.Claimed -> Action.NONE
    }

    /**
     * Runs after the screen has gone, so not in the screen's scope (cancelled with it). Short-lived: one request
     * and a local clear.
     */
    fun run(service: TvPairingService, action: Action, scope: CoroutineScope = cleanupScope) {
        if (action == Action.NONE) return
        scope.launch {
            if (action == Action.CANCEL_AND_CLEAR) runCatching { service.cancelPairing() }
            runCatching { service.clear() }
        }
    }

    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}
