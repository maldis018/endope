package dev.aldis.endope.wifi

import android.net.Network

/** Where the app is with the scope's Wi-Fi network. */
sealed interface ScopeNetwork {
    /** Nothing requested yet, or released. */
    data object Idle : ScopeNetwork

    /** A request is in flight; the system "connect to device" dialog may be showing. */
    data object Searching : ScopeNetwork

    /**
     * On the scope's network. [ssid] is the network name, or null until the app learns it. Android shows the name only
     * to apps with location access, so the app mostly asks the camera, whose devinfo reply names it: after a probe
     * ([WifiConnector.useCurrentWifiIfScope]) the name is there at once; on the dialog path it starts null and is
     * filled in when the camera answers, shortly after connecting (on API 31 and 32 with location granted it may come
     * first from capability updates). On the already-joined path (API 29 to 32, location granted) it is the joined
     * network's name.
     */
    data class Connected(val network: Network, val ssid: String?) : ScopeNetwork

    /** The request failed, was declined, or a permission is missing. */
    data class Unavailable(val reason: Reason) : ScopeNetwork

    /**
     * Was Connected, and the network went away. When the scope's access point is known and approved, the connector
     * asks for it again at once, so the state returns to Connected (with a new network) without a tap once the scope
     * is back, or to Unavailable(WifiOff) while Wi-Fi is off and back to Lost when it is on; [WifiConnector.connect]
     * leaves that request alone. After ten minutes without the scope it gives up with Unavailable(NotFound). Otherwise the old request stays registered until
     * [WifiConnector.connect] or [WifiConnector.release]. If asking again fails, that is logged and no request is left.
     */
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
