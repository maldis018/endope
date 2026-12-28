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

    /**
     * Wi-Fi is on. Only [WifiPlatform.requestScope] reports it, and also once right after registering (the broadcast
     * is sticky), so it only means something after [onWifiDisabled].
     */
    fun onWifiEnabled()
}

/**
 * How long a connect() with the remembered access point waits for it. An approved pair shows no dialog, so without a
 * limit a scope that is off or away would leave the state Searching with nothing to act on; after the limit the state
 * is Unavailable(NotFound), and the next connect() asks with the dialog.
 *
 * It has to outlast Android's second scan. When the scope's network was just released (the app was restarted, or the
 * user left with Back), Android joins a saved network at once, which aborts the request's first scan. It scans again
 * 10 s later, and that scan takes about 10 s more: in the tablet logs of 2026-12-27 and 28 the scope was found 22 to
 * 25 s after the request, so the earlier limit of 20 s reported a scope that was on as not found.
 */
internal val EXACT_CONNECT_TIMEOUT: Duration = 35.seconds

/**
 * While Lost, the reconnect request is registered afresh this often. Android's WifiNetworkFactory can drop a pending
 * specifier request and never act on it again while it stays registered (seen on the tablet after Wi-Fi was turned
 * off and on), so a fresh request is the only way to make it look again.
 */
internal val REARM_EVERY: Duration = 30.seconds

/**
 * How many times the reconnect is registered afresh on [REARM_EVERY] before it gives up with Unavailable(NotFound):
 * the give-up comes at the next tick, after 21 intervals (about ten and a half minutes) of continuous Lost. Time in
 * Unavailable(WifiOff) does not count, and the budget starts over when Wi-Fi comes back, on purpose: the user just
 * turned Wi-Fi on, so a fresh window is what they expect, and flapping Wi-Fi is the user's doing, not a loop.
 */
internal const val MAX_REARMS = 20

private val WIFI_OFF = LinkState.Unavailable(ScopeNetwork.Reason.WifiOff)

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

    /** Runs [action] once after [delay] unless the returned registration is cancelled first. */
    fun schedule(delay: Duration, action: () -> Unit): Registration

    /** The scope remembered by [saveKnownScope], across app restarts, or null. */
    fun loadKnownScope(): KnownScope?

    fun saveKnownScope(scope: KnownScope?)
}

/**
 * A scope's access point as [ScopeLink] remembers it.
 *
 * @property approved learned on a connection made through this app's own specifier request, so the user approved the
 *   access point for this app (or Android bypassed the dialog because it already was). A pair learned from a network
 *   joined in Settings is not; an exact request for it still shows a one-network dialog the first time.
 * @property confirmed an exact request for this pair connected, so the devinfo MAC is this access point's BSSID.
 */
internal data class KnownScope(val accessPoint: ScopeAccessPoint, val approved: Boolean, val confirmed: Boolean)

/**
 * The connect and release rules of [WifiConnector], free of Android classes.
 *
 * At most one request is registered at a time, and only the live one ([attempt]) may change the state: callbacks of a
 * request that was released or replaced are ignored, since Android delivers them asynchronously and may still deliver
 * one after unregistering. Every member is safe to call from any thread; [onChange] and [log] run under the lock.
 *
 * Reconnecting without a tap: Android skips the dialog for an open network only when the request names its exact SSID
 * and BSSID and the user approved that access point for this app before (AOSP WifiNetworkFactory,
 * `isAccessPointApprovedInInternalApprovalList`). The app can't read either without location access, so once
 * connected it asks the camera ([WifiPlatform.identify]) and remembers the answer ([known]). A network lost while an
 * approved pair is remembered is asked for again by that exact pair right away, and connect() uses the pair too.
 *
 * An exact connect() that ends without a network keeps a [KnownScope.confirmed] pair (the scope was just off) but lets
 * the next connect() use the dialog once, so a different scope can still be joined. An unconfirmed pair is forgotten
 * instead and not learned again until the app restarts, since its MAC may not be the BSSID; that keeps a wrong pair
 * from costing 35 s on every connect. A reconnect after Lost that ends changes nothing about the pair: Android also
 * ends it when the app is in the background (WifiNetworkFactory accepts specifier requests only from the foreground).
 */
internal class ScopeLink<N : Any>(
    private val platform: WifiPlatform<N>,
    private val sdkInt: Int,
    private val log: (message: String, error: Throwable) -> Unit = { _, _ -> },
    private val onChange: (LinkState<N>) -> Unit,
) {
    private val lock = Any()
    private var attempt: Attempt? = null

    /** The scope's access point once learned; read once at startup (a small preferences file). */
    private var known: KnownScope? = platform.loadKnownScope()

    /** A pair whose exact request failed before it ever connected; not learned again in this run. */
    private var rejected: ScopeAccessPoint? = null

    /** Set when an exact connect() for a confirmed pair found nothing: the next connect() uses the dialog once. */
    private var dialogNext = false

    /** Above zero while [publishAfter] runs: changes of [state] are held back and published once, at its end. */
    private var holdPublishing = 0
    private var publishPending = false

    var state: LinkState<N> = LinkState.Idle
        get() = synchronized(lock) { field }
        private set(value) {
            if (field != value) {
                field = value
                if (holdPublishing > 0) publishPending = true else onChange(value)
            }
        }

    /**
     * True while the network is Lost (or Wi-Fi is off meanwhile) and a request for it is registered and re-arming
     * itself, so nothing needs doing to get the scope back. False in every other case: Connected again, given up, not
     * asked for again (an unapproved pair, a missing permission), a request that failed to register, or released.
     *
     * It changes only together with a change of [state] that is published through `onChange`, never alone, because the
     * screen reads it when a state arrives and nothing tells it about a change in between. A later change that drops
     * or creates the request while the state stays the same must publish, or must carry the flag in the state.
     */
    val isReconnecting: Boolean
        get() = synchronized(lock) {
            attempt?.reconnecting == true && (state == LinkState.Lost || state == WIFI_OFF)
        }

    /**
     * An explicit retry, such as the user's tap on Try again while the lost network is being asked for: registers the
     * request afresh at once instead of waiting for the re-arm timer, with a full budget of [MAX_REARMS] re-arms, so
     * taps never use up the budget the timer needs to keep trying. The give-up clock starts over with it, as it does
     * when Wi-Fi comes back. A request that cannot be registered gives up with Unavailable(NotFound), as a failed
     * re-arm does. Does nothing unless [isReconnecting] and the state is Lost; the automatic connect() on a loss
     * stays a no-op.
     */
    fun retryNow(): Unit = synchronized(lock) {
        if (state != LinkState.Lost || !isReconnecting) return
        if (!reconnect()) state = LinkState.Unavailable(ScopeNetwork.Reason.NotFound)
    }

    /**
     * Runs [block] with the changes of [state] held back, then publishes the state it ends in (if it changed). A
     * reconnect is registered inside it: events that arrive during registration see the new state at once, and the
     * listener, which may react by calling connect(), only hears of it when the reconnect is live and finds it there.
     */
    private fun publishAfter(block: () -> Unit) {
        holdPublishing++
        try {
            block()
        } finally {
            holdPublishing--
            if (holdPublishing == 0 && publishPending) {
                publishPending = false
                onChange(state)
            }
        }
    }

    /** See [WifiConnector.missingPermissions]. */
    fun missingPermissions(): List<String> = synchronized(lock) {
        if (joinedScope() != null) emptyList() else missingSpecifierPermissions(sdkInt, platform::isGranted)
    }

    /**
     * See [WifiConnector.connect]. A no-op while Searching, Connected, or reconnecting after Lost (Lost, or
     * Unavailable(WifiOff) while that reconnect waits for Wi-Fi), so the live request is never doubled and a pending
     * reconnect is never cut short.
     */
    fun connect(): Unit = synchronized(lock) {
        if (state == LinkState.Searching || state is LinkState.Connected) return
        if (isReconnecting) return
        cancelAttempt()

        val joined = joinedScope()
        if (joined != null) {
            val (network, name) = joined
            val held = Attempt(joinedNetwork = network)
            start(held, LinkState.Connected(network, name), platform::holdWifi)
            if (attempt === held) held.identify(network)
            return
        }
        when {
            missingSpecifierPermissions(sdkInt, platform::isGranted).isNotEmpty() ->
                state = LinkState.Unavailable(ScopeNetwork.Reason.PermissionDenied)
            !platform.isWifiEnabled() -> state = LinkState.Unavailable(ScopeNetwork.Reason.WifiOff)
            else -> {
                val exact = known?.accessPoint?.takeUnless { dialogNext }
                dialogNext = false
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
     * is Searching, since the device is on the scope's network after all. On false the state is what holding left:
     * Idle or Unavailable(PermissionDenied).
     *
     * @param accessPoint the scope's access point when the probe reply named it; remembered for reconnecting.
     */
    fun adopt(network: N, accessPoint: ScopeAccessPoint?): Boolean = synchronized(lock) {
        if (state is LinkState.Connected) return true
        cancelAttempt()
        if (accessPoint != null) learn(accessPoint, approved = false)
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

    /** Remembers [accessPoint], keeping what is already known about it; a pair rejected in this run is skipped. */
    private fun learn(accessPoint: ScopeAccessPoint, approved: Boolean) {
        if (accessPoint == rejected) return
        val current = known
        val next = if (current?.accessPoint == accessPoint) {
            current.copy(approved = current.approved || approved)
        } else {
            KnownScope(accessPoint, approved, confirmed = false)
        }
        store(next)
    }

    private fun store(next: KnownScope?) {
        if (known == next) return
        known = next
        platform.saveKnownScope(next)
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
        live.timer?.cancel()
        live.registration?.cancel()
    }

    /**
     * After the live network was lost, asks for the remembered, approved access point again so Android reconnects on
     * its own when the scope is back. The state is Lost meanwhile, or Unavailable(WifiOff) while Wi-Fi is off; the
     * request is registered afresh when Wi-Fi comes back and every [REARM_EVERY] while Lost, [rearmsLeft] more times,
     * then gives up with Unavailable(NotFound). Skipped for an unapproved pair (its request would pop up a dialog on
     * its own) and without the permission; then connect() starts over. A request that fails is logged and leaves the
     * state Lost with no request, since this runs in a network callback where an exception would end the app; that is
     * what [isReconnecting] reports as false, so the screen asks for a tap instead of promising a retry. A re-arm that
     * fails gives up with Unavailable(NotFound). Returns whether the request is live.
     */
    private fun reconnect(rearmsLeft: Int = MAX_REARMS): Boolean {
        val scope = known?.takeIf { it.approved } ?: return false
        if (missingSpecifierPermissions(sdkInt, platform::isGranted).isNotEmpty()) return false
        cancelAttempt()
        val next =
            Attempt(joinedNetwork = null, exact = scope.accessPoint, reconnecting = true, rearmsLeft = rearmsLeft)
        attempt = next
        try {
            next.registration = platform.requestScope(next, scope.accessPoint, giveUpAfter = null)
        } catch (e: RuntimeException) {
            attempt = null
            log("Could not ask for the lost scope network again", e)
            return false
        }
        next.timer = platform.schedule(REARM_EVERY) { next.onRearmDue() }
        return true
    }

    /**
     * One registered request. [joinedNetwork] is set when holding a network the device had already joined; then only
     * that network counts, since the plain Wi-Fi request could later be met by another Wi-Fi network. [exact] is set
     * when the request asks for the remembered access point, and [reconnecting] when it does so after a loss.
     */
    private inner class Attempt(
        private val joinedNetwork: N?,
        private val exact: ScopeAccessPoint? = null,
        val reconnecting: Boolean = false,
        private val rearmsLeft: Int = 0,
    ) : LinkEvents<N> {
        var registration: Registration? = null
        var timer: Registration? = null

        override fun onAvailable(network: N) = whenLive {
            if (joinedNetwork != null && network != joinedNetwork) return@whenLive
            val current = state
            if (current is LinkState.Connected && current.network == network) return@whenLive
            state = LinkState.Connected(network, ssid = null)
            // The exact pair just connected: the user approved it (or already had), and its MAC is the BSSID.
            if (exact != null) store(KnownScope(exact, approved = true, confirmed = true))
            identify(network)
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
                // A reconnect that is not live leaves Lost for connect() to deal with, as an unapproved pair does.
                publishAfter {
                    state = LinkState.Lost
                    reconnect()
                }
            }
        }

        override fun onWifiDisabled() = whenLive {
            when {
                // Android may leave the request hanging with Wi-Fi off; end it so connect() can start over.
                state == LinkState.Searching -> {
                    cancelAttempt()
                    state = WIFI_OFF
                }
                // A pending reconnect keeps its place and starts afresh once Wi-Fi is back.
                reconnecting && state == LinkState.Lost -> state = WIFI_OFF
            }
        }

        override fun onWifiEnabled() = whenLive {
            // Android keeps the old request registered after Wi-Fi comes back but never acts on it again.
            // A live reconnect in WifiOff means Wi-Fi went off while it waited, whether the broadcast or the request's
            // onUnavailable said so first. The sticky report right after registering comes while Lost, and is ignored.
            if (reconnecting && state == WIFI_OFF) {
                // Cancelled first, so a reconnect skipped for a missing permission leaves connect() free to start over.
                cancelAttempt()
                publishAfter {
                    state = LinkState.Lost
                    reconnect()
                }
            }
        }

        /** [REARM_EVERY] passed while Lost: register afresh, or give up once [rearmsLeft] is used up. */
        fun onRearmDue() = whenLive {
            if (state != LinkState.Lost) return@whenLive
            cancelAttempt()
            // The budget is used up, or a fresh request could not be registered: give up, since nothing is waiting.
            if (rearmsLeft == 0 || !reconnect(rearmsLeft - 1)) {
                state = LinkState.Unavailable(ScopeNetwork.Reason.NotFound)
            }
        }

        override fun onUnavailable() = whenLive {
            // A reconnect waiting in WifiOff stays: Wi-Fi coming back registers it afresh anyway.
            if (exact != null) exactFailed(exact)
            if (state == LinkState.Searching || (reconnecting && state == LinkState.Lost)) {
                val reason = if (platform.isWifiEnabled()) ScopeNetwork.Reason.NotFound else ScopeNetwork.Reason.WifiOff
                state = LinkState.Unavailable(reason)
            }
        }

        /** Asks the camera on [network] for its access point; must be called with this the live attempt. */
        fun identify(network: N) = platform.identify(network) { identified(network, it) }

        /** An exact request for [pair] ended without a network: see the class KDoc for what is kept. */
        private fun exactFailed(pair: ScopeAccessPoint) {
            // A reconnect also ends when the app is in the background, which says nothing about the pair.
            if (reconnecting) return
            val scope = known ?: return
            if (scope.accessPoint != pair) return
            if (scope.confirmed) {
                dialogNext = true
            } else {
                rejected = pair
                store(null)
            }
        }

        /** The camera on [network] named its access point: remember it, and show its SSID while still connected. */
        private fun identified(network: N, accessPoint: ScopeAccessPoint) = whenLive {
            val current = state
            if (current is LinkState.Connected && current.network == network) {
                learn(accessPoint, approved = joinedNetwork == null)
                state = current.copy(ssid = accessPoint.ssid)
            }
        }

        private inline fun whenLive(block: () -> Unit) = synchronized(lock) {
            if (attempt === this) block()
        }
    }
}
