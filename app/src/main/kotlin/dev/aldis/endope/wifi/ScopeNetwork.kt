package dev.aldis.endope.wifi

import android.net.Network

/** Where the app is with the scope's Wi-Fi network. */
sealed interface ScopeNetwork {
    /** Nothing requested yet, or released. */
    data object Idle : ScopeNetwork

    /** A request is in flight; the system "connect to device" dialog may be showing. */
    data object Searching : ScopeNetwork

    /**
     * On the scope's network. [ssid] is the network name, or null when the app could not learn it. Android shows the
     * name only to apps with location access, so: after a probe ([WifiConnector.useCurrentWifiIfScope]) it is the name
     * the camera's devinfo reply gives, on any API level; on the already-joined path (API 29 to 32, location granted)
     * it is the joined network's; on the dialog path it is filled in from capability updates only on API 31 and 32
     * with location granted, and stays null on API 29 and 30 and on 33 and up.
     */
    data class Connected(val network: Network, val ssid: String?) : ScopeNetwork

    /** The request failed, was declined, or a permission is missing. */
    data class Unavailable(val reason: Reason) : ScopeNetwork

    /** Was Connected, and the network went away. The request stays registered until [WifiConnector.release]. */
    data object Lost : ScopeNetwork

    enum class Reason {
        /** The permission the request needs is not granted. */
        PermissionDenied,

        /**
         * The request ended without a network: no scope was found, or the user dismissed the system dialog. Android
         * reports both the same way, so this is also the reason for a declined dialog.
         */
        NotFound,

        /** Not produced: Android does not tell a declined dialog apart from a scope it could not find ([NotFound]). */
        Declined,

        /** Wi-Fi is turned off. */
        WifiOff,
    }
}

/** The public form of a [ScopeLink] state. */
internal fun LinkState<Network>.toScopeNetwork(): ScopeNetwork = when (this) {
    LinkState.Idle -> ScopeNetwork.Idle
    LinkState.Searching -> ScopeNetwork.Searching
    is LinkState.Connected -> ScopeNetwork.Connected(network, ssid)
    is LinkState.Unavailable -> ScopeNetwork.Unavailable(reason)
    LinkState.Lost -> ScopeNetwork.Lost
}
