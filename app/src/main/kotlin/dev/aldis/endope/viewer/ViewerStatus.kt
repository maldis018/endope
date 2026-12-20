package dev.aldis.endope.viewer

import dev.aldis.endope.protocol.CameraAddress
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.wifi.ScopeNetwork
import java.util.Locale

/** What the Connect screen tells the user. [busy] means a request is in flight, so the button must not start another. */
enum class ConnectMessage(val busy: Boolean = false) {
    Idle,
    Searching(busy = true),
    NotFound,
    Declined,
    WifiOff,
    PermissionDenied,
    Lost,
}

/** Which screen to show for a network state. */
sealed interface ScreenChoice {
    data class Connect(val message: ConnectMessage) : ScreenChoice

    data object Viewer : ScreenChoice
}

/** The viewer replaces the Connect screen once the scope's network is up; every other state shows a message. */
fun screenFor(network: ScopeNetwork): ScreenChoice = when (network) {
    is ScopeNetwork.Connected -> ScreenChoice.Viewer
    ScopeNetwork.Idle -> ScreenChoice.Connect(ConnectMessage.Idle)
    ScopeNetwork.Searching -> ScreenChoice.Connect(ConnectMessage.Searching)
    ScopeNetwork.Lost -> ScreenChoice.Connect(ConnectMessage.Lost)
    is ScopeNetwork.Unavailable -> ScreenChoice.Connect(
        when (network.reason) {
            ScopeNetwork.Reason.PermissionDenied -> ConnectMessage.PermissionDenied
            ScopeNetwork.Reason.NotFound -> ConnectMessage.NotFound
            ScopeNetwork.Reason.Declined -> ConnectMessage.Declined
            ScopeNetwork.Reason.WifiOff -> ConnectMessage.WifiOff
        },
    )
}

/** The short state word in the viewer's readout. */
enum class ReadoutLabel { Connecting, Live, Reconnecting, Stopped, Failed }

fun readoutLabel(session: SessionState): ReadoutLabel = when (session) {
    SessionState.Idle -> ReadoutLabel.Stopped
    SessionState.Connecting -> ReadoutLabel.Connecting
    SessionState.Streaming -> ReadoutLabel.Live
    SessionState.Reconnecting -> ReadoutLabel.Reconnecting
    is SessionState.Failed -> ReadoutLabel.Failed
}

/** The frame rate for the readout, one decimal. Anything that is not a positive number reads as zero. */
fun formatFps(framesPerSecond: Double): String =
    if (framesPerSecond.isFinite() && framesPerSecond > 0) {
        String.format(Locale.ROOT, "%.1f", framesPerSecond)
    } else {
        "0.0"
    }

/** The camera to talk to: the real scope, unless a debug build was given another host for the mock camera. */
fun cameraAddressFor(hostOverride: String?): CameraAddress {
    val host = hostOverride?.trim()
    return if (host.isNullOrEmpty()) CameraAddress() else CameraAddress(host = host)
}
