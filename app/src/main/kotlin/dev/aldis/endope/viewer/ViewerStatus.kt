package dev.aldis.endope.viewer

import dev.aldis.endope.protocol.CameraAddress
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.wifi.BlockCause
import dev.aldis.endope.wifi.ScopeNetwork
import java.util.Locale

/**
 * What the Connect screen tells the user. [busy] means the user's own search is in flight, so the button is disabled
 * and a second search is not started. [Reconnecting] is not busy: the app's own request is running, and the button
 * (Try again) stays enabled to probe the current Wi-Fi and to ask again at once.
 */
enum class ConnectMessage(val busy: Boolean = false) {
    Idle,
    Searching(busy = true),
    NotFound,
    Declined,
    WifiOff,
    PermissionDenied,
    Lost,

    /** The lost network is being asked for again by the app itself, as when Wi-Fi came back; Try again probes the current Wi-Fi. */
    Reconnecting,
    VpnBlocking,

    /** The system refuses the app's traffic to the scope, and the app can't tell why. */
    Blocked,

    /** The user left the viewer, but the phone is still on the scope's Wi-Fi, which only Android's settings can leave. */
    StillOnScopeWifi,
}

/** Which screen to show for a network state. */
sealed interface ScreenChoice {
    data class Connect(val message: ConnectMessage) : ScreenChoice

    data object Viewer : ScreenChoice
}

/**
 * The viewer replaces the Connect screen once the scope's network is up; every other state shows a message.
 *
 * A system that refuses the app's traffic ([blocked], for the cause) keeps the Connect screen up even on a connected
 * network. While the viewer is up ([keepViewer]) a search or a lost network keeps it in front, since the app is reconnecting by itself.
 * A lost network the app is asking for again by itself, with no viewer to keep up (Wi-Fi was off and came back), says
 * it is reconnecting; [reconnectBlocked] means nothing is being retried, so it says the connection is lost. With nothing requested,
 * [stillOnScopeWifi] says the phone is on the scope's Wi-Fi after the user left the viewer.
 */
fun screenFor(
    network: ScopeNetwork,
    blocked: BlockCause? = null,
    keepViewer: Boolean = false,
    stillOnScopeWifi: Boolean = false,
    reconnectBlocked: Boolean,
): ScreenChoice =
    when (network) {
        is ScopeNetwork.Connected ->
            when (blocked) {
                null -> ScreenChoice.Viewer
                BlockCause.Vpn -> ScreenChoice.Connect(ConnectMessage.VpnBlocking)
                BlockCause.LocalNetworkPermission -> ScreenChoice.Connect(ConnectMessage.PermissionDenied)
                BlockCause.Unknown -> ScreenChoice.Connect(ConnectMessage.Blocked)
            }
        ScopeNetwork.Idle ->
            ScreenChoice.Connect(if (stillOnScopeWifi) ConnectMessage.StillOnScopeWifi else ConnectMessage.Idle)
        ScopeNetwork.Searching ->
            if (keepViewer) ScreenChoice.Viewer else ScreenChoice.Connect(ConnectMessage.Searching)
        ScopeNetwork.Lost -> when {
            keepViewer -> ScreenChoice.Viewer
            // Nothing is asking for the network again (a permission is missing, the pair is not approved, the request
            // could not be registered) or the user left the viewer: the user has to act.
            reconnectBlocked -> ScreenChoice.Connect(ConnectMessage.Lost)
            else -> ScreenChoice.Connect(ConnectMessage.Reconnecting)
        }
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
enum class ReadoutLabel { Connecting, Live, Reconnecting, ConnectionLost, Stopped, Failed, CannotDecode }

/**
 * The state word for the readout. Without a network the viewer is waiting for it to come back. Frames that arrive but
 * never decode would otherwise read as a healthy stream over a black screen, so they get their own word.
 *
 * A streaming session whose picture went [frameStale] reads as reconnecting, as the session will moments later.
 *
 * Once the view model says the connection is [connectionLost] (the link has been won back for too long), the words for
 * connecting and reconnecting become [ReadoutLabel.ConnectionLost]; a failure keeps its own word, which has the reason.
 */
fun readoutLabel(
    network: ScopeNetwork,
    session: SessionState,
    hasPicture: Boolean,
    decodeFailures: Long,
    connectionLost: Boolean = false,
    frameStale: Boolean = false,
): ReadoutLabel = readoutLabelBeforeLoss(network, session, hasPicture, decodeFailures, frameStale).let { label ->
    val winningBack = label == ReadoutLabel.Connecting || label == ReadoutLabel.Reconnecting
    if (connectionLost && winningBack) ReadoutLabel.ConnectionLost else label
}

private fun readoutLabelBeforeLoss(
    network: ScopeNetwork,
    session: SessionState,
    hasPicture: Boolean,
    decodeFailures: Long,
    frameStale: Boolean,
): ReadoutLabel = when {
    network !is ScopeNetwork.Connected -> ReadoutLabel.Reconnecting
    session == SessionState.Streaming && !hasPicture && decodeFailures > 0 -> ReadoutLabel.CannotDecode
    session == SessionState.Streaming && frameStale -> ReadoutLabel.Reconnecting
    else -> when (session) {
        SessionState.Idle -> ReadoutLabel.Stopped
        SessionState.Connecting -> ReadoutLabel.Connecting
        SessionState.Streaming -> ReadoutLabel.Live
        SessionState.Reconnecting -> ReadoutLabel.Reconnecting
        is SessionState.Failed -> ReadoutLabel.Failed
    }
}

/**
 * Whether a failed session was refused by the system (EPERM), when binding its sockets to the Wi-Fi network or when
 * sending. A VPN without split tunneling for this app does that, and so does a missing local network permission; the
 * text doesn't say which ([ScopeConnection.blockCause] does). Retrying never helps, so this is told apart from other
 * failures.
 * The reason text is the session's `network unavailable: <message>`.
 */
fun isBlockedFailure(reason: String): Boolean = "EPERM" in reason || "Operation not permitted" in reason

/** The frame rate for the readout, one decimal. Anything that is not a finite number, or is below zero, reads as zero. */
fun formatFps(framesPerSecond: Double): String {
    val fps = if (framesPerSecond.isFinite()) maxOf(framesPerSecond, 0.0) else 0.0
    return String.format(Locale.ROOT, "%.1f", fps)
}

/** The camera to talk to: the real scope, unless a debug build was given another host for the mock camera. */
fun cameraAddressFor(hostOverride: String?): CameraAddress {
    val host = hostOverride?.trim()
    return if (host.isNullOrEmpty()) CameraAddress() else CameraAddress(host = host)
}
