package dev.aldis.endope.viewer

import android.net.Network
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.aldis.endope.AppContainer
import dev.aldis.endope.EndopeApplication
import dev.aldis.endope.protocol.ScopeSession
import dev.aldis.endope.protocol.SessionConfig
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.wifi.ScopeNetwork
import dev.aldis.endope.wifi.scopeSocketFactory
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How long the scope's Wi-Fi is kept after the app leaves the screen, so switching apps does not re-ask the user. */
private val NETWORK_HOLD_AFTER_STOP = 60.seconds

/**
 * Everything the screens draw.
 *
 * @property network where the Wi-Fi request stands; the Connect screen shows it until it is Connected.
 * @property session where the scope session stands (Idle while there is no network or the app is stopped).
 * @property frame the newest decoded picture, or null before the first one of this run.
 * @property framesPerSecond complete frames per second the session received over the last two seconds.
 * @property decodeFailures frames that arrived but did not decode and were skipped.
 */
data class ViewerUiState(
    val network: ScopeNetwork,
    val session: SessionState,
    val frame: ImageBitmap?,
    val framesPerSecond: Double,
    val decodeFailures: Long = 0,
)

/**
 * Owns the scope session for the viewer. It survives configuration changes, so rotating the phone keeps the session
 * running; the activity only calls [onStop] when it really leaves the screen.
 *
 * The session runs while the app is in the foreground and the scope's network is up: [onStart] and [onStop] flip the
 * foreground flag and the session follows, stopping with its sockets closed before the next one starts.
 */
class ViewerViewModel(private val container: AppContainer) : ViewModel() {
    private val connector = container.wifiConnector
    private val decoder = FrameDecoder()

    private val foreground = MutableStateFlow(false)
    private val sessionState = MutableStateFlow<SessionState>(SessionState.Idle)
    private val frame = MutableStateFlow<ImageBitmap?>(null)
    private val framesPerSecond = MutableStateFlow(0.0)

    /** The network of the mock camera in debug builds; null in the normal case, where the connector's state counts. */
    private val mockNetwork = MutableStateFlow<ScopeNetwork?>(null)
    private val network: StateFlow<ScopeNetwork> = combine(connector.state, mockNetwork) { real, mock ->
        mock ?: real
    }.stateIn(viewModelScope, SharingStarted.Eagerly, connector.state.value)

    private var releaseJob: Job? = null

    /** Debug builds set this from the launch intent; see [cameraAddressFor]. Null means the real scope. */
    var cameraHostOverride: String? = null

    val uiState: StateFlow<ViewerUiState> = combine(
        network,
        sessionState,
        frame,
        framesPerSecond,
        decoder.failures,
    ) { network, session, frame, fps, failures ->
        ViewerUiState(network, session, frame, fps, failures)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        ViewerUiState(connector.state.value, SessionState.Idle, null, 0.0),
    )

    init {
        viewModelScope.launch {
            combine(network, foreground) { network, foreground -> network.takeIf { foreground } }
                .collectLatest { network ->
                    if (network is ScopeNetwork.Connected) runSession(network.network)
                }
        }
    }

    /** Runtime permissions the Connect button must ask for first; empty when none (or with the mock camera). */
    fun missingPermissions(): List<String> =
        if (cameraHostOverride == null) connector.missingPermissions() else emptyList()

    /** The Connect button: asks the connector for the scope's network; the session starts once it is up. */
    fun connect() {
        if (cameraHostOverride == null) {
            connector.connect()
            return
        }
        // Mock camera: use whatever network the phone is on, with no Suear- Wi-Fi to join.
        val active = container.activeNetwork()
        mockNetwork.value = if (active != null) {
            ScopeNetwork.Connected(active, ssid = null)
        } else {
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff)
        }
    }

    /** The app is on screen: run the session on the scope's network if there is one. */
    fun onStart() {
        releaseJob?.cancel()
        releaseJob = null
        foreground.value = true
    }

    /**
     * The app left the screen: stop the session, which closes its sockets. The scope's network is kept for a minute
     * (the user is probably switching apps or the screen timed out, and asking again shows the system dialog again),
     * then released, so the phone is not held on an access point with no internet. To change this, edit
     * [NETWORK_HOLD_AFTER_STOP], or release at once by calling [releaseNetwork] here.
     */
    fun onStop() {
        foreground.value = false
        releaseJob?.cancel()
        releaseJob = viewModelScope.launch {
            delay(NETWORK_HOLD_AFTER_STOP)
            releaseNetwork()
        }
    }

    private fun releaseNetwork() {
        mockNetwork.value = null
        connector.release()
    }

    override fun onCleared() {
        releaseNetwork()
    }

    /** Runs one session on [network] until this coroutine is cancelled, then stops it and waits for its sockets. */
    private suspend fun runSession(network: Network) {
        coroutineScope {
            val session = ScopeSession(
                SessionConfig(address = cameraAddressFor(cameraHostOverride)),
                network.scopeSocketFactory(),
                this,
            )
            frame.value = null
            try {
                session.start()
                launch { session.state.collect { sessionState.value = it } }
                launch { session.stats.collect { framesPerSecond.value = it.framesPerSecond } }
                launch {
                    // The session's frames drop the oldest when this is slow, so a slow decode skips pictures.
                    session.frames.collect { received ->
                        decoder.decode(received)?.let { frame.value = it.asImageBitmap() }
                    }
                }
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    session.stop()
                    sessionState.value = SessionState.Idle
                    framesPerSecond.value = 0.0
                }
            }
        }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                ViewerViewModel((this[APPLICATION_KEY] as EndopeApplication).container)
            }
        }
    }
}
