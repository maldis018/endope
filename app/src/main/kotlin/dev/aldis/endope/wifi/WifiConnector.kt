package dev.aldis.endope.wifi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.MacAddress
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PatternMatcher
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import dev.aldis.endope.protocol.CameraAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TAG = "WifiConnector"
private const val PREFS = "wifi_connector"
private const val KEY_SSID = "scope_ssid"
private const val KEY_BSSID = "scope_bssid"
private const val KEY_APPROVED = "scope_approved"
private const val KEY_CONFIRMED = "scope_confirmed"

/** How long the camera gets to name its access point after connecting; the session's own devinfo runs alongside. */
private val IDENTIFY_TIMEOUT = 1.seconds

/**
 * Finds or joins the scope's open Wi-Fi network and holds it while in use, with mobile data left on for everything
 * else. Traffic reaches the scope only through sockets from [scopeSocketFactory] on the [ScopeNetwork.Connected]
 * network; the process default network is never changed.
 *
 * Callbacks run on the main thread. All members are safe to call from any thread.
 */
class WifiConnector(context: Context) {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<ScopeNetwork>(ScopeNetwork.Idle)
    val state: StateFlow<ScopeNetwork> = _state.asStateFlow()

    private val platform = AndroidWifiPlatform()
    private val link = ScopeLink(platform, Build.VERSION.SDK_INT, { message, e -> Log.w(TAG, message, e) }) {
        _state.value = it.toScopeNetwork()
    }

    /**
     * Runtime permissions still needed before [connect] can use the scope; empty when none. To request its network
     * (not needed when already on a `Suear-` network), API 33 and up: NEARBY_WIFI_DEVICES. API 29 to 32:
     * ACCESS_FINE_LOCATION, asked together with ACCESS_COARSE_LOCATION on 31 and 32 as Android requires. To talk to
     * the scope on any network, API 37 and up: ACCESS_LOCAL_NETWORK, which Android grants without another prompt when
     * nearby devices is already allowed.
     */
    fun missingPermissions(): List<String> = link.missingPermissions()

    /**
     * Uses the current Wi-Fi network if its SSID starts with `Suear-`; otherwise requests one with
     * WifiNetworkSpecifier (SSID prefix `Suear-`, open network, no internet capability required). A no-op while
     * Searching, Connected, or reconnecting after Lost (see below; that includes Unavailable(WifiOff) while the
     * reconnect waits for Wi-Fi), so calling it on every start is safe. The SSID is
     * only readable with location access, so on API 33 and up this always takes the specifier path.
     *
     * Once the camera has named its access point on a connection (devinfo carries the SSID and BSSID), that pair is
     * remembered across restarts and asked for by exact SSID and BSSID instead. Android connects to it without a
     * dialog when the user approved that access point for this app before; a pair learned from a network joined in
     * Settings shows a one-network dialog the first time. That request gives up after 20 s (Unavailable(NotFound)):
     * a pair that has connected this way before is kept and the next connect() uses the dialog once; one that never
     * has is forgotten. When a Connected network is lost and its pair was approved, it is asked for again the same way
     * at once, so the state goes from Lost back to Connected on its own when the scope returns. While that reconnect
     * waits, Wi-Fi turned off shows Unavailable(WifiOff) and Wi-Fi turned back on returns to Lost with a fresh request
     * (Android stops acting on the old one). The request is also registered afresh every 30 s while Lost; after about
     * ten and a half minutes of continuous Lost (a window that starts over when Wi-Fi comes back) the reconnect gives
     * up with Unavailable(NotFound).
     * Android only accepts that request while the app is in the foreground; in the background it ends with
     * Unavailable(NotFound) and the next connect() starts over.
     */
    fun connect() = link.connect()

    /**
     * Sends a devinfo request to [address] (192.168.1.1, or the debug override) over the current Wi-Fi network, with
     * sockets bound to that network. If a reply with the right magic, seq and command arrives within [timeout], goes to
     * Connected(network, ssid) holding a no-internet request, as the already-joined path does, and returns true; the
     * SSID is the one the reply names, or null. Without such a reply it leaves the state as it was and returns false.
     * If the camera answers but holding its network fails, it returns false with the state Idle or
     * Unavailable(PermissionDenied), since any earlier request was already replaced. Already Connected: returns true
     * without probing. Needs no runtime permission below API 37; from there it returns false without
     * ACCESS_LOCAL_NETWORK, since the scope can't be reached. Never throws (apart from cancellation).
     *
     * A home router at 192.168.1.1 does not count: only the camera answers this protocol.
     */
    suspend fun useCurrentWifiIfScope(
        address: CameraAddress = CameraAddress(),
        timeout: Duration = 300.milliseconds,
    ): Boolean {
        if (state.value is ScopeNetwork.Connected) return true
        val network = platform.currentWifi()?.network ?: return false
        val reply = devinfoProbe(network.scopeSocketFactory(), address, timeout) ?: return false
        return try {
            link.adopt(network, accessPointOf(reply))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not hold the scope's network after it answered", e)
            false
        }
    }

    /**
     * True when the current Wi-Fi network answers [address] as the scope does, within [timeout]; false otherwise. Only
     * asks: the state does not change and nothing is held, unlike [useCurrentWifiIfScope]. For telling the user the
     * phone is still on the scope's Wi-Fi after they left the viewer. Permissions as for [useCurrentWifiIfScope].
     * Never throws (apart from cancellation).
     */
    suspend fun currentWifiIsScope(
        address: CameraAddress = CameraAddress(),
        timeout: Duration = 300.milliseconds,
    ): Boolean {
        val network = platform.currentWifi()?.network ?: return false
        return devinfoProbe(network.scopeSocketFactory(), address, timeout) != null
    }

    /**
     * Why the app may not use [network], or null when a socket can be bound to it. A VPN without bypass makes
     * `Network.bindSocket` fail with EPERM, so no socket can reach the scope. Tries a throwaway socket, closed either
     * way. Null also when binding fails for another reason, and when only sending is refused; a session finds that out,
     * and [blockCause] then names the cause.
     *
     * @throws java.net.SocketException when the throwaway socket can't be created at all (for example, the process is
     *   out of file descriptors).
     */
    fun blockedBy(network: Network): BlockCause? =
        if (bindingRefused(network::bindSocket, { (it as? ErrnoException)?.errno }, OsConstants.EPERM)) {
            blockCause()
        } else {
            null
        }

    /** The cause of a refusal (EPERM) seen just now, from the app's permissions and whether it is behind a VPN. */
    fun blockCause(): BlockCause =
        blockCause(localNetworkDenied(Build.VERSION.SDK_INT, platform::isGranted), vpnActive = isBehindVpn())

    /** True when a VPN carries this app's traffic: its network is then the app's active one. One that excludes the app isn't. */
    private fun isBehindVpn(): Boolean = connectivity.activeNetwork
        ?.let(connectivity::getNetworkCapabilities)
        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    /** True while the lost network is being asked for again (see [ScopeNetwork.Lost]); see [ScopeLink.isReconnecting]. */
    val isReconnecting: Boolean get() = link.isReconnecting

    /** Registers the request for the lost network again at once; see [ScopeLink.retryNow]. */
    fun retryReconnect() = link.retryNow()

    /** Unregisters callbacks and releases any requested network; state goes to Idle. Safe to call twice. */
    fun release() = link.release()

    private inner class AndroidWifiPlatform : WifiPlatform<Network> {
        // Both replacements (a NetworkCallback with FLAG_INCLUDE_LOCATION_INFO) are asynchronous and need the same
        // location permission to see the SSID, so they would show nothing more; missingPermissions() must answer now.
        @Suppress("DEPRECATION")
        override fun currentWifi(): CurrentWifi<Network>? {
            val network = connectivity.allNetworks.firstOrNull {
                connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: return null
            return CurrentWifi(network, wifi.connectionInfo?.ssid)
        }

        override fun isWifiEnabled(): Boolean = wifi.isWifiEnabled

        override fun isGranted(permission: String): Boolean =
            ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

        override fun requestScope(
            events: LinkEvents<Network>,
            exact: ScopeAccessPoint?,
            giveUpAfter: Duration?,
        ): Registration {
            val builder = WifiNetworkSpecifier.Builder()
            if (exact != null) {
                // Exact SSID and BSSID: the only form Android connects to without a dialog once approved.
                builder.setSsid(exact.ssid).setBssid(MacAddress.fromString(exact.bssid))
            } else {
                builder.setSsidPattern(PatternMatcher(SCOPE_SSID_PREFIX, PatternMatcher.PATTERN_PREFIX))
            }
            val request = register(wifiRequest().setNetworkSpecifier(builder.build()).build(), events, giveUpAfter)
            val watcher = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val wifiState = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                    when (wifiState) {
                        WifiManager.WIFI_STATE_DISABLING, WifiManager.WIFI_STATE_DISABLED -> events.onWifiDisabled()
                        WifiManager.WIFI_STATE_ENABLED -> events.onWifiEnabled()
                    }
                }
            }
            // A sticky broadcast: the current state arrives at once, so Wi-Fi turned off just before this is seen too.
            try {
                ContextCompat.registerReceiver(
                    appContext,
                    watcher,
                    IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION),
                    null,
                    mainHandler,
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            } catch (e: RuntimeException) {
                request.cancel()
                throw e
            }
            return Registration {
                appContext.unregisterReceiver(watcher)
                request.cancel()
            }
        }

        override fun holdWifi(events: LinkEvents<Network>): Registration = register(wifiRequest().build(), events, null)

        override fun identify(network: Network, onIdentified: (ScopeAccessPoint) -> Unit) {
            background.launch {
                val reply = devinfoProbe(network.scopeSocketFactory(), CameraAddress(), IDENTIFY_TIMEOUT)
                reply?.let(::accessPointOf)?.let(onIdentified)
            }
        }

        override fun schedule(delay: Duration, action: () -> Unit): Registration {
            val task = Runnable(action)
            mainHandler.postDelayed(task, delay.inWholeMilliseconds)
            return Registration { mainHandler.removeCallbacks(task) }
        }

        override fun loadKnownScope(): KnownScope? {
            val ssid = prefs.getString(KEY_SSID, null) ?: return null
            val bssid = prefs.getString(KEY_BSSID, null) ?: return null
            // A value MacAddress can't parse would make every exact request throw; treat it as nothing remembered.
            if (!isScopeSsid(ssid) || !isMacAddress(bssid)) return null
            return KnownScope(
                ScopeAccessPoint(ssid, bssid),
                approved = prefs.getBoolean(KEY_APPROVED, false),
                confirmed = prefs.getBoolean(KEY_CONFIRMED, false),
            )
        }

        override fun saveKnownScope(scope: KnownScope?) {
            prefs.edit {
                if (scope == null) {
                    remove(KEY_SSID).remove(KEY_BSSID).remove(KEY_APPROVED).remove(KEY_CONFIRMED)
                } else {
                    putString(KEY_SSID, scope.accessPoint.ssid)
                    putString(KEY_BSSID, scope.accessPoint.bssid)
                    putBoolean(KEY_APPROVED, scope.approved)
                    putBoolean(KEY_CONFIRMED, scope.confirmed)
                }
            }
        }

        private fun wifiRequest() = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)

        private fun register(
            request: NetworkRequest,
            events: LinkEvents<Network>,
            giveUpAfter: Duration?,
        ): Registration {
            val callback = Callback.create(events)
            if (giveUpAfter == null) {
                connectivity.requestNetwork(request, callback, mainHandler)
            } else {
                connectivity.requestNetwork(request, callback, mainHandler, giveUpAfter.inWholeMilliseconds.toInt())
            }
            return Registration { connectivity.unregisterNetworkCallback(callback) }
        }
    }

    /** Passes callbacks on to [events]. */
    private class Callback : ConnectivityManager.NetworkCallback {
        private val events: LinkEvents<Network>

        constructor(events: LinkEvents<Network>) : super() {
            this.events = events
        }

        /** Asks for location info, so the SSID shows in capability updates when the app may read it. */
        @RequiresApi(Build.VERSION_CODES.S)
        constructor(events: LinkEvents<Network>, flags: Int) : super(flags) {
            this.events = events
        }

        override fun onAvailable(network: Network) = events.onAvailable(network)

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            // WifiInfo is a TransportInfo from API 31; before that the cast gives null and the SSID stays unknown.
            val info =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) capabilities.transportInfo as? WifiInfo else null
            events.onSsid(network, info?.ssid)
        }

        override fun onLost(network: Network) = events.onLost(network)

        override fun onUnavailable() = events.onUnavailable()

        companion object {
            fun create(events: LinkEvents<Network>): Callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Callback(events, FLAG_INCLUDE_LOCATION_INFO)
            } else {
                Callback(events)
            }
        }
    }
}
