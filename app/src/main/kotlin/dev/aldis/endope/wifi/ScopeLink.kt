package dev.aldis.endope.wifi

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
     * @throws SecurityException when a permission the request needs is missing.
     */
    fun requestScope(events: LinkEvents<N>): Registration

    /**
     * Requests any Wi-Fi network without the internet capability, which the network the device already joined
     * satisfies, so Android keeps that network up while it is in use; reports through [events] like [requestScope].
     */
    fun holdWifi(events: LinkEvents<N>): Registration
}

/**
 * The connect and release rules of [WifiConnector], free of Android classes.
 *
 * At most one request is registered at a time, and only the live one ([attempt]) may change the state: callbacks of a
 * request that was released or replaced are ignored, since Android delivers them asynchronously and may still deliver
 * one after unregistering. Every member is safe to call from any thread; [onChange] runs under the lock.
 */
internal class ScopeLink<N : Any>(
    private val platform: WifiPlatform<N>,
    private val sdkInt: Int,
    private val onChange: (LinkState<N>) -> Unit,
) {
    private val lock = Any()
    private var attempt: Attempt? = null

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
            else -> start(Attempt(joinedNetwork = null), LinkState.Searching, platform::requestScope)
        }
    }

    /**
     * Holds [network], which a probe found answering as the scope, as the already-joined path does, and returns true
     * once Connected. Already Connected: keeps that and returns true. Replaces any other request, including one that
     * is Searching, since the device is on the scope's network after all.
     *
     * @param name the scope's SSID when the probe reply named it.
     */
    fun adopt(network: N, name: String?): Boolean = synchronized(lock) {
        if (state is LinkState.Connected) return true
        cancelAttempt()
        start(Attempt(joinedNetwork = network), LinkState.Connected(network, name), platform::holdWifi)
        state is LinkState.Connected
    }

    /** See [WifiConnector.release]. */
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
     * One registered request. [joinedNetwork] is set when holding a network the device had already joined; then only
     * that network counts, since the plain Wi-Fi request could later be met by another Wi-Fi network.
     */
    private inner class Attempt(private val joinedNetwork: N?) : LinkEvents<N> {
        var registration: Registration? = null

        override fun onAvailable(network: N) = whenLive {
            if (joinedNetwork != null && network != joinedNetwork) return@whenLive
            val current = state
            if (current is LinkState.Connected && current.network == network) return@whenLive
            state = LinkState.Connected(network, ssid = null)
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
            if (current is LinkState.Connected && current.network == network) state = LinkState.Lost
        }

        override fun onWifiDisabled() = whenLive {
            // Android may leave the request hanging with Wi-Fi off; end it so connect() can start over.
            if (state == LinkState.Searching) {
                cancelAttempt()
                state = LinkState.Unavailable(ScopeNetwork.Reason.WifiOff)
            }
        }

        override fun onUnavailable() = whenLive {
            if (state == LinkState.Searching) {
                val reason = if (platform.isWifiEnabled()) ScopeNetwork.Reason.NotFound else ScopeNetwork.Reason.WifiOff
                state = LinkState.Unavailable(reason)
            }
        }

        private inline fun whenLive(block: () -> Unit) = synchronized(lock) {
            if (attempt === this) block()
        }
    }
}
