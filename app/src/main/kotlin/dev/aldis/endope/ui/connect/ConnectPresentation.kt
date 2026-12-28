package dev.aldis.endope.ui.connect

import androidx.annotation.StringRes
import dev.aldis.endope.R
import dev.aldis.endope.viewer.ConnectMessage

// What the Connect screen offers in each state. Compose draws it; the choices live here so they run in JVM tests.

/** The one filled button on the Connect screen. */
enum class ConnectAction {
    /** Start the first connection, or the one after a loss. */
    Connect,

    /** Run the same connection again after it failed or was refused. */
    TryAgain,
}

/**
 * A quiet link beside the main button that opens the system page where the user can fix the cause. It never replaces the
 * main button, because the user must be able to try again without leaving the app.
 */
enum class ConnectHelper { WifiSettings, AppSettings, VpnSettings }

/**
 * What the Connect screen shows for a state.
 *
 * @property headline the short title for the state
 * @property detail the one line of advice under it
 * @property action the main button
 * @property actionEnabled false only while a search the user started is in flight, so a second one is not started;
 *   Reconnecting keeps Try again enabled, which probes the current Wi-Fi and asks for the lost network again at once
 * @property helper the optional link to a system settings page, or null when nothing outside the app can help
 */
data class ConnectPresentation(
    @param:StringRes val headline: Int,
    @param:StringRes val detail: Int,
    val action: ConnectAction,
    val actionEnabled: Boolean,
    val helper: ConnectHelper?,
)

/**
 * The headline, advice, button and helper for a [message]. A state that follows a failure or a refusal says "Try again"; the first
 * visit and a search in flight say "Connect". A lost connection counts as a failure, so it says "Try again" too.
 * Only the states whose cause or cure lives in a system page get a helper: Wi-Fi off, a denied permission, a VPN, and
 * still being on the scope's Wi-Fi (Android only lets the user leave a network joined in its settings).
 */
fun connectPresentation(message: ConnectMessage): ConnectPresentation = ConnectPresentation(
    headline = when (message) {
        ConnectMessage.Idle -> R.string.connect_status_idle
        ConnectMessage.Searching -> R.string.connect_status_searching
        ConnectMessage.NotFound -> R.string.connect_status_not_found
        ConnectMessage.Declined -> R.string.connect_status_declined
        ConnectMessage.WifiOff -> R.string.connect_status_wifi_off
        ConnectMessage.PermissionDenied -> R.string.connect_status_permission_denied
        ConnectMessage.Lost -> R.string.connect_status_lost
        ConnectMessage.Reconnecting -> R.string.connect_status_reconnecting
        ConnectMessage.VpnBlocking -> R.string.connect_status_vpn
        ConnectMessage.Blocked -> R.string.connect_status_blocked
        ConnectMessage.StillOnScopeWifi -> R.string.connect_status_on_scope_wifi
    },
    detail = when (message) {
        ConnectMessage.Idle -> R.string.connect_detail_idle
        ConnectMessage.Searching -> R.string.connect_detail_searching
        ConnectMessage.NotFound -> R.string.connect_detail_not_found
        ConnectMessage.Declined -> R.string.connect_detail_declined
        ConnectMessage.WifiOff -> R.string.connect_detail_wifi_off
        ConnectMessage.PermissionDenied -> R.string.connect_detail_permission_denied
        ConnectMessage.Lost -> R.string.connect_detail_lost
        ConnectMessage.Reconnecting -> R.string.connect_detail_reconnecting
        ConnectMessage.VpnBlocking -> R.string.connect_detail_vpn
        ConnectMessage.Blocked -> R.string.connect_detail_blocked
        ConnectMessage.StillOnScopeWifi -> R.string.connect_detail_on_scope_wifi
    },
    action = when (message) {
        ConnectMessage.Idle,
        ConnectMessage.Searching,
        ConnectMessage.StillOnScopeWifi,
        -> ConnectAction.Connect
        ConnectMessage.NotFound,
        ConnectMessage.Declined,
        ConnectMessage.WifiOff,
        ConnectMessage.PermissionDenied,
        ConnectMessage.Lost,
        ConnectMessage.Reconnecting,
        ConnectMessage.VpnBlocking,
        ConnectMessage.Blocked,
        -> ConnectAction.TryAgain
    },
    actionEnabled = !message.busy,
    helper = when (message) {
        ConnectMessage.WifiOff, ConnectMessage.StillOnScopeWifi -> ConnectHelper.WifiSettings
        ConnectMessage.PermissionDenied -> ConnectHelper.AppSettings
        ConnectMessage.VpnBlocking -> ConnectHelper.VpnSettings
        ConnectMessage.Idle,
        ConnectMessage.Searching,
        ConnectMessage.NotFound,
        ConnectMessage.Declined,
        ConnectMessage.Lost,
        ConnectMessage.Reconnecting,
        ConnectMessage.Blocked,
        -> null
    },
)
