package tv.own.owntv.core.network

/**
 * NET-001 (Phase 10D): whether the default network can reach the internet, from the signals Android already has —
 * no probes of our own.
 *
 * Before, a network that merely *claimed* internet (`NET_CAPABILITY_INTERNET`) counted as online, so with the router
 * up and the internet down no offline banner appeared and Live TV never resumed by itself after the outage (its
 * resume waits for "offline → online").
 *
 * The rule, per network:
 *  - no INTERNET capability, or a captive portal (a sign-in page) → offline;
 *  - VALIDATED (Android's own check succeeded) → online;
 *  - not validated, on a network that HAS validated before → offline: the internet was confirmed and has gone away;
 *  - not validated, on a network that has never validated → online. Some TV firmwares never validate, Android's check
 *    endpoint can be blocked (some countries, some DNS or proxy setups) while the IPTV provider works, a LAN-only
 *    provider never validates, and a just-joined network has not finished validating. Trusting the claim there is
 *    what keeps a working provider from being reported offline.
 *
 * Pure, so every combination is unit-tested; [ConnectivityObserver] feeds it the real capabilities.
 */
class InternetReachability {
    private val validatedSeen = java.util.Collections.synchronizedSet(HashSet<Long>())

    fun isOnline(networkId: Long?, hasInternet: Boolean, validated: Boolean, captivePortal: Boolean): Boolean {
        if (networkId == null || !hasInternet || captivePortal) return false
        if (validated) {
            validatedSeen += networkId
            return true
        }
        return networkId !in validatedSeen
    }

    /**
     * Phase 10E review of NET-001: whether a request is worth ATTEMPTING. A network that claims internet and is not a
     * captive portal may still reach the provider when Android's validation fails (a VPN, a custom DNS or proxy, a
     * blocked check endpoint, a LAN provider), so losing validation alone never stops an attempt, a reconnect or an
     * import: the request's own outcome decides. [isOnline] stays the rule for the offline banner and for "the
     * internet came back".
     */
    fun canAttempt(networkId: Long?, hasInternet: Boolean, captivePortal: Boolean): Boolean =
        networkId != null && hasInternet && !captivePortal

    /** The network is gone; a later network with the same id starts with no history. */
    fun forget(networkId: Long) {
        validatedSeen -= networkId
    }
}
