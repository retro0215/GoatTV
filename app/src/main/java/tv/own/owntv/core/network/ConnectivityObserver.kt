package tv.own.owntv.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Observes network reachability so the UI can warn the user when they're offline (playback / sync
 * won't work). Emits the current state immediately and on every change.
 */
class ConnectivityObserver(private val context: Context) {

    private val cm: ConnectivityManager?
        get() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /** NET-001: validated internet, with the "validated once" rule for networks that never validate. */
    private val reachability = InternetReachability()

    private fun online(network: Network?, caps: NetworkCapabilities?): Boolean = reachability.isOnline(
        networkId = network?.networkHandle,
        hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
        validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
        captivePortal = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true,
    )

    /**
     * A best-effort snapshot of whether the default network reaches the internet (see [InternetReachability]).
     * NET-001: a network that only claims internet no longer counts once it has been seen validated and lost it.
     */
    fun isOnlineNow(): Boolean {
        val manager = cm ?: return true
        val network = manager.activeNetwork ?: return false
        return online(network, manager.getNetworkCapabilities(network))
    }

    /**
     * Phase 10E (NET-001 review): a usable default network is present (internet claimed, not a captive portal), so a
     * playback start, reconnect or import should be tried. Unlike [isOnlineNow], lost validation alone does not say
     * no: the provider may still answer (see [InternetReachability.canAttempt]).
     */
    /** "wifi", "ethernet", "cellular", "none" or "unknown": a category only, for Ask AI support questions. */
    fun networkKind(): String {
        val manager = cm ?: return "unknown"
        val caps = manager.getNetworkCapabilities(manager.activeNetwork ?: return "none") ?: return "unknown"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "unknown"
        }
    }

    fun canAttemptNow(): Boolean {
        val manager = cm ?: return true
        val network = manager.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(network)
        return reachability.canAttempt(
            networkId = network.networkHandle,
            hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            captivePortal = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true,
        )
    }

    val isOnline: Flow<Boolean> = callbackFlow {
        // NET-001: the DEFAULT network only (the one requests use). Listening to every network let a second
        // interface that claims internet (a cable-less Ethernet port, a VPN) answer for the one in use.
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(isOnlineNow()) }
            override fun onLost(network: Network) {
                reachability.forget(network.networkHandle)
                trySend(isOnlineNow())
            }
            override fun onUnavailable() { trySend(false) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(online(network, caps))
            }
        }
        trySend(isOnlineNow())
        val manager = cm
        manager?.registerDefaultNetworkCallback(callback)
        // Poll every 20s — on devices where a network interface stays "up" forever
        // (Ethernet without cable, some TV firmwares), callbacks never fire. This
        // ensures the offline banner still appears when internet is unreachable.
        val pollJob = launch { while (isActive) { delay(20_000); trySend(isOnlineNow()) } }
        awaitClose { pollJob.cancel(); runCatching { manager?.unregisterNetworkCallback(callback) } }
    }.distinctUntilChanged()
}
