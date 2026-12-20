package dev.aldis.endope.wifi

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Where a [ScopeLink] is. Mirrors [ScopeNetwork] with the network type left open, because `android.net.Network` can't
 * be constructed in JVM unit tests. [WifiConnector] maps it to [ScopeNetwork].
 */
internal sealed interface LinkState<out N> {
    data object Idle : LinkState<Nothing>
    data object Searching : LinkState<Nothing>
    data class Connected<N>(val network: N, val ssid: String?) : LinkState<N>
    data class Unavailable(val reason: ScopeNetwork.Reason) : LinkState<Nothing>
    data object Lost : LinkState<Nothing>
}

/** The Wi-Fi network the device is on now, with its SSID as `WifiInfo.getSSID()` reports it. */
internal data class CurrentWifi<N>(val network: N, val reportedSsid: String?)

/** A registered network request. [cancel] unregisters it; [ScopeLink] calls it at most once. */
internal fun interface Registration {
    fun cancel()
}

/** Network callbacks of one request, already reduced to what [ScopeLink] needs. */
internal interface LinkEvents<N> {
    fun onAvailable(network: N)

    /** The SSID of [network] as `WifiInfo.getSSID()` reports it, from a capabilities update. */
    fun onSsid(network: N, reportedSsid: String?)

    fun onLost(network: N)

    fun onUnavailable()

    /** Wi-Fi was turned off. Only [WifiPlatform.requestScope] reports it; a held network reports [onLost] instead. */
    fun onWifiDisabled()
}

/**
 * How long a connect() with the remembered access point waits for it. Such a request shows no dialog, so without a
 * limit a scope that is off or away would leave the state Searching with nothing on screen; after the limit the state
 * is Unavailable(NotFound), the access point is forgotten, and the next connect() asks with the dialog again.
 */
internal val EXACT_CONNECT_TIMEOUT: Duration = 20.seconds

/** What [ScopeLink] needs from Android. [WifiConnector] implements it over ConnectivityManager and WifiManager. */
internal interface WifiPlatform<N> {
    /** The Wi-Fi network the device is on now, or null when it is on none. */
    fun currentWifi(): CurrentWifi<N>?

    fun isWifiEnabled(): Boolean

    fun isGranted(permission: String): Boolean

    /**
     * Requests the scope's network with a `WifiNetworkSpecifier` and keeps the request registered until the returned
     * registration is cancelled. Also watches the Wi-Fi state while registered, since a request may never end while
     * Wi-Fi is off. May deliver [events] before returning.
     *
     * @param exact the access point to ask for by exact SSID and BSSID, which Android connects to without a dialog
     *   once the user approved it for this app; null asks for any `Suear-` network, with the dialog.
     * @param giveUpAfter when set, [LinkEvents.onUnavailable] follows if no network turned up by then.
     * @throws SecurityException when a permission the request needs is missing.
     */
    fun requestScope(events: LinkEvents<N>, exact: ScopeAccessPoint?, giveUpAfter: Duration?): Registration

    /**
     * Requests any Wi-Fi network without the internet capability, which the network the device already joined
     * satisfies, so Android keeps that network up while it is in use; reports through [events] like [requestScope].
     */
    fun holdWifi(events: LinkEvents<N>): Registration

    /**
     * Asks the camera on [network] which access point it runs (its devinfo reply), off the calling thread, and calls
     * [onIdentified] from any thread when the reply names one. Says nothing otherwise.
     */
    fun identify(network: N, onIdentified: (ScopeAccessPoint) -> Unit)

    /** The access point remembered by [saveKnownScope], across app restarts, or null. */
    fun loadKnownScope(): ScopeAccessPoint?

    fun saveKnownScope(accessPoint: ScopeAccessPoint?)
}

/**
 * The connect and release rules of [WifiConnector], free of Android classes.
 *
 * At most one request is registered at a time, and only the live one ([attempt]) may change the state: callbacks of a
 * request that was released or replaced are ignored, since Android delivers them asynchronously and may still deliver
 * one after unregistering. Every member is safe to call from any thread; [onChange] runs under the lock.
 *
 * Reconnecting without a tap: Android skips the dialog for an open network only when the request names its exact SSID
 * and BSSID and the user approved that access point for this app before (AOSP WifiNetworkFactory,
 * `isAccessPointApprovedInInternalApprovalList`). The app can't read either without location access, so once
 * connected it asks the camera ([WifiPlatform.identify]) and remembers the answer ([known]). A network lost while one
 * is remembered is asked for again by that exact pair right away, and connect() uses it too.
 */
internal class ScopeLink<N : Any>(
    private val platform: WifiPlatform<N>,
    private val sdkInt: Int,
    private val onChange: (LinkState<N>) -> Unit,
) {
    private val lock = Any()
    private var attempt: Attempt? = null

    /** The scope's access point once learned; read once at startup (a small preferences file). */
    private var known: ScopeAccessPoint? = platform.loadKnownScope()

    var state: LinkState<N> = LinkState.Idle
        get() = synchronized(lock) { field }
        private set(value) {
            if (field != value) {
                field = value
                onChange(value)
            }
        }

    /** See [WifiConnector.missingPermissions]. */
    fun missingPermissions(): List<String> = synchronized(lock) {
        if (joinedScope() != null) emptyList() else missingSpecifierPermissions(sdkInt, platform::isGranted)
    }

    /** See [WifiConnector.connect]. A no-op while Searching or Connected, so the live request is never doubled. */
    fun connect(): Unit = synchronized(lock) {
        if (state == LinkState.Searching || state is LinkState.Connected) return
        cancelAttempt()

        val joined = joinedScope()
        if (joined != null) {
            val (network, name) = joined
            start(Attempt(joinedNetwork = network), LinkState.Connected(network, name), platform::holdWifi)
            return
        }
        when {
            missingSpecifierPermissions(sdkInt, platform::isGranted).isNotEmpty() ->
                state = LinkState.Unavailable(ScopeNetwork.Reason.PermissionDenied)
            !platform.isWifiEnabled() -> state = LinkState.Unavailable(ScopeNetwork.Reason.WifiOff)
            else -> {
                val exact = known
                val giveUpAfter = if (exact != null) EXACT_CONNECT_TIMEOUT else null
                start(Attempt(joinedNetwork = null, exact = exact), LinkState.Searching) {
                    platform.requestScope(it, exact, giveUpAfter)
                }
            }
        }
    }

    /**
     * Holds [network], which a probe found answering as the scope, as the already-joined path does, and returns true
     * once Connected. Already Connected: keeps that and returns true. Replaces any other request, including one that
     * is Searching, since the device is on the scope's network after all.
     *
     * @param accessPoint the scope's access point when the probe reply named it; remembered for reconnecting.
     */
    fun adopt(network: N, accessPoint: ScopeAccessPoint?): Boolean = synchronized(lock) {
        if (state is LinkState.Connected) return true
        cancelAttempt()
        if (accessPoint != null) remember(accessPoint)
        start(Attempt(joinedNetwork = network), LinkState.Connected(network, accessPoint?.ssid), platform::holdWifi)
        state is LinkState.Connected
    }

    /** See [WifiConnector.release]. The remembered access point stays. */
    fun release(): Unit = synchronized(lock) {
        cancelAttempt()
        state = LinkState.Idle
    }

    /** The current Wi-Fi network and its name when it is a scope's. */
    private fun joinedScope(): Pair<N, String>? {
        val wifi = platform.currentWifi() ?: return null
        val name = normalizeSsid(wifi.reportedSsid)
        return if (name != null && isScopeSsid(name)) wifi.network to name else null
    }

    private fun remember(accessPoint: ScopeAccessPoint?) {
        if (known == accessPoint) return
        known = accessPoint
        platform.saveKnownScope(accessPoint)
    }

    /**
     * Makes [next] the live attempt in state [initial] before registering, so events delivered during [register] are
     * not taken for stale ones. A request that throws was never registered, so it is dropped without a cancel.
     */
    private fun start(next: Attempt, initial: LinkState<N>, register: (LinkEvents<N>) -> Registration) {
        attempt = next
        state = initial
        try {
            next.registration = register(next)
        } catch (e: SecurityException) {
            attempt = null
            state = LinkState.Unavailable(ScopeNetwork.Reason.PermissionDenied)
        } catch (e: RuntimeException) {
            attempt = null
            state = LinkState.Idle
            throw e
        }
    }

    private fun cancelAttempt() {
        val live = attempt ?: return
        attempt = null
        live.registration?.cancel()
    }

    /**
     * After the live network was lost, asks for the remembered access point again so Android reconnects on its own
     * when the scope is back. The state stays Lost meanwhile. Skipped without a remembered access point, without the
     * permission or with Wi-Fi off; then connect() starts over. A request that fails leaves the state Lost too, since
     * this runs in a network callback where an exception would end the app.
     */
    private fun reconnect() {
        val exact = known ?: return
        if (missingSpecifierPermissions(sdkInt, platform::isGranted).isNotEmpty() || !platform.isWifiEnabled()) return
        cancelAttempt()
        try {
            start(Attempt(joinedNetwork = null, exact = exact), LinkState.Lost) {
                platform.requestScope(it, exact, giveUpAfter = null)
            }
        } catch (e: RuntimeException) {
            state = LinkState.Lost
        }
    }

    /**
     * One registered request. [joinedNetwork] is set when holding a network the device had already joined; then only
     * that network counts, since the plain Wi-Fi request could later be met by another Wi-Fi network. [exact] is set
     * when the request asks for the remembered access point.
     */
    private inner class Attempt(
        private val joinedNetwork: N?,
        private val exact: ScopeAccessPoint? = null,
    ) : LinkEvents<N> {
        var registration: Registration? = null

        override fun onAvailable(network: N) = whenLive {
            if (joinedNetwork != null && network != joinedNetwork) return@whenLive
            val current = state
            if (current is LinkState.Connected && current.network == network) return@whenLive
            state = LinkState.Connected(network, ssid = null)
            platform.identify(network) { identified(network, it) }
        }

        override fun onSsid(network: N, reportedSsid: String?) = whenLive {
            val current = state
            val name = normalizeSsid(reportedSsid)
            if (current is LinkState.Connected && current.network == network && name != null) {
                state = current.copy(ssid = name)
            }
        }

        override fun onLost(network: N) = whenLive {
            val current = state
            if (current is LinkState.Connected && current.network == network) {
                state = LinkState.Lost
                reconnect()
            }
        }

        override fun onWifiDisabled() = whenLive {
            // Android may leave the request hanging with Wi-Fi off; end it so connect() can start over.
            if (state == LinkState.Searching) {
                cancelAttempt()
                state = LinkState.Unavailable(ScopeNetwork.Reason.WifiOff)
            }
        }

        override fun onUnavailable() = whenLive {
            // An exact request that ends without a network (timed out, or the dialog was declined) may name the wrong
            // access point; forget it so the next connect() asks for any scope with the dialog.
            if (exact != null) remember(null)
            if (state == LinkState.Searching || (exact != null && state == LinkState.Lost)) {
                val reason = if (platform.isWifiEnabled()) ScopeNetwork.Reason.NotFound else ScopeNetwork.Reason.WifiOff
                state = LinkState.Unavailable(reason)
            }
        }

        /** The camera on [network] named its access point: remember it, and show its SSID while still connected. */
        private fun identified(network: N, accessPoint: ScopeAccessPoint) = whenLive {
            val current = state
            if (current is LinkState.Connected && current.network == network) {
                remember(accessPoint)
                state = current.copy(ssid = accessPoint.ssid)
            }
        }

        private inline fun whenLive(block: () -> Unit) = synchronized(lock) {
            if (attempt === this) block()
        }
    }
}
