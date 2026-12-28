package dev.aldis.endope.viewer

import android.net.Network
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.aldis.endope.protocol.Battery
import dev.aldis.endope.protocol.CameraAddress
import dev.aldis.endope.protocol.Frame
import dev.aldis.endope.protocol.ScopeSession
import dev.aldis.endope.protocol.SessionConfig
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.protocol.SessionStats
import dev.aldis.endope.wifi.BlockCause
import dev.aldis.endope.wifi.ScopeNetwork
import dev.aldis.endope.wifi.WifiConnector
import dev.aldis.endope.wifi.scopeSocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether the user left the viewer with Back and has not tapped Connect since. It is held by the app container, not by
 * the view model, so it lasts as long as the process: on Android 10 and 11 Back on the Connect screen finishes the
 * activity and clears its view model while the process lives on, and the choice must still stand when the app opens
 * again.
 */
class UserLeft {
    @Volatile
    var value: Boolean = false
}

// The view model talks to the framework only through these small interfaces, so its lifecycle and retry rules run
// in JVM tests with fakes. The classes after them are the thin production implementations.

/** The scope's Wi-Fi, as [dev.aldis.endope.wifi.WifiConnector] offers it. */
interface ScopeConnection {
    val state: StateFlow<ScopeNetwork>

    fun missingPermissions(): List<String>

    /** True while the lost network is being asked for again by the connector itself, with nothing for the user to do. */
    val isReconnecting: Boolean

    /** Registers the lost network's request again now, for a tap on Try again; does nothing unless [isReconnecting]. */
    fun retryReconnect()

    fun connect()

    fun release()

    /** Joins the phone's current Wi-Fi when the scope answers on it, with no prompt. See [WifiConnector]. */
    suspend fun useCurrentWifiIfScope(address: CameraAddress): Boolean

    /** True when the current Wi-Fi answers as the scope, without joining it or changing [state]. */
    suspend fun isCurrentWifiScope(address: CameraAddress): Boolean

    /** Why the system stops sockets from being bound to [network], or null when it doesn't. */
    fun blockedBy(network: Network): BlockCause?

    /** The cause of a refusal the session just ran into ([isBlockedFailure]). */
    fun blockCause(): BlockCause
}

/** One [ScopeSession] as the view model uses it. */
interface ViewerSession {
    val state: StateFlow<SessionState>
    val stats: StateFlow<SessionStats>
    val frames: Flow<Frame>

    /** The last battery status of this session, or null before the first. */
    val battery: StateFlow<Battery?>

    fun start()

    suspend fun stop()

    /** Turns the scope's LED on or off. False when the scope did not acknowledge or the session is not running. */
    suspend fun setLed(on: Boolean): Boolean
}

/** Makes sessions for a network; [scope] is the scope the session's coroutines run in. */
fun interface SessionFactory {
    fun create(network: Network, address: CameraAddress, scope: CoroutineScope): ViewerSession
}

/** Turns received frames into pictures to draw. */
interface PictureSource {
    /** How many frames did not decode and were skipped. */
    val failures: StateFlow<Long>

    suspend fun decode(frame: Frame): ImageBitmap?
}

class WifiScopeConnection(private val connector: WifiConnector) : ScopeConnection {
    override val state get() = connector.state

    override fun missingPermissions() = connector.missingPermissions()

    override val isReconnecting get() = connector.isReconnecting

    override fun retryReconnect() = connector.retryReconnect()

    override fun connect() = connector.connect()

    override fun release() = connector.release()

    override suspend fun useCurrentWifiIfScope(address: CameraAddress) = connector.useCurrentWifiIfScope(address)

    override suspend fun isCurrentWifiScope(address: CameraAddress) = connector.currentWifiIsScope(address)

    override fun blockedBy(network: Network) = connector.blockedBy(network)

    override fun blockCause() = connector.blockCause()
}

class ScopeViewerSession(private val session: ScopeSession) : ViewerSession {
    override val state get() = session.state
    override val stats get() = session.stats
    override val frames get() = session.frames
    override val battery get() = session.battery

    override fun start() = session.start()

    override suspend fun stop() = session.stop()

    override suspend fun setLed(on: Boolean) = session.setLed(on)
}

/**
 * Sessions on the real network: sockets bound to the Wi-Fi network, default timings. The session does not turn the LED
 * on at connect: the view model sends the LED setting whenever the session streams, so a scope set to dark stays dark.
 */
class ScopeSessionFactory : SessionFactory {
    override fun create(network: Network, address: CameraAddress, scope: CoroutineScope): ViewerSession =
        ScopeViewerSession(
            ScopeSession(SessionConfig(address = address, ledOnConnect = false), network.scopeSocketFactory(), scope),
        )
}

class BitmapPictureSource(private val decoder: FrameDecoder = FrameDecoder()) : PictureSource {
    override val failures get() = decoder.failures

    override suspend fun decode(frame: Frame): ImageBitmap? = decoder.decode(frame)?.asImageBitmap()
}
