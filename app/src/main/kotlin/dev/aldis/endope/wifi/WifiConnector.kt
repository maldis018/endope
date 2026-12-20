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
    private val link = ScopeLink(platform, Build.VERSION.SDK_INT) { _state.value = it.toScopeNetwork() }

    /**
     * Runtime permissions still needed before [connect] can request a network; empty when none (already on a `Suear-`
     * network, or already granted). API 33 and up: NEARBY_WIFI_DEVICES. API 29 to 32: ACCESS_FINE_LOCATION, asked
     * together with ACCESS_COARSE_LOCATION on 31 and 32 as Android requires.
     */
    fun missingPermissions(): List<String> = link.missingPermissions()

    /**
     * Uses the current Wi-Fi network if its SSID starts with `Suear-`; otherwise requests one with
     * WifiNetworkSpecifier (SSID prefix `Suear-`, open network, no internet capability required). A no-op while
     * Searching or Connected. The SSID is only readable with location access, so on API 33 and up this always takes
     * the specifier path.
     *
     * Once the camera has named its access point on a connection (devinfo carries the SSID and BSSID), that pair is
     * remembered across restarts and asked for by exact SSID and BSSID instead, which Android connects to without a
     * dialog after the user approved it once. That request gives up after 20 s (Unavailable(NotFound)) and the pair
     * is forgotten, so the next connect() shows the dialog again. A Connected network that is lost is asked for again
     * the same way at once, so the state goes from Lost back to Connected on its own when the scope returns.
     */
    fun connect() = link.connect()

    /**
     * Sends a devinfo request to [address] (192.168.1.1, or the debug override) over the current Wi-Fi network, with
     * sockets bound to that network. If a reply with the right magic, seq and command arrives within [timeout], goes to
     * Connected(network, ssid) holding a no-internet request, as the already-joined path does, and returns true; the
     * SSID is the one the reply names, or null. Otherwise leaves the state as it was and returns false. Already
     * Connected: returns true without probing. Needs no runtime permission and never throws (apart from cancellation).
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
     * True when the app may not use [network] because a VPN holds its traffic: an always-on VPN without bypass makes
     * `Network.bindSocket` fail with EPERM, so no socket can reach the scope. Tries a throwaway socket, closed either
     * way. False also when binding fails for another reason.
     */
    fun vpnBlocks(network: Network): Boolean =
        bindingRefused(network::bindSocket, { (it as? ErrnoException)?.errno }, OsConstants.EPERM)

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
                    if (wifiState == WifiManager.WIFI_STATE_DISABLING || wifiState == WifiManager.WIFI_STATE_DISABLED) {
                        events.onWifiDisabled()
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

        override fun loadKnownScope(): ScopeAccessPoint? {
            val ssid = prefs.getString(KEY_SSID, null) ?: return null
            val bssid = prefs.getString(KEY_BSSID, null) ?: return null
            // A value MacAddress can't parse would make every exact request throw; treat it as nothing remembered.
            return if (isScopeSsid(ssid) && isMacAddress(bssid)) ScopeAccessPoint(ssid, bssid) else null
        }

        override fun saveKnownScope(accessPoint: ScopeAccessPoint?) {
            prefs.edit {
                if (accessPoint == null) {
                    remove(KEY_SSID).remove(KEY_BSSID)
                } else {
                    putString(KEY_SSID, accessPoint.ssid).putString(KEY_BSSID, accessPoint.bssid)
                }
            }
        }

        private fun wifiRequest() = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)

        private fun register(request: NetworkRequest, events: LinkEvents<Network>, giveUpAfter: Duration?): Registration {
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
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) capabilities.transportInfo as? WifiInfo else null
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
