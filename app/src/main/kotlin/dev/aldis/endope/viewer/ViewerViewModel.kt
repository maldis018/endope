package dev.aldis.endope.viewer

import android.net.Network
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.aldis.endope.EndopeApplication
import dev.aldis.endope.protocol.Accel
import dev.aldis.endope.protocol.Battery
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.settings.SettingsStore
import dev.aldis.endope.settings.ViewerSettings
import dev.aldis.endope.viewer.chrome.ConnectionQuality
import dev.aldis.endope.viewer.chrome.connectionQuality
import dev.aldis.endope.viewer.chrome.lowBatteryStep
import dev.aldis.endope.wifi.BlockCause
import dev.aldis.endope.wifi.ScopeNetwork
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How long the scope's Wi-Fi is kept after the app leaves the screen, so switching apps does not re-ask the user. */
private val NETWORK_HOLD_AFTER_STOP = 60.seconds

/**
 * How long the link may be won back without a picture before the viewer says the connection is lost. The app keeps
 * trying after that; the label only stops promising that it is about to come back.
 */
internal val CONNECTION_LOST_AFTER = 30.seconds

/**
 * How long the newest picture may be without a successor before it counts as stale and the shutter is turned off. The
 * session itself takes longer to notice a silent camera (it turns to reconnecting only after its own silence timeout),
 * and until then the viewer would read as live over a frozen picture. The scope sends at least several pictures a
 * second, so 2 seconds is many missed frames and still short enough that a tap never saves a frozen one.
 */
internal val FRAME_STALE_AFTER = 2.seconds

/**
 * How long after the user leaves the viewer to wait before asking whether the phone is still on the scope's Wi-Fi.
 * Releasing the app's own request only starts Android disconnecting that network, and the scope can still answer for a
 * moment, so an answer taken at once could name a network that is about to go.
 */
internal val SCOPE_WIFI_SETTLE = 1500.milliseconds

/** How often the Connect screen asks again while it says the phone is still on the scope's Wi-Fi, so the notice clears by itself. */
internal val SCOPE_WIFI_RECHECK = 3.seconds

/**
 * How many answers in a row must say the phone is not on the scope's Wi-Fi before the notice is dropped. The check is
 * one short UDP probe, so a single miss (weak signal, a stalled scope) says little.
 */
internal const val SCOPE_WIFI_MISSES_TO_CLEAR = 2

/** How long to wait before starting a session again after it failed, unless the system blocked it. */
private val RETRY_AFTER_FAILURE = 3.seconds

/**
 * Everything the screens draw.
 *
 * @property network where the Wi-Fi request stands; the Connect screen shows it until it is Connected.
 * @property session where the scope session stands (Idle while there is no network or the app is stopped).
 * @property frame the newest decoded picture, or null before the first one of this run.
 * @property framesPerSecond complete frames per second the session received over the last two seconds.
 * @property decodeFailures frames that arrived but did not decode and were skipped.
 * @property blocked why the system refuses the app's traffic to the scope, or null when it doesn't. Any cause, known or
 * not, stops the retries until the user acts.
 * @property connectionLost the viewer has been kept up without the link streaming for [CONNECTION_LOST_AFTER]:
 * the network lost, searched for or rejoined, the session not yet started, connecting, reconnecting or failed, or a
 * streaming session whose picture went [frameStale], all counted as one outage from its first moment. It is not set
 * while the app is off screen, a block or a missing permission has the Connect screen up, or the Wi-Fi off page is up
 * (the wait starts again when Wi-Fi returns). The app still keeps trying, and frames returning clear it at once.
 * @property frameStale the picture shown is older than [FRAME_STALE_AFTER], whatever the session still says. False
 * while there is no picture yet. The status (dot, battery, chip, readout) and the shutter follow it as they follow
 * a reconnecting session.
 * @property stillOnScopeWifi the user left the viewer with Back, yet the phone is on the scope's Wi-Fi (joined in Android's
 * settings, which an app cannot leave); the Connect screen says so.
 * @property reconnectBlocked a lost network is not being asked for again by the app itself (the connector has no live
 * request: a permission is missing, the pair is not approved, or the request could not be registered), or the user
 * left the viewer. The Connect screen then says the connection is lost instead of that it is reconnecting. A VPN does
 * not change that: the request is still made behind one, and the VPN page shows once the scope is back.
 * @property keepViewer the viewer was showing and the network is being won back, so it stays in front during a search
 * or a loss. While Wi-Fi is off the Wi-Fi off page shows and the viewer is forgotten; a lost network asked for again
 * after Wi-Fi returns shows the Connect screen's Reconnecting page.
 * @property battery the scope's last battery status in this session, or null before the first.
 * @property accel the accelerometer sample of the frame shown, or null when that frame carried none.
 * @property framesDropped frames the session gave up on since it started.
 * @property settings the stored settings; the store is the source of truth, so this follows it.
 */
data class ViewerUiState(
    val network: ScopeNetwork,
    val session: SessionState,
    val frame: ImageBitmap?,
    val framesPerSecond: Double,
    val decodeFailures: Long = 0,
    val blocked: BlockCause? = null,
    val connectionLost: Boolean = false,
    val frameStale: Boolean = false,
    val stillOnScopeWifi: Boolean = false,
    val reconnectBlocked: Boolean = false,
    val keepViewer: Boolean = false,
    val battery: Battery? = null,
    val accel: Accel? = null,
    val framesDropped: Long = 0,
    val settings: ViewerSettings = ViewerSettings(),
)

/** The network state with whether the viewer has been showing: set on Connected, cleared when the request fails. */
private data class NetworkView(val network: ScopeNetwork, val viewerShown: Boolean)

/** The flags and the battery reading the UI state takes from separate flows. */
private data class LinkExtras(
    val blocked: BlockCause?,
    val reconnectDeclined: Boolean,
    val battery: Battery?,
    val connectionLost: Boolean,
    val frameStale: Boolean,
)

/** The failure count of this run, the stored settings and whether the phone is still on the scope's Wi-Fi after leaving. */
private data class StoredState(val decodeFailures: Long, val settings: ViewerSettings, val stillOnScopeWifi: Boolean)

/** What the session has produced so far; [accel] and [jpeg] belong to [frame], so they change together. */
private data class Picture(
    val frame: ImageBitmap? = null,
    val jpeg: ByteArray? = null,
    val accel: Accel? = null,
    val framesPerSecond: Double = 0.0,
    val framesDropped: Long = 0,
    /** How many pictures this run has shown; each new one restarts the staleness wait. */
    val shown: Long = 0,
)

/**
 * Owns the scope session for the viewer. It survives configuration changes, so rotating the phone keeps the session
 * running; the activity only passes a real stop to [onStop].
 *
 * The session runs while the app is in the foreground and the scope's network is up: [onStart] and [onStop] flip the
 * foreground flag and the session follows, stopping with its sockets closed before the next one starts. A session
 * that fails is started again after a pause, except when the system blocks it (any [BlockCause]),
 * which waits for the user.
 *
 * The scope's LED follows [ViewerSettings.lightOn]: sent each time the session starts streaming, then on each change.
 * [updateSettings] goes through [settingsStore], and the UI state shows what the store holds.
 *
 * @param scope where all of this runs. Its failures must not crash the app, so give it an exception handler.
 */
class ViewerViewModel(
    private val connection: ScopeConnection,
    private val sessions: SessionFactory,
    private val pictures: PictureSource,
    private val settingsStore: SettingsStore,
    private val activeNetwork: () -> Network?,
    private val log: (String, Throwable?) -> Unit,
    private val scope: CoroutineScope,
    private val networkHold: Duration = NETWORK_HOLD_AFTER_STOP,
    private val retryAfterFailure: Duration = RETRY_AFTER_FAILURE,
    private val connectionLostAfter: Duration = CONNECTION_LOST_AFTER,
    private val frameStaleAfter: Duration = FRAME_STALE_AFTER,
    private val scopeWifiSettle: Duration = SCOPE_WIFI_SETTLE,
    private val scopeWifiRecheck: Duration = SCOPE_WIFI_RECHECK,
    /**
     * Set by [leaveViewer] and cleared by a Connect tap. While it is set the app does not take the scope's Wi-Fi by
     * itself when it comes to the front (screen off and on, or back from another app), because Android does not let an
     * app leave a network the user joined in settings, so the viewer would otherwise return at once. It is passed in
     * and lives as long as the process (see [UserLeft]), so it survives this view model; a cold launch starts clear
     * and may skip to the viewer, as the plan says.
     */
    private val userLeft: UserLeft,
) : ViewModel(scope) {
    private val foreground = MutableStateFlow(false)
    private val sessionState = MutableStateFlow<SessionState>(SessionState.Idle)
    private val picture = MutableStateFlow(Picture())
    private val blocked = MutableStateFlow<BlockCause?>(null)
    private val battery = MutableStateFlow<Battery?>(null)

    /**
     * Whether the next low reading shows the warning ([lowBatteryStep]). Armed for each new view model and by each
     * Connect tap, so the warning comes once per connect: not after a stall, a reconnect or a new session, only after
     * the level has recovered or the scope has charged. It lives here, not in the screen, which is composed anew
     * whenever the viewer leaves and returns (Wi-Fi off and on), and it is not saved across process death, so a new
     * process starts armed. A new view model in a process that lives on (the activity was finished) is armed too, so an
     * automatic connect at the next start may warn again.
     */
    private var lowBatteryArmed = true
    private val lowBatteryWarnings = Channel<Int>(Channel.BUFFERED)

    /** The battery percentage each time the low-battery warning is due, from the current session's readings only. */
    val lowBattery: Flow<Int> = lowBatteryWarnings.receiveAsFlow()



    /** The phone is on the scope's Wi-Fi after the user left the viewer, so the Connect screen can say so. */
    private val stillOnScopeWifi = MutableStateFlow(false)

    /** The decoder's failure count when this run began, so an earlier run's failures do not count against this one. */
    private val failuresBefore = MutableStateFlow(0L)

    /** The lost network cannot be asked for without the user (a permission is missing), so the viewer steps aside. */
    private val reconnectDeclined = MutableStateFlow(false)

    /**
     * True from a Connect tap, or from the answer to the permission prompt it led to, until the probe and request have
     * been issued; a second tap or answer meanwhile is ignored.
     */
    private var tapInFlight = false

    /** Bumped by Try again on a network that is already up, so the session starts over on it. */
    private val attempt = MutableStateFlow(0)

    /** The network of the mock camera in debug builds; null in the normal case, where the connector's state counts. */
    private val mockNetwork = MutableStateFlow<ScopeNetwork?>(null)

    private val networkView: StateFlow<NetworkView> = combine(connection.state, mockNetwork) { real, mock ->
        mock ?: real
    }.runningFold(NetworkView(ScopeNetwork.Idle, viewerShown = false)) { previous, network ->
        NetworkView(
            network,
            viewerShown = when (network) {
                is ScopeNetwork.Connected -> true
                ScopeNetwork.Idle, is ScopeNetwork.Unavailable -> false
                ScopeNetwork.Searching, ScopeNetwork.Lost -> previous.viewerShown
            },
        )
    }.stateIn(scope, SharingStarted.Eagerly, NetworkView(connection.state.value, viewerShown = false))

    /**
     * True when the picture on screen is older than [frameStaleAfter]: no new one was shown for that long. Every picture
     * shown clears it and restarts the wait, so it is the frame timing itself, and not the session's slower silence
     * timeout, that says the picture is frozen. False while there is no picture yet, since there is nothing to be
     * stale. [connectionQuality] treats a stale picture on a streaming session as reconnecting, so the whole status
     * follows it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val frameStale: StateFlow<Boolean> = picture.map { it.shown }.distinctUntilChanged().transformLatest { shown ->
        emit(false)
        if (shown > 0) {
            delay(frameStaleAfter)
            emit(true)
        }
    }.stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * True once the viewer has been waiting for the link for [connectionLostAfter] without a break. An outage runs from
     * the first moment the status stops being Live while the viewer is kept, which for a camera that goes quiet is the
     * moment its picture turns stale ([frameStaleAfter] after the last one, well before the session notices), through
     * every state in between (a lost or
     * searching network, a rejoined network whose session has not started yet, a session that is connecting,
     * reconnecting or failed), until frames return. Only a real end of the wait clears it: streaming again, the viewer
     * being left (the network going idle or unavailable), the app leaving the screen, or a block or missing permission
     * taking the viewer's place with the Connect screen. The next outage then starts a fresh wait.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val connectionLost: StateFlow<Boolean> = combine(
        networkView,
        sessionState,
        frameStale,
        combine(foreground, blocked, reconnectDeclined) { foreground, blocked, declined ->
            foreground && blocked == null && !declined
        },
    ) { view, session, stale, viewerWanted ->
        viewerWanted && view.viewerShown &&
            connectionQuality(view.network, session, frameStale = stale) != ConnectionQuality.Streaming
    }.distinctUntilChanged().transformLatest { reconnecting ->
        emit(false)
        if (reconnecting) {
            delay(connectionLostAfter)
            emit(true)
        }
    }.stateIn(scope, SharingStarted.Eagerly, false)

    private var releaseJob: Job? = null

    /** Debug builds set this from the launch intent; see [cameraAddressFor]. Null means the real scope. */
    var cameraHostOverride: String? = null

    val uiState: StateFlow<ViewerUiState> = combine(
        networkView,
        sessionState,
        picture,
        combine(
            blocked,
            reconnectDeclined,
            battery,
            connectionLost,
            frameStale,
        ) { blocked, declined, level, lost, stale -> LinkExtras(blocked, declined, level, lost, stale) },
        combine(
            pictures.failures,
            failuresBefore,
            settingsStore.settings,
            stillOnScopeWifi,
        ) { failures, before, settings, still -> StoredState(failures - before, settings, still) },
    ) { view, session, picture, extras, (failures, settings, stillOnScope) ->
        val (blocked, declined, battery, lost, stale) = extras
        ViewerUiState(
            network = view.network,
            session = session,
            frame = picture.frame,
            framesPerSecond = picture.framesPerSecond,
            decodeFailures = failures,
            blocked = blocked,
            connectionLost = lost,
            frameStale = stale,
            stillOnScopeWifi = stillOnScope,
            reconnectBlocked = userLeft.value || !connection.isReconnecting,
            keepViewer = view.viewerShown && blocked == null && !declined,
            battery = battery,
            accel = picture.accel,
            framesDropped = picture.framesDropped,
            settings = settings,
        )
    }.stateIn(
        scope,
        SharingStarted.Eagerly,
        ViewerUiState(connection.state.value, SessionState.Idle, null, 0.0),
    )

    init {
        // One session at a time, keyed on the Network alone: an SSID update on the same network must not restart it.
        scope.launch {
            combine(
                networkView.map { (it.network as? ScopeNetwork.Connected)?.network }.distinctUntilChanged(),
                foreground,
                attempt,
            ) { network, foreground, _ -> network.takeIf { foreground } }
                .collectLatest { network -> if (network != null) runSessionSafely(network) }
        }
        // A network lost while the viewer is in front is asked for again, without waiting for a tap, unless the
        // system blocks the app (any BlockCause) or the request needs a permission the user was never asked for (the probe needs
        // none below API 37, so the app can get this far without it).
        scope.launch {
            combine(networkView, foreground, blocked) { view, foreground, blocked ->
                view.network == ScopeNetwork.Lost && view.viewerShown && foreground && blocked == null
            }.distinctUntilChanged().collect { lostInFront ->
                if (!lostInFront) {
                    reconnectDeclined.value = false
                } else if (connection.missingPermissions().isEmpty()) {
                    connection.connect()
                } else {
                    reconnectDeclined.value = true
                }
            }
        }
    }

    /**
     * The Connect button. Returns the permissions to ask the user for before the connector can request the network
     * (then call [onPermissionsAnswered]), or an empty list when nothing is left to ask: the phone was already on the
     * scope's Wi-Fi, a request was started, or this is a retry on a network that is up. A retry there still returns the
     * permissions when a missing one is what blocks the session.
     */
    suspend fun onConnectTapped(): List<String> {
        if (tapInFlight) return emptyList()
        tapInFlight = true
        try {
            return connectFromTap()
        } finally {
            tapInFlight = false
        }
    }

    private suspend fun connectFromTap(): List<String> {
        lowBatteryArmed = true
        userLeft.value = false
        scopeWatch?.cancel()
        stillOnScopeWifi.value = false
        val connected = networkView.value.network is ScopeNetwork.Connected
        if (connected && blocked.value == BlockCause.LocalNetworkPermission) {
            // In practice only with the mock camera, which skips the connector and its permission check.
            val missing = connection.missingPermissions()
            if (missing.isNotEmpty()) return missing
        }
        if (cameraHostOverride != null) {
            connectToMockCamera()
            // The same network again changes nothing by itself, so a blocked session would never start over.
            if (connected && blocked.value != null) retry()
            return emptyList()
        }
        if (connected) {
            retry()
            return emptyList()
        }
        if (connection.useCurrentWifiIfScope(cameraAddressFor(cameraHostOverride))) return emptyList()
        if (connection.isReconnecting) {
            // The phone is not on a scope's Wi-Fi: a tap on the lost network's page asks for it again now.
            connection.retryReconnect()
            return emptyList()
        }
        val missing = connection.missingPermissions()
        if (missing.isEmpty()) connection.connect()
        return missing
    }

    /** Stores the result of [transform] on the current settings. The UI state changes when the store has them. */
    fun updateSettings(transform: (ViewerSettings) -> ViewerSettings) {
        scope.launch {
            try {
                settingsStore.update(transform)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Saving the settings failed", e)
            }
        }
    }

    /**
     * The JPEG bytes of the newest picture decoded, as received from the scope, or null while there is none (before the
     * first frame of a session). A frame that did not decode is not kept. It is set together with the frame in
     * [ViewerUiState.frame] but read directly, so for an instant it can be one frame ahead of what the screen draws.
     */
    fun latestJpeg(): ByteArray? = picture.value.jpeg

    /**
     * Whether the picture on screen is current enough to save, read from the state as it is now. The shutter calls this
     * when it is tapped, so a tap that comes before the screen has been redrawn for a state change still sees the change.
     */
    fun isPictureCurrent(): Boolean {
        val state = uiState.value
        val quality = connectionQuality(state.network, state.session, state.connectionLost, state.frameStale)
        return quality == ConnectionQuality.Streaming
    }

    /**
     * The user answered the permission prompt; the connector reports a denial as its own state. The current Wi-Fi is
     * probed again first: from API 37 the probe before the prompt could not reach the scope without the permission, and
     * asking for a network the phone is already on would show the system dialog for nothing.
     */
    fun onPermissionsAnswered() {
        if (tapInFlight) return
        tapInFlight = true
        scope.launch {
            try {
                when {
                    networkView.value.network is ScopeNetwork.Connected -> retry()
                    connection.missingPermissions().isEmpty() &&
                        connection.useCurrentWifiIfScope(cameraAddressFor(cameraHostOverride)) -> Unit
                    else -> connection.connect()
                }
            } finally {
                tapInFlight = false
            }
        }
    }

    /**
     * The app is on screen: use the scope's Wi-Fi if the phone is already on it, and run the session if it is up. Not
     * when the user left with Back and has not tapped Connect since ([userLeft]): then it only looks whether the phone
     * is still on the scope's Wi-Fi, to say so on the Connect screen.
     */
    fun onStart() {
        releaseJob?.cancel()
        releaseJob = null
        foreground.value = true
        val network = networkView.value.network
        val unconnected = network == ScopeNetwork.Idle || network is ScopeNetwork.Unavailable
        if (unconnected && cameraHostOverride == null) {
            if (userLeft.value) {
                // The user chose to leave: only a Connect tap brings the viewer back. Look again whether the phone is
                // still on the scope's Wi-Fi, since the user may have left it in settings meanwhile.
                watchStillOnScopeWifi(settle = Duration.ZERO)
            } else {
                scope.launch { connection.useCurrentWifiIfScope(cameraAddressFor(cameraHostOverride)) }
            }
        }
    }

    /**
     * The app left the screen: stop the session, which closes its sockets. The scope's network is kept for a minute
     * (the user is probably switching apps or the screen timed out, and asking again shows the system dialog again),
     * then released, so the phone is not held on an access point with no internet. To change this, edit
     * [NETWORK_HOLD_AFTER_STOP], or release at once by calling [releaseNetwork] here.
     *
     * Rotating the phone stops and restarts the activity ([changingConfigurations]); the session runs through that.
     */
    fun onStop(changingConfigurations: Boolean) {
        if (changingConfigurations) return
        foreground.value = false
        scopeWatch?.cancel()
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(networkHold)
            releaseNetwork()
        }
    }

    /**
     * The user left the viewer with Back: stop the session and give the scope's network back at once, so the phone
     * returns to its normal Wi-Fi, and show the Connect screen in its idle state. Nothing starts again by itself: the
     * network goes to Idle, which ends the viewer and clears the reconnect rule's "viewer was showing" memory, so a
     * later loss is not asked for. The next Connect tap is a fresh connect. The app stays in front, so there is no
     * hold timer.
     *
     * A network the user joined in Android's settings cannot be left by the app (since Android 10 `WifiManager.disconnect`
     * always fails for apps), so the phone may stay on the scope's Wi-Fi. The app then does not take it again by itself,
     * not even when it next comes to the front, until Connect is tapped ([userLeft]); the Connect screen says the
     * phone is still on that Wi-Fi ([ViewerUiState.stillOnScopeWifi]).
     */
    fun leaveViewer() {
        userLeft.value = true
        stillOnScopeWifi.value = false
        releaseNetwork()
        if (cameraHostOverride == null) watchStillOnScopeWifi(settle = scopeWifiSettle)
    }

    private var scopeWatch: Job? = null

    /**
     * Keeps [stillOnScopeWifi] true to the phone's Wi-Fi while the Connect screen is up after the user left: waits
     * [settle], asks whether the current Wi-Fi answers as the scope (without joining it), and keeps asking every
     * [scopeWifiRecheck], so a network that was only being torn down, or that the user leaves in settings, clears the
     * notice by itself. One missed answer changes nothing: it takes [SCOPE_WIFI_MISSES_TO_CLEAR] in a row to drop the
     * notice, or to decide it should never have shown. It ends then, when Connect is tapped, and when the app leaves
     * the screen (the next start asks again).
     */
    private fun watchStillOnScopeWifi(settle: Duration) {
        scopeWatch?.cancel()
        scopeWatch = scope.launch {
            delay(settle)
            var misses = 0
            while (true) {
                if (isOnScopeWifi()) {
                    misses = 0
                    stillOnScopeWifi.value = true
                } else if (++misses >= SCOPE_WIFI_MISSES_TO_CLEAR) {
                    stillOnScopeWifi.value = false
                    break
                }
                delay(scopeWifiRecheck)
            }
        }
    }

    /** Whether the current Wi-Fi answers as the scope; false, with the error logged, when asking fails. */
    private suspend fun isOnScopeWifi(): Boolean = try {
        connection.isCurrentWifiScope(cameraAddressFor(cameraHostOverride))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Looking for the scope on the current Wi-Fi failed", e)
        false
    }

    private fun releaseNetwork() {
        mockNetwork.value = null
        connection.release()
    }

    override fun onCleared() {
        releaseNetwork()
        super.onCleared()
    }

    /** Mock camera: use whatever network the phone is on, with no Suear- Wi-Fi to join. */
    private fun connectToMockCamera() {
        val active = activeNetwork()
        mockNetwork.value = if (active != null) {
            ScopeNetwork.Connected(active, ssid = null)
        } else {
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff)
        }
    }

    /** Starts the session over on the network that is already up, for Try again. */
    private fun retry() {
        attempt.update { it + 1 }
    }

    /** An error out of a session must end that session, never the app or the loop that starts the next one. */
    private suspend fun runSessionSafely(network: Network) {
        try {
            runSession(network)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("The session ended with an unexpected error", e)
            sessionState.value = SessionState.Failed("unexpected error: $e")
            // Nothing else would start another session: the network, the foreground and the attempt are unchanged.
            delay(retryAfterFailure)
            attempt.update { it + 1 }
        }
    }

    /** Runs one session on [network] until this coroutine is cancelled, then stops it and waits for its sockets. */
    private suspend fun runSession(network: Network) {
        blocked.value = null
        connection.blockedBy(network)?.let { cause ->
            log("The system refuses to bind a socket to the scope's network: $cause", null)
            blocked.value = cause
            awaitCancellation()
        }
        coroutineScope {
            // The session's own scope: an unexpected error in its run job becomes SessionState.Failed instead of
            // failing this coroutine and the app with it. It is a child of this scope, so cancelling this ends it.
            val context = currentCoroutineContext()
            val sessionScope = CoroutineScope(
                context + SupervisorJob(context[Job]) +
                    CoroutineExceptionHandler { _, e -> log("The scope session failed", e) },
            )
            val session = sessions.create(network, cameraAddressFor(cameraHostOverride), sessionScope)
            picture.value = Picture()
            failuresBefore.value = pictures.failures.value
            try {
                session.start()
                launch {
                    session.state.collectLatest { state ->
                        sessionState.value = state
                        if (state is SessionState.Failed) {
                            if (isBlockedFailure(state.reason)) {
                                val cause = connection.blockCause()
                                log("The system refuses the session's traffic: $cause (${state.reason})", null)
                                blocked.value = cause
                            } else {
                                delay(retryAfterFailure)
                                session.start()
                            }
                        }
                    }
                }
                launch {
                    session.stats.collect { stats ->
                        picture.update {
                            it.copy(framesPerSecond = stats.framesPerSecond, framesDropped = stats.framesDropped)
                        }
                    }
                }
                launch { session.battery.collect { reading -> battery.value = reading; warnIfLow(reading) } }
                launch {
                    // The session's frames drop the oldest when this is slow, so a slow decode skips pictures.
                    session.frames.collect { received ->
                        pictures.decode(received)?.let { decoded ->
                            picture.update {
                                it.copy(
                                    frame = decoded,
                                    jpeg = received.jpeg,
                                    accel = received.accel,
                                    shown = it.shown + 1,
                                )
                            }
                        }
                    }
                }
                launch { keepLedAsSet(session) }
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    session.stop()
                    sessionState.value = SessionState.Idle
                    picture.update { it.copy(framesPerSecond = 0.0) }
                    // The scope's last reading says nothing once the session is over, and must not come back with the
                    // next screen.
                    battery.value = null
                }
            }
        }
    }

    private fun warnIfLow(reading: Battery?) {
        val step = lowBatteryStep(lowBatteryArmed, reading)
        lowBatteryArmed = step.armed
        if (step.show && reading != null) lowBatteryWarnings.trySend(reading.percent)
    }

    /**
     * Sends the LED setting to [session] on every entry into Streaming, including a return to it from Reconnecting or
     * Failed (a scope that restarted has its LED at full again), and on every change of the setting while streaming.
     * It does not repeat a value while the session stays Streaming. A change made while the session is not streaming
     * waits for the next entry into Streaming. A failure is logged and never ends the session; the next change or
     * entry into Streaming tries again.
     */
    private suspend fun keepLedAsSet(session: ViewerSession) {
        combine(
            session.state.map { it == SessionState.Streaming },
            settingsStore.settings.map { it.lightOn }.distinctUntilChanged(),
        ) { streaming, lightOn -> lightOn.takeIf { streaming } }
            .collect { wanted ->
                if (wanted == null) return@collect
                val acknowledged = try {
                    session.setLed(wanted)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Setting the scope's LED failed", e)
                    return@collect
                }
                if (!acknowledged) log("The scope did not acknowledge the LED setting", null)
            }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val container = (this[APPLICATION_KEY] as EndopeApplication).container
                val handler = CoroutineExceptionHandler { _, e -> Log.e("ViewerViewModel", "Uncaught", e) }
                ViewerViewModel(
                    connection = container.connection,
                    sessions = container.sessions,
                    pictures = BitmapPictureSource(),
                    settingsStore = container.settings,
                    activeNetwork = container::activeNetwork,
                    log = { message, error -> Log.w("ViewerViewModel", message, error) },
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + handler),
                    userLeft = container.userLeft,
                )
            }
        }
    }
}
