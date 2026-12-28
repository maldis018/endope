package dev.aldis.endope

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import dev.aldis.endope.settings.DataStoreSettingsStore
import dev.aldis.endope.settings.SettingsStore
import dev.aldis.endope.viewer.ScopeConnection
import dev.aldis.endope.viewer.ScopeSessionFactory
import dev.aldis.endope.viewer.SessionFactory
import dev.aldis.endope.viewer.UserLeft
import dev.aldis.endope.viewer.WifiScopeConnection
import dev.aldis.endope.wifi.WifiConnector

/**
 * The app's long-lived objects, built by hand: there are too few for a dependency injection framework. It lives as
 * long as the process, so the Wi-Fi connector outlives the activity (the view model decides when to release it).
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    /** The scope's Wi-Fi: finds the network or asks the system to join it. */
    val connection: ScopeConnection by lazy { WifiScopeConnection(WifiConnector(appContext)) }

    /** Makes the sessions that talk to the camera over that network. */
    val sessions: SessionFactory = ScopeSessionFactory()

    /** Whether the user left the viewer with Back and has not tapped Connect since; it must outlive the activity. */
    val userLeft = UserLeft()

    /** The viewer's stored settings. One instance: two DataStores on the same file fail. */
    val settings: SettingsStore by lazy { DataStoreSettingsStore(appContext) }

    /**
     * The network the phone is using right now, or null when it has none. Only debug builds use it, to reach a mock
     * camera on the current network instead of joining the scope's Wi-Fi.
     */
    fun activeNetwork(): Network? =
        appContext.getSystemService(ConnectivityManager::class.java).activeNetwork
}
