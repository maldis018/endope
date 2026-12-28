package dev.aldis.endope.viewer

import android.net.FakeNetwork
import android.net.Network
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import dev.aldis.endope.protocol.Accel
import dev.aldis.endope.protocol.Battery
import dev.aldis.endope.protocol.CameraAddress
import dev.aldis.endope.protocol.Frame
import dev.aldis.endope.protocol.ScopeSession
import dev.aldis.endope.protocol.SessionConfig
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.protocol.SessionStats
import dev.aldis.endope.protocol.SocketFactory
import dev.aldis.endope.settings.SettingsStore
import dev.aldis.endope.settings.ViewerSettings
import dev.aldis.endope.viewer.chrome.ConnectionQuality
import dev.aldis.endope.viewer.chrome.connectionQuality
import dev.aldis.endope.wifi.CurrentWifi
import dev.aldis.endope.wifi.KnownScope
import dev.aldis.endope.wifi.LinkEvents
import dev.aldis.endope.wifi.LinkState
import dev.aldis.endope.wifi.Registration
import dev.aldis.endope.wifi.ScopeAccessPoint
import dev.aldis.endope.wifi.ScopeLink
import dev.aldis.endope.wifi.BlockCause
import dev.aldis.endope.wifi.ScopeNetwork
import dev.aldis.endope.wifi.WifiPlatform
import dev.aldis.endope.wifi.toScopeNetwork
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

private val NET = FakeNetwork(1)

private class FakeConnection : ScopeConnection {
    override val state = MutableStateFlow<ScopeNetwork>(ScopeNetwork.Idle)
    var permissions = emptyList<String>()
    var scopeOnCurrentWifi = false
    /** Why binding a socket is refused, or null when it isn't. */
    var bindBlocked: BlockCause? = null

    /** What a refusal in a running session is put down to. */
    var sessionBlock = BlockCause.Unknown
    var probeDelay = 0.seconds
    var bindFailures = 0
    var connects = 0
    var releases = 0
    var probes = 0

    /** Like the real connector, which reports Idle as soon as it is released. */
    var releaseGoesIdle = false

    override fun missingPermissions() = permissions

    /** False when the connector has no request for the lost network (an unapproved pair, a missing permission). */
    var reconnectLive = true

    override val isReconnecting get() = reconnectLive && state.value == ScopeNetwork.Lost
    var retries = 0

    override fun retryReconnect() {
        retries++
    }

    override fun connect() {
        connects++
    }

    override fun release() {
        releases++
        if (releaseGoesIdle) state.value = ScopeNetwork.Idle
    }

    override suspend fun useCurrentWifiIfScope(address: CameraAddress): Boolean {
        probes++
        delay(probeDelay)
        if (scopeOnCurrentWifi) state.value = ScopeNetwork.Connected(NET, null)
        return scopeOnCurrentWifi
    }

    var scopeCheckDelay = 0.seconds
    var scopeChecks = 0
    var scopeCheckFailure: Exception? = null

    override suspend fun isCurrentWifiScope(address: CameraAddress): Boolean {
        scopeChecks++
        delay(scopeCheckDelay)
        scopeCheckFailure?.let { throw it }
        return scopeOnCurrentWifi
    }

    override fun blockCause() = sessionBlock

    override fun blockedBy(network: Network): BlockCause? {
        if (bindFailures > 0) {
            bindFailures--
            throw java.net.SocketException("bind failed")
        }
        return bindBlocked
    }
}

private class FakeSession : ViewerSession {
    override val state = MutableStateFlow<SessionState>(SessionState.Idle)
    override val stats = MutableStateFlow(SessionStats(0.0, 0, null))
    override val frames = MutableSharedFlow<Frame>()
    override val battery = MutableStateFlow<Battery?>(null)
    var starts = 0
    var stops = 0

    /** Every value passed to [setLed], in order. */
    val ledCalls = mutableListOf<Boolean>()
    var ledAcknowledged = true
    var ledFailure: Exception? = null

    /** When true, [setLed] never returns until the session is cancelled, like a command waiting for a reply. */
    var ledHangs = false

    override suspend fun setLed(on: Boolean): Boolean {
        ledCalls += on
        if (ledHangs) awaitCancellation()
        ledFailure?.let { throw it }
        return ledAcknowledged
    }

    override fun start() {
        starts++
        state.value = SessionState.Connecting
    }

    override suspend fun stop() {
        stops++
        state.value = SessionState.Idle
    }
}

private class FakeSessions : SessionFactory {
    val created = mutableListOf<FakeSession>()
    val networks = mutableListOf<Network>()
    val addresses = mutableListOf<CameraAddress>()

    override fun create(network: Network, address: CameraAddress, scope: CoroutineScope): ViewerSession {
        networks += network
        addresses += address
        return FakeSession().also { created += it }
    }
}

private class FakeImage : ImageBitmap {
    override val width = 1
    override val height = 1
    override val config = ImageBitmapConfig.Argb8888
    override val colorSpace = ColorSpaces.Srgb
    override val hasAlpha = true

    override fun readPixels(
        buffer: IntArray,
        startX: Int,
        startY: Int,
        width: Int,
        height: Int,
        bufferOffset: Int,
        stride: Int,
    ) = Unit

    override fun prepareToDraw() = Unit
}

private class FakePictures : PictureSource {
    override val failures = MutableStateFlow(0L)
    val decoded = FakeImage()

    /** Frames with this id do not decode. */
    var undecodableFrameId = -1

    override suspend fun decode(frame: Frame): ImageBitmap? = if (frame.frameId == undecodableFrameId) null else decoded
}

/** A store held in memory. [failUpdates] makes the next writes fail the way a full disk would. */
private class FakeSettingsStore(initial: ViewerSettings = ViewerSettings()) : SettingsStore {
    val current = MutableStateFlow(initial)
    var failUpdates: Exception? = null
    var updateHangs = false

    override val settings = current

    override suspend fun update(transform: (ViewerSettings) -> ViewerSettings) {
        if (updateHangs) awaitCancellation()
        failUpdates?.let { throw it }
        current.value = transform(current.value)
    }
}

private fun frame(id: Int = 0, accel: Accel? = null, jpeg: ByteArray = ByteArray(0)) = Frame(jpeg, accel, id, 0L)

private val SCOPE_WIFI = ScopeNetwork.Connected(NET, "Suear-1234")

class ViewerViewModelTest {
    private val connection = FakeConnection()
    private val sessions = FakeSessions()
    private val pictures = FakePictures()
    private val settingsStore = FakeSettingsStore()
    private var activeNetwork: Network? = null
    private val logged = mutableListOf<String>()

    private fun TestScope.viewModel(userLeft: UserLeft = UserLeft()) = ViewerViewModel(
        connection = connection,
        sessions = sessions,
        pictures = pictures,
        settingsStore = settingsStore,
        activeNetwork = { activeNetwork },
        log = { message, _ -> logged += message },
        scope = backgroundScope,
        networkHold = 60.seconds,
        retryAfterFailure = 3.seconds,
        userLeft = userLeft,
    )

    @Test
    fun `the session runs only while the app is in front and the scope's network is up`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        runCurrent()
        assertEquals(0, sessions.created.size, "the app is not in front yet")

        vm.onStart()
        runCurrent()
        assertEquals(1, sessions.created.size)
        assertEquals(1, sessions.created[0].starts)

        vm.onStop(changingConfigurations = false)
        runCurrent()
        assertEquals(1, sessions.created[0].stops, "leaving the screen closes the session")
        assertEquals(SessionState.Idle, vm.uiState.value.session)
    }

    @Test
    fun `rotating the phone does not stop or restart the session`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        vm.onStop(changingConfigurations = true)
        runCurrent()
        vm.onStart()
        advanceTimeBy(120.seconds)
        runCurrent()

        assertEquals(1, sessions.created.size)
        assertEquals(0, sessions.created[0].stops)
        assertEquals(0, connection.releases, "rotation must not start the release timer either")
    }

    @Test
    fun `the scope's network is released a minute after the app leaves the screen and not before`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        vm.onStop(changingConfigurations = false)

        advanceTimeBy(59.seconds)
        assertEquals(0, connection.releases)
        advanceTimeBy(2.seconds)
        assertEquals(1, connection.releases)
    }

    @Test
    fun `coming back within the minute keeps the network and starts a new session`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        vm.onStop(changingConfigurations = false)
        advanceTimeBy(30.seconds)

        vm.onStart()
        advanceTimeBy(120.seconds)

        assertEquals(0, connection.releases)
        assertEquals(2, sessions.created.size)
        assertEquals(1, sessions.created[1].starts)
    }

    @Test
    fun `an SSID update on the same network does not restart the session`() = runTest {
        val vm = viewModel()
        connection.state.value = ScopeNetwork.Connected(NET, null)
        vm.onStart()
        runCurrent()

        connection.state.value = ScopeNetwork.Connected(NET, "Suear-1234")
        runCurrent()

        assertEquals(1, sessions.created.size)
        assertEquals(0, sessions.created[0].stops)
    }

    @Test
    fun `a different network gets a new session after the old one has stopped`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()

        assertEquals(2, sessions.created.size)
        assertEquals(1, sessions.created[0].stops)
    }

    @Test
    fun `every reconnect after a lost network closes the old session and starts one on the new network`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        assertEquals(1, sessions.created[0].stops, "the old session is closed as soon as the network is gone")

        val second = FakeNetwork(2)
        connection.state.value = ScopeNetwork.Connected(second, "Suear-1234")
        runCurrent()
        assertEquals(listOf<Network>(NET, second), sessions.networks)
        assertEquals(1, sessions.created[1].starts)

        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        val third = FakeNetwork(3)
        connection.state.value = ScopeNetwork.Connected(third, "Suear-1234")
        runCurrent()
        assertEquals(listOf<Network>(NET, second, third), sessions.networks)
        assertEquals(1, sessions.created[1].stops)
    }

    @Test
    fun `a session that failed is started again after a pause`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        sessions.created[0].state.value = SessionState.Failed("network unavailable: Network is unreachable")
        runCurrent()
        assertEquals(1, sessions.created[0].starts, "not at once")
        advanceTimeBy(3.seconds)
        runCurrent()

        assertEquals(2, sessions.created[0].starts)
        assertNull(vm.uiState.value.blocked)
    }

    @Test
    fun `a bind refused by a VPN is shown as such and not retried`() = runTest {
        val vm = viewModel()
        connection.sessionBlock = BlockCause.Vpn
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        sessions.created[0].state.value = SessionState.Failed("network unavailable: Binding socket failed: EPERM")
        advanceTimeBy(60.seconds)

        assertEquals(BlockCause.Vpn, vm.uiState.value.blocked)
        assertEquals(1, sessions.created[0].starts)
    }

    @Test
    fun `a VPN found before connecting stops the session from starting until the user tries again`() = runTest {
        val vm = viewModel()
        connection.bindBlocked = BlockCause.Vpn
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        assertEquals(BlockCause.Vpn, vm.uiState.value.blocked)
        assertEquals(0, sessions.created.size)

        connection.bindBlocked = null
        assertEquals(emptyList(), vm.onConnectTapped())
        runCurrent()

        assertNull(vm.uiState.value.blocked)
        assertEquals(1, sessions.created.size)
    }

    @Test
    fun `Connect on the scope's Wi-Fi goes straight to the viewer with no prompt`() = runTest {
        val vm = viewModel()
        connection.scopeOnCurrentWifi = true
        connection.permissions = listOf("android.permission.NEARBY_WIFI_DEVICES")

        assertEquals(emptyList(), vm.onConnectTapped())
        runCurrent()

        assertEquals(0, connection.connects)
        assertTrue(vm.uiState.value.network is ScopeNetwork.Connected)
    }

    @Test
    fun `Connect elsewhere asks for the missing permissions first and joins after the answer`() = runTest {
        val vm = viewModel()
        connection.permissions = listOf("android.permission.NEARBY_WIFI_DEVICES")

        assertEquals(connection.permissions, vm.onConnectTapped())
        assertEquals(0, connection.connects)
        connection.permissions = emptyList()
        vm.onPermissionsAnswered()
        runCurrent()
        assertEquals(1, connection.connects)
    }

    @Test
    fun `once the permission is granted the scope's Wi-Fi is used without asking for a network`() = runTest {
        val vm = viewModel()
        // Android 17 without the local network permission: the phone is on the scope's Wi-Fi, but the probe can't reach it.
        connection.permissions = listOf("android.permission.ACCESS_LOCAL_NETWORK")
        assertEquals(connection.permissions, vm.onConnectTapped())

        connection.permissions = emptyList()
        connection.scopeOnCurrentWifi = true
        vm.onPermissionsAnswered()
        runCurrent()

        assertTrue(vm.uiState.value.network is ScopeNetwork.Connected)
        assertEquals(0, connection.connects, "a request would show the system dialog for nothing")
    }

    @Test
    fun `a denied permission goes to the connector, which reports it, without another probe`() = runTest {
        val vm = viewModel()
        connection.permissions = listOf("android.permission.ACCESS_LOCAL_NETWORK")
        vm.onConnectTapped()

        vm.onPermissionsAnswered()
        runCurrent()

        assertEquals(1, connection.connects)
        assertEquals(1, connection.probes, "only the one from the tap")
    }

    @Test
    fun `a tap while the answered prompt is being acted on does nothing`() = runTest {
        val vm = viewModel()
        connection.probeDelay = 1.seconds
        vm.onPermissionsAnswered()
        runCurrent()

        assertEquals(emptyList(), vm.onConnectTapped())
        assertEquals(1, connection.probes)
        advanceTimeBy(2.seconds)
        assertEquals(1, connection.connects)

        vm.onConnectTapped()
        assertEquals(2, connection.probes, "taps count again afterwards")
    }

    @Test
    fun `a session refused by the system is put down to the cause the connector names, not to a VPN`() = runTest {
        val vm = viewModel()
        connection.sessionBlock = BlockCause.LocalNetworkPermission
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        sessions.created[0].state.value = SessionState.Failed("network unavailable: sendto failed: EPERM")
        advanceTimeBy(60.seconds)

        assertEquals(BlockCause.LocalNetworkPermission, vm.uiState.value.blocked)
        assertEquals(1, sessions.created[0].starts, "retrying never helps")
        assertFalse(vm.uiState.value.keepViewer)
    }

    @Test
    fun `Try again on a network blocked by a missing permission asks for it and then starts the session`() = runTest {
        val vm = viewModel()
        connection.bindBlocked = BlockCause.LocalNetworkPermission
        connection.permissions = listOf("android.permission.ACCESS_LOCAL_NETWORK")
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        assertEquals(connection.permissions, vm.onConnectTapped())
        runCurrent()
        assertEquals(0, sessions.created.size)

        connection.permissions = emptyList()
        connection.bindBlocked = null
        vm.onPermissionsAnswered()
        runCurrent()

        assertNull(vm.uiState.value.blocked)
        assertEquals(1, sessions.created.size)
        assertEquals(0, connection.connects)
    }

    @Test
    fun `Connect elsewhere with every permission granted joins at once`() = runTest {
        val vm = viewModel()

        assertEquals(emptyList(), vm.onConnectTapped())

        assertEquals(1, connection.probes)
        assertEquals(1, connection.connects)
    }

    @Test
    fun `every Connect tap probes again, not only the first`() = runTest {
        val vm = viewModel()
        connection.permissions = listOf("android.permission.NEARBY_WIFI_DEVICES")

        assertEquals(connection.permissions, vm.onConnectTapped())
        assertEquals(connection.permissions, vm.onConnectTapped())

        assertEquals(2, connection.probes)
    }

    @Test
    fun `with a mock camera host a tap uses the active network and asks for nothing`() = runTest {
        val vm = viewModel()
        vm.cameraHostOverride = "10.0.2.2"
        activeNetwork = FakeNetwork(7)
        connection.permissions = listOf("android.permission.NEARBY_WIFI_DEVICES")

        assertEquals(emptyList(), vm.onConnectTapped())
        vm.onStart()
        runCurrent()

        assertEquals(0, connection.probes)
        assertEquals(0, connection.connects)
        assertEquals(listOf<Network>(FakeNetwork(7)), sessions.networks)
        assertEquals("10.0.2.2", sessions.addresses.single().host)
    }

    @Test
    fun `with a mock camera host Try again asks for the permission that blocks it, and the answer starts the session`() =
        runTest {
            val vm = viewModel()
            vm.cameraHostOverride = "10.0.2.2"
            activeNetwork = FakeNetwork(7)
            connection.permissions = listOf("android.permission.ACCESS_LOCAL_NETWORK")
            connection.sessionBlock = BlockCause.LocalNetworkPermission
            vm.onStart()
            assertEquals(emptyList(), vm.onConnectTapped())
            runCurrent()
            sessions.created[0].state.value = SessionState.Failed("network unavailable: sendto failed: EPERM")
            runCurrent()

            assertEquals(connection.permissions, vm.onConnectTapped())
            connection.permissions = emptyList()
            vm.onPermissionsAnswered()
            runCurrent()

            assertNull(vm.uiState.value.blocked)
            assertEquals(2, sessions.created.size)
            assertEquals(0, connection.probes, "the real scope is not looked for")
            assertEquals(0, connection.connects)
        }

    @Test
    fun `with a mock camera host Try again starts a blocked session over once nothing is missing`() = runTest {
        val vm = viewModel()
        vm.cameraHostOverride = "10.0.2.2"
        activeNetwork = FakeNetwork(7)
        connection.bindBlocked = BlockCause.Vpn
        vm.onStart()
        vm.onConnectTapped()
        runCurrent()
        assertEquals(0, sessions.created.size)

        connection.bindBlocked = null
        vm.onConnectTapped()
        runCurrent()

        assertEquals(1, sessions.created.size)
    }

    @Test
    fun `with a mock camera host and no active network a tap reports Wi-Fi off`() = runTest {
        val vm = viewModel()
        vm.cameraHostOverride = "10.0.2.2"
        activeNetwork = null

        assertEquals(emptyList(), vm.onConnectTapped())
        runCurrent()

        assertEquals(ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff), vm.uiState.value.network)
        assertEquals(0, sessions.created.size)
    }

    @Test
    fun `with a mock camera host opening the app does not probe`() = runTest {
        val vm = viewModel()
        vm.cameraHostOverride = "10.0.2.2"

        vm.onStart()
        runCurrent()

        assertEquals(0, connection.probes)
    }

    @Test
    fun `without a mock camera host sessions talk to the real scope address`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        assertEquals(CameraAddress(), sessions.addresses.single())
    }

    @Test
    fun `opening the app probes for the scope once and does nothing when it is already connected`() = runTest {
        val vm = viewModel()
        vm.onStart()
        runCurrent()
        assertEquals(1, connection.probes)

        connection.state.value = SCOPE_WIFI
        runCurrent()
        vm.onStop(changingConfigurations = true)
        vm.onStart()
        runCurrent()
        assertEquals(1, connection.probes, "no probe over a network that is already up")
        assertEquals(0, connection.connects, "opening the app never starts a Wi-Fi request by itself")
    }

    @Test
    fun `a network lost while the viewer is in front is asked for again without a tap`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        connection.state.value = ScopeNetwork.Lost
        runCurrent()

        assertEquals(1, connection.connects)
        assertTrue(vm.uiState.value.keepViewer, "the viewer stays up as Reconnecting")
    }

    @Test
    fun `a network lost while the app is in the background is not asked for`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        vm.onStop(changingConfigurations = false)
        runCurrent()

        connection.state.value = ScopeNetwork.Lost
        advanceTimeBy(10.seconds)

        assertEquals(0, connection.connects)
    }

    @Test
    fun `a loss that was never preceded by a viewer is not asked for`() = runTest {
        val vm = viewModel()
        connection.state.value = ScopeNetwork.Lost
        vm.onStart()
        runCurrent()

        assertEquals(0, connection.connects)
        assertFalse(vm.uiState.value.keepViewer)
    }

    @Test
    fun `releasing the network ends the viewer`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        assertTrue(vm.uiState.value.keepViewer)

        connection.state.value = ScopeNetwork.Idle
        runCurrent()

        assertFalse(vm.uiState.value.keepViewer)
    }

    @Test
    fun `a failed request ends the viewer so the Connect screen shows the reason`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        connection.state.value = ScopeNetwork.Lost
        runCurrent()

        connection.state.value = ScopeNetwork.Unavailable(ScopeNetwork.Reason.NotFound)
        runCurrent()

        assertFalse(vm.uiState.value.keepViewer)
    }

    @Test
    fun `frames, the frame rate and decode failures reach the UI state and reset for each session`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        sessions.created[0].frames.emit(frame())
        sessions.created[0].stats.value = SessionStats(17.0, 0, null)
        pictures.failures.value = 3
        runCurrent()
        assertSame(pictures.decoded, vm.uiState.value.frame)
        assertEquals(17.0, vm.uiState.value.framesPerSecond)
        assertEquals(3, vm.uiState.value.decodeFailures)

        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        assertEquals(0.0, vm.uiState.value.framesPerSecond, "the rate is zero while there is no session")
        assertSame(pictures.decoded, vm.uiState.value.frame, "the last picture stays up while reconnecting")

        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()
        assertNull(vm.uiState.value.frame, "a new session starts without the old picture")
        assertEquals(0, vm.uiState.value.decodeFailures, "earlier failures do not count against the new session")
        pictures.failures.value = 4
        runCurrent()
        assertEquals(1, vm.uiState.value.decodeFailures)
    }

    @Test
    fun `coming back to the app after the network was lost in the background asks for it`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        vm.onStop(changingConfigurations = false)
        runCurrent()
        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        assertEquals(0, connection.connects)

        vm.onStart()
        runCurrent()

        assertEquals(1, connection.connects)
        assertTrue(vm.uiState.value.keepViewer)
    }

    @Test
    fun `a lost network that needs a permission is not requested and the Connect screen takes over`() = runTest {
        val vm = viewModel()
        connection.permissions = listOf("android.permission.NEARBY_WIFI_DEVICES")
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        connection.state.value = ScopeNetwork.Lost
        runCurrent()

        assertEquals(0, connection.connects, "asking would report PermissionDenied for a prompt the user never saw")
        assertFalse(vm.uiState.value.keepViewer)
    }

    @Test
    fun `a lost network behind a VPN message is not requested and the message stays`() = runTest {
        val vm = viewModel()
        connection.bindBlocked = BlockCause.Vpn
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        assertEquals(BlockCause.Vpn, vm.uiState.value.blocked)

        connection.state.value = ScopeNetwork.Lost
        runCurrent()

        assertEquals(0, connection.connects)
        assertFalse(vm.uiState.value.keepViewer)
    }

    @Test
    fun `a session that could not even be set up is tried again after a pause`() = runTest {
        val vm = viewModel()
        connection.bindFailures = 1
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        assertTrue(vm.uiState.value.session is SessionState.Failed)
        assertEquals(0, sessions.created.size)

        advanceTimeBy(3.seconds)
        runCurrent()

        assertEquals(1, sessions.created.size)
        assertEquals(1, sessions.created[0].starts)
    }

    @Test
    fun `a second tap while the first is still probing is ignored`() = runTest {
        val vm = viewModel()
        connection.permissions = listOf("android.permission.NEARBY_WIFI_DEVICES")
        connection.probeDelay = 300.milliseconds

        val first = async { vm.onConnectTapped() }
        runCurrent()
        val second = async { vm.onConnectTapped() }
        advanceUntilIdle()

        assertEquals(connection.permissions, first.await())
        assertEquals(emptyList(), second.await())
        assertEquals(1, connection.probes)
    }

    @Test
    fun `a frame that does not decode leaves the previous picture up`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        sessions.created[0].frames.emit(frame(1))
        runCurrent()
        assertSame(pictures.decoded, vm.uiState.value.frame)

        pictures.undecodableFrameId = 2
        sessions.created[0].frames.emit(frame(2))
        runCurrent()

        assertSame(pictures.decoded, vm.uiState.value.frame)
    }

    @Test
    fun `the latest JPEG is that of the picture shown, is kept over a frame that does not decode and ends with the session`() =
        runTest {
            val vm = streamingViewModel()
            assertNull(vm.latestJpeg(), "nothing to save before the first frame")

            sessions.created[0].frames.emit(frame(1, jpeg = byteArrayOf(1, 2)))
            runCurrent()
            assertContentEquals(byteArrayOf(1, 2), vm.latestJpeg())
            sessions.created[0].frames.emit(frame(2, jpeg = byteArrayOf(3)))
            runCurrent()
            assertContentEquals(byteArrayOf(3), vm.latestJpeg(), "the newest frame wins")

            pictures.undecodableFrameId = 4
            sessions.created[0].frames.emit(frame(4, jpeg = byteArrayOf(9, 9)))
            runCurrent()
            assertContentEquals(byteArrayOf(3), vm.latestJpeg(), "a frame that is not shown is not the one saved")

            connection.state.value = ScopeNetwork.Lost
            runCurrent()
            assertContentEquals(byteArrayOf(3), vm.latestJpeg(), "the last picture stays up, so it can still be saved")

            connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
            runCurrent()
            assertNull(vm.latestJpeg(), "a new session starts without the old picture")
        }

    @Test
    fun `after the app declined to ask for a lost network a later loss is asked for again once permitted`() = runTest {
        val vm = viewModel()
        connection.permissions = listOf("android.permission.NEARBY_WIFI_DEVICES")
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        assertFalse(vm.uiState.value.keepViewer)

        connection.permissions = emptyList()
        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()
        connection.state.value = ScopeNetwork.Lost
        runCurrent()

        assertTrue(vm.uiState.value.keepViewer)
        assertEquals(1, connection.connects)
    }

    @Test
    fun `opening the app probes after a failed request and not while a request or a loss is pending`() = runTest {
        val vm = viewModel()
        connection.state.value = ScopeNetwork.Unavailable(ScopeNetwork.Reason.NotFound)
        runCurrent()
        vm.onStart()
        runCurrent()
        assertEquals(1, connection.probes)

        listOf(ScopeNetwork.Lost, ScopeNetwork.Searching).forEach {
            connection.state.value = it
            runCurrent()
            vm.onStop(changingConfigurations = false)
            vm.onStart()
            runCurrent()
        }
        assertEquals(1, connection.probes, "no probe while Lost or Searching")
    }

    @Test
    fun `a VPN message does not outlive the network it was about`() = runTest {
        val vm = viewModel()
        connection.bindBlocked = BlockCause.Vpn
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        assertEquals(BlockCause.Vpn, vm.uiState.value.blocked)

        connection.bindBlocked = null
        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()

        assertNull(vm.uiState.value.blocked)
        assertEquals(1, sessions.created.size)
    }

    @Test
    fun `clearing the view model releases the scope's network`() {
        val store = ViewModelStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val vm = ViewerViewModel(
            userLeft = UserLeft(),
            connection = connection,
            sessions = sessions,
            pictures = pictures,
            settingsStore = settingsStore,
            activeNetwork = { null },
            log = { _, _ -> },
            scope = scope,
        )
        val provider = ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = vm as T
            },
        )
        provider[ViewerViewModel::class.java]
        assertEquals(0, connection.releases)

        store.clear()

        assertEquals(1, connection.releases)
        scope.cancel()
    }

    @Test
    fun `stopping twice releases the network once, a minute after the last stop`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        vm.onStop(changingConfigurations = false)
        advanceTimeBy(30.seconds)
        vm.onStop(changingConfigurations = false)

        advanceTimeBy(100.seconds)

        assertEquals(1, connection.releases)
    }

    @Test
    fun `releasing the network after a minute also drops the mock camera network`() = runTest {
        val vm = viewModel()
        vm.cameraHostOverride = "10.0.2.2"
        activeNetwork = FakeNetwork(7)
        vm.onConnectTapped()
        runCurrent()
        assertTrue(vm.uiState.value.network is ScopeNetwork.Connected)

        vm.onStart()
        vm.onStop(changingConfigurations = false)
        advanceTimeBy(61.seconds)

        assertEquals(ScopeNetwork.Idle, vm.uiState.value.network)
    }

    @Test
    fun `the mock camera network wins over the connector's state`() = runTest {
        val vm = viewModel()
        vm.cameraHostOverride = "10.0.2.2"
        activeNetwork = FakeNetwork(7)
        connection.state.value = ScopeNetwork.Lost

        vm.onConnectTapped()
        runCurrent()

        assertTrue(vm.uiState.value.network is ScopeNetwork.Connected)
    }

    private fun TestScope.streamingViewModel(): ViewerViewModel {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        sessions.created[0].state.value = SessionState.Streaming
        runCurrent()
        return vm
    }

    @Test
    fun `the battery reaches the UI state and is gone when its session ends`() = runTest {
        val vm = streamingViewModel()
        assertNull(vm.uiState.value.battery)

        sessions.created[0].battery.value = Battery(percent = 63, charging = true, sensorOk = true)
        runCurrent()
        assertEquals(Battery(63, charging = true, sensorOk = true), vm.uiState.value.battery)

        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        assertNull(vm.uiState.value.battery, "a reading from a session that is over is not kept")

        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()
        assertNull(vm.uiState.value.battery, "a new session starts without the old reading")
    }

    @Test
    fun `the accel of the shown frame reaches the UI state and a frame that does not decode leaves it alone`() = runTest {
        val vm = streamingViewModel()
        assertNull(vm.uiState.value.accel)

        sessions.created[0].frames.emit(frame(1, Accel(1, 2, 3)))
        runCurrent()
        assertEquals(Accel(1, 2, 3), vm.uiState.value.accel)

        pictures.undecodableFrameId = 2
        sessions.created[0].frames.emit(frame(2, Accel(4, 5, 6)))
        runCurrent()
        assertEquals(Accel(1, 2, 3), vm.uiState.value.accel, "the picture on screen is still frame 1")

        sessions.created[0].frames.emit(frame(3, accel = null))
        runCurrent()
        assertNull(vm.uiState.value.accel, "a frame without accel shows no accel, not the previous one")
    }

    @Test
    fun `the accel and the dropped frames are gone when the next session starts`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].frames.emit(frame(1, Accel(1, 2, 3)))
        sessions.created[0].stats.value = SessionStats(20.0, 7, null)
        runCurrent()
        assertEquals(7, vm.uiState.value.framesDropped)

        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        assertEquals(7, vm.uiState.value.framesDropped, "the last count stays while reconnecting")
        assertEquals(Accel(1, 2, 3), vm.uiState.value.accel)

        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()
        assertEquals(0, vm.uiState.value.framesDropped)
        assertNull(vm.uiState.value.accel)
    }

    @Test
    fun `a fresh install shows the default settings`() = runTest {
        val vm = viewModel()
        runCurrent()

        assertEquals(ViewerSettings(), vm.uiState.value.settings)
    }

    @Test
    fun `updating the settings goes through the store and the UI state shows what the store holds`() = runTest {
        val vm = viewModel()
        runCurrent()

        vm.updateSettings { it.copy(circularMask = true, uprightOffsetDegrees = 12.5) }
        runCurrent()

        assertEquals(ViewerSettings(circularMask = true, uprightOffsetDegrees = 12.5), settingsStore.current.value)
        assertEquals(settingsStore.current.value, vm.uiState.value.settings)

        settingsStore.current.value = ViewerSettings(flipRotation = true)
        runCurrent()
        assertEquals(ViewerSettings(flipRotation = true), vm.uiState.value.settings, "a change in the store shows up")
    }

    @Test
    fun `settings that could not be saved are logged and the UI keeps what the store holds`() = runTest {
        val vm = viewModel()
        settingsStore.failUpdates = java.io.IOException("disk full")
        runCurrent()

        vm.updateSettings { it.copy(keepScreenOn = false) }
        runCurrent()

        assertTrue("Saving the settings failed" in logged, "$logged")
        assertTrue(vm.uiState.value.settings.keepScreenOn, "the screen shows the stored value, not the attempt")

        settingsStore.failUpdates = null
        vm.updateSettings { it.copy(keepScreenOn = false) }
        runCurrent()
        assertFalse(vm.uiState.value.settings.keepScreenOn, "the next save works")
    }

    @Test
    fun `a save that is cancelled with the view model is not logged as a failure`() = runTest {
        val own = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val vm = ViewerViewModel(
            userLeft = UserLeft(),
            connection = connection,
            sessions = sessions,
            pictures = pictures,
            settingsStore = settingsStore.apply { updateHangs = true },
            activeNetwork = { null },
            log = { message, _ -> logged += message },
            scope = own,
        )
        vm.updateSettings { it.copy(lightOn = false) }
        runCurrent()

        own.cancel()
        runCurrent()

        assertEquals(emptyList(), logged)
    }

    @Test
    fun `the LED setting is sent once when the session first streams and not before`() = runTest {
        val vm = viewModel()
        settingsStore.current.value = ViewerSettings(lightOn = false)
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        assertEquals(emptyList(), sessions.created[0].ledCalls, "still connecting")

        sessions.created[0].state.value = SessionState.Streaming
        runCurrent()

        assertEquals(listOf(false), sessions.created[0].ledCalls)
    }

    @Test
    fun `the LED is sent on when the setting is on, which is the default`() = runTest {
        streamingViewModel()

        assertEquals(listOf(true), sessions.created[0].ledCalls)
    }

    @Test
    fun `a change of the light setting while streaming is sent and an unchanged one is not`() = runTest {
        val vm = streamingViewModel()

        vm.updateSettings { it.copy(lightOn = false) }
        runCurrent()
        vm.updateSettings { it.copy(circularMask = true) }
        runCurrent()
        vm.updateSettings { it.copy(lightOn = false) }
        runCurrent()
        vm.updateSettings { it.copy(lightOn = true) }
        runCurrent()

        assertEquals(listOf(true, false, true), sessions.created[0].ledCalls)
    }

    @Test
    fun `every return to streaming sends the LED setting again even when it is unchanged`() = runTest {
        val vm = streamingViewModel()
        val session = sessions.created[0]
        vm.updateSettings { it.copy(lightOn = false) }
        runCurrent()
        assertEquals(listOf(true, false), session.ledCalls)

        session.state.value = SessionState.Reconnecting
        runCurrent()
        session.state.value = SessionState.Streaming
        runCurrent()
        assertEquals(listOf(true, false, false), session.ledCalls, "a scope that restarted has its LED on again")

        session.state.value = SessionState.Failed("network unavailable")
        runCurrent()
        session.state.value = SessionState.Streaming
        runCurrent()
        assertEquals(listOf(true, false, false, false), session.ledCalls)
    }

    @Test
    fun `a light change made while reconnecting is sent when the session streams again`() = runTest {
        val vm = streamingViewModel()
        val session = sessions.created[0]
        session.state.value = SessionState.Reconnecting
        runCurrent()

        vm.updateSettings { it.copy(lightOn = false) }
        runCurrent()
        assertEquals(listOf(true), session.ledCalls, "nothing is sent into a session that is not streaming")

        session.state.value = SessionState.Streaming
        runCurrent()
        assertEquals(listOf(true, false), session.ledCalls)
    }

    @Test
    fun `every new session sends the LED setting again`() = runTest {
        streamingViewModel()

        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()
        sessions.created[1].state.value = SessionState.Streaming
        runCurrent()

        assertEquals(listOf(true), sessions.created[1].ledCalls)
    }

    @Test
    fun `an LED command the scope did not acknowledge is logged, the session goes on and the next streaming tries again`() =
        runTest {
            val vm = viewModel()
            connection.state.value = SCOPE_WIFI
            vm.onStart()
            runCurrent()
            val session = sessions.created[0]
            session.ledAcknowledged = false
            session.state.value = SessionState.Streaming
            runCurrent()

            assertEquals(listOf(true), session.ledCalls)
            assertTrue("The scope did not acknowledge the LED setting" in logged, "$logged")
            assertEquals(0, session.stops)
            assertEquals(SessionState.Streaming, vm.uiState.value.session)

            session.ledAcknowledged = true
            session.state.value = SessionState.Reconnecting
            runCurrent()
            session.state.value = SessionState.Streaming
            runCurrent()
            assertEquals(listOf(true, true), session.ledCalls)

            vm.updateSettings { it.copy(lightOn = false) }
            runCurrent()
            assertEquals(listOf(true, true, false), session.ledCalls, "later changes still go out")
        }

    @Test
    fun `an exception from the LED command is logged and neither ends the session nor stops later changes`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        val session = sessions.created[0]
        session.ledFailure = IllegalStateException("socket closed")
        session.state.value = SessionState.Streaming
        runCurrent()

        assertTrue("Setting the scope's LED failed" in logged, "$logged")
        assertEquals(0, session.stops)
        assertEquals(SessionState.Streaming, vm.uiState.value.session)
        assertEquals(1, sessions.created.size)

        session.ledFailure = null
        vm.updateSettings { it.copy(lightOn = false) }
        runCurrent()
        assertEquals(listOf(true, false), session.ledCalls)
    }

    @Test
    fun `stopping the session while an LED command waits for its reply is not logged as a failure`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        val session = sessions.created[0]
        session.ledHangs = true
        session.state.value = SessionState.Streaming
        runCurrent()
        assertEquals(listOf(true), session.ledCalls)

        vm.onStop(changingConfigurations = false)
        runCurrent()

        assertEquals(1, session.stops)
        assertEquals(emptyList(), logged)
    }

    @Test
    fun `an unexpected error inside the session fails the session and not the app`() {
        val uncaught = mutableListOf<Throwable>()
        val logged = mutableListOf<String>()
        val handler = CoroutineExceptionHandler { _, e -> uncaught += e }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + handler)
        val boom = SocketFactory { throw IllegalStateException("boom") }
        val vm = ViewerViewModel(
            userLeft = UserLeft(),
            connection = connection.apply { state.value = SCOPE_WIFI },
            sessions = { _, address, sessionScope ->
                ScopeViewerSession(ScopeSession(SessionConfig(address = address), boom, sessionScope))
            },
            pictures = pictures,
            settingsStore = settingsStore,
            activeNetwork = { null },
            log = { message, _ -> logged += message },
            scope = scope,
            retryAfterFailure = 3600.seconds,
        )
        try {
            vm.onStart()
            val failed = runBlocking {
                withTimeout(10.seconds) { vm.uiState.first { it.session is SessionState.Failed } }
            }
            assertTrue((failed.session as SessionState.Failed).reason.contains("unexpected error"))
            assertEquals(emptyList(), uncaught)
            assertTrue("The scope session failed" in logged, "$logged")
        } finally {
            scope.cancel()
        }
    }

    private fun ViewerUiState.screen() = screenFor(network, blocked, keepViewer, stillOnScopeWifi, reconnectBlocked)

    @Test
    fun `leaving the viewer stops the session, releases the network and shows the idle Connect screen`() = runTest {
        connection.releaseGoesIdle = true
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        assertEquals(ScreenChoice.Viewer, vm.uiState.value.screen())

        vm.leaveViewer()
        runCurrent()

        assertEquals(1, connection.releases)
        assertEquals(1, sessions.created[0].stops)
        assertEquals(ScreenChoice.Connect(ConnectMessage.Idle), vm.uiState.value.screen())
    }

    @Test
    fun `a network lost after leaving does not bring the viewer back or ask for the network`() = runTest {
        connection.releaseGoesIdle = true
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        vm.leaveViewer()
        runCurrent()

        connection.state.value = ScopeNetwork.Lost
        advanceTimeBy(120.seconds)

        assertEquals(0, connection.connects, "no reconnect after the user left")
        assertEquals(1, sessions.created.size, "no new session either")
        assertFalse(vm.uiState.value.keepViewer)
        assertEquals(ScreenChoice.Connect(ConnectMessage.Lost), vm.uiState.value.screen())
    }

    @Test
    fun `after leaving, Connect starts a fresh session with no picture or battery from the last one`() = runTest {
        connection.releaseGoesIdle = true
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        sessions.created[0].battery.value = Battery(40, charging = false, sensorOk = true)
        sessions.created[0].frames.emit(frame(1))
        runCurrent()
        assertTrue(vm.uiState.value.frame != null)
        vm.leaveViewer()
        runCurrent()

        connection.scopeOnCurrentWifi = true
        vm.onConnectTapped()
        runCurrent()

        assertEquals(2, sessions.created.size)
        assertEquals(1, sessions.created[1].starts)
        assertNull(vm.uiState.value.frame)
        assertNull(vm.uiState.value.battery)
        assertEquals(ScreenChoice.Viewer, vm.uiState.value.screen())
    }

    @Test
    fun `leaving the mock camera's viewer drops its network too`() = runTest {
        connection.releaseGoesIdle = true
        val vm = viewModel()
        vm.cameraHostOverride = "10.0.2.2"
        activeNetwork = FakeNetwork(7)
        vm.onStart()
        vm.onConnectTapped()
        runCurrent()
        assertEquals(ScreenChoice.Viewer, vm.uiState.value.screen())

        vm.leaveViewer()
        runCurrent()

        assertEquals(ScreenChoice.Connect(ConnectMessage.Idle), vm.uiState.value.screen())
        assertEquals(1, sessions.created[0].stops)
    }

    /** Lets [duration] of virtual time pass and runs what is due at the end of it. */
    private fun TestScope.passTime(duration: kotlin.time.Duration) {
        advanceTimeBy(duration)
        runCurrent()
    }

    @Test
    fun `a stream that stays up is never lost`() = runTest {
        val vm = streamingViewModel()

        passTime(120.seconds)

        assertFalse(vm.uiState.value.connectionLost)
    }

    @Test
    fun `reconnecting turns to lost after 30 seconds and not before`() = runTest {
        val vm = streamingViewModel()

        sessions.created[0].state.value = SessionState.Reconnecting
        passTime(30.seconds - 1.milliseconds)
        assertFalse(vm.uiState.value.connectionLost, "29.999 seconds in")

        passTime(1.milliseconds)
        assertTrue(vm.uiState.value.connectionLost, "30 seconds in")
    }

    @Test
    fun `a lost network counts as reconnecting for the same 30 seconds`() = runTest {
        val vm = streamingViewModel()

        connection.state.value = ScopeNetwork.Lost
        passTime(29.seconds)
        assertFalse(vm.uiState.value.connectionLost)

        passTime(1.seconds)
        assertTrue(vm.uiState.value.connectionLost)
    }

    @Test
    fun `the 30 seconds run on through a failed session that is started again`() = runTest {
        val vm = streamingViewModel()
        val session = sessions.created[0]

        session.state.value = SessionState.Reconnecting
        passTime(20.seconds)
        session.state.value = SessionState.Failed("no frames")
        passTime(5.seconds)
        session.state.value = SessionState.Connecting
        passTime(5.seconds)

        assertTrue(vm.uiState.value.connectionLost, "30 seconds after the first drop, whatever the states in between")
    }

    @Test
    fun `frames coming back clear lost at once`() = runTest {
        val vm = streamingViewModel()
        val session = sessions.created[0]
        session.state.value = SessionState.Reconnecting
        passTime(45.seconds)
        assertTrue(vm.uiState.value.connectionLost)

        session.state.value = SessionState.Streaming
        runCurrent()

        assertFalse(vm.uiState.value.connectionLost)
    }

    @Test
    fun `frames coming back before 30 seconds reset the timer, and a second outage starts a fresh 30`() = runTest {
        val vm = streamingViewModel()
        val session = sessions.created[0]
        session.state.value = SessionState.Reconnecting
        passTime(25.seconds)

        session.state.value = SessionState.Streaming
        passTime(10.seconds)
        session.state.value = SessionState.Reconnecting
        passTime(29.seconds)
        assertFalse(vm.uiState.value.connectionLost, "29 seconds into the second outage, 64 since the first drop")

        passTime(1.seconds)
        assertTrue(vm.uiState.value.connectionLost)
    }

    @Test
    fun `a second outage after a lost one needs a full 30 seconds again`() = runTest {
        val vm = streamingViewModel()
        val session = sessions.created[0]
        session.state.value = SessionState.Reconnecting
        passTime(40.seconds)
        session.state.value = SessionState.Streaming
        runCurrent()

        session.state.value = SessionState.Reconnecting
        passTime(29.seconds)

        assertFalse(vm.uiState.value.connectionLost)
    }

    @Test
    fun `a link that is not running is not lost`() = runTest {
        val vm = viewModel()

        passTime(120.seconds)

        assertFalse(vm.uiState.value.connectionLost, "nothing was ever started")
    }

    @Test
    fun `the 30 seconds run on when the scope's Wi-Fi is lost and rejoined during the outage`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].state.value = SessionState.Reconnecting
        passTime(20.seconds)

        connection.state.value = ScopeNetwork.Lost
        passTime(2.seconds)
        connection.state.value = ScopeNetwork.Searching
        passTime(2.seconds)
        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        passTime(6.seconds - 1.milliseconds)
        assertEquals(2, sessions.created.size, "the rejoined network got its own session")
        assertFalse(vm.uiState.value.connectionLost, "29.999 seconds after the first drop")

        passTime(1.milliseconds)
        assertTrue(vm.uiState.value.connectionLost, "30 seconds after the first drop, not after the rejoin")
    }

    @Test
    fun `a rejoin that streams again ends the outage`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].state.value = SessionState.Reconnecting
        passTime(20.seconds)
        connection.state.value = ScopeNetwork.Lost
        passTime(2.seconds)
        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()
        sessions.created[1].state.value = SessionState.Streaming
        passTime(60.seconds)

        assertFalse(vm.uiState.value.connectionLost)
    }

    @Test
    fun `leaving the app during an outage ends it, and coming back starts a fresh 30 seconds`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].state.value = SessionState.Reconnecting
        passTime(20.seconds)

        vm.onStop(changingConfigurations = false)
        passTime(1.seconds)
        vm.onStart()
        passTime(10.seconds)
        assertFalse(vm.uiState.value.connectionLost, "31 seconds after the first drop, 10 after coming back")

        passTime(20.seconds)
        assertTrue(vm.uiState.value.connectionLost)
    }

    @Test
    fun `the network being given up ends the outage, and a later connect starts a fresh 30 seconds`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].state.value = SessionState.Reconnecting
        passTime(20.seconds)

        connection.state.value = ScopeNetwork.Idle
        passTime(1.seconds)
        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        passTime(24.seconds)
        assertFalse(vm.uiState.value.connectionLost, "45 seconds after the first drop, 24 after the new connect")

        passTime(6.seconds)
        assertTrue(vm.uiState.value.connectionLost)
    }

    @Test
    fun `a VPN that blocks the sockets is not a lost connection`() = runTest {
        val vm = viewModel()
        connection.bindBlocked = BlockCause.Vpn
        connection.state.value = SCOPE_WIFI
        vm.onStart()

        passTime(60.seconds)

        assertEquals(BlockCause.Vpn, vm.uiState.value.blocked)
        assertFalse(vm.uiState.value.connectionLost, "the Connect screen is up, not the viewer")
    }

    @Test
    fun `a network lost that needs a permission the user was never asked for is not a lost connection`() = runTest {
        val vm = streamingViewModel()
        connection.permissions = listOf("android.permission.NEARBY_WIFI_DEVICES")

        connection.state.value = ScopeNetwork.Lost
        passTime(60.seconds)

        assertFalse(vm.uiState.value.keepViewer, "the viewer steps aside")
        assertFalse(vm.uiState.value.connectionLost)
    }

    @Test
    fun `a picture turns stale 2 seconds after the newest one while the session still says streaming`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].frames.emit(frame(1))
        runCurrent()
        assertFalse(vm.uiState.value.frameStale)

        passTime(2.seconds - 1.milliseconds)
        assertFalse(vm.uiState.value.frameStale, "1.999 seconds after the picture")
        assertEquals(SessionState.Streaming, vm.uiState.value.session)

        passTime(1.milliseconds)
        assertTrue(vm.uiState.value.frameStale, "2 seconds after the picture")
    }

    @Test
    fun `each new picture clears the stale flag and restarts the 2 seconds`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].frames.emit(frame(1))
        runCurrent()
        passTime(1500.milliseconds)

        sessions.created[0].frames.emit(frame(2))
        passTime(1999.milliseconds)
        assertFalse(vm.uiState.value.frameStale, "3.499 seconds in, 1.999 after the newest picture")

        passTime(1.milliseconds)
        assertTrue(vm.uiState.value.frameStale)

        sessions.created[0].frames.emit(frame(3))
        runCurrent()
        assertFalse(vm.uiState.value.frameStale, "a picture after a silence clears it at once")
    }

    @Test
    fun `a frame that does not decode does not count as a new picture`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].frames.emit(frame(1))
        runCurrent()
        passTime(1.seconds)

        pictures.undecodableFrameId = 2
        sessions.created[0].frames.emit(frame(2))
        passTime(1.seconds)

        assertTrue(vm.uiState.value.frameStale, "2 seconds after the last picture that was shown")
    }

    @Test
    fun `numbers that change between pictures do not refresh a stale picture`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].frames.emit(frame(1))
        runCurrent()
        passTime(1.seconds)

        sessions.created[0].stats.value = SessionStats(15.0, 2, null)
        passTime(1.seconds)

        assertTrue(vm.uiState.value.frameStale, "the frame rate is not a picture")
    }

    @Test
    fun `the picture is current at the instant the state changes, with no screen redraw needed`() = runTest {
        val vm = streamingViewModel()
        val session = sessions.created[0]
        session.frames.emit(frame(1))
        runCurrent()
        assertTrue(vm.isPictureCurrent())

        passTime(2.seconds)
        assertFalse(vm.isPictureCurrent(), "stale as soon as the 2 seconds are up")

        session.frames.emit(frame(2))
        runCurrent()
        assertTrue(vm.isPictureCurrent())

        session.state.value = SessionState.Reconnecting
        runCurrent()
        assertFalse(vm.isPictureCurrent(), "the link is no longer streaming")
    }

    private fun ViewerUiState.quality() = connectionQuality(network, session, connectionLost, frameStale)

    @Test
    fun `the status follows a stale picture while the session still says streaming, and returns to live with frames`() =
        runTest {
            val vm = streamingViewModel()
            sessions.created[0].frames.emit(frame(1))
            runCurrent()
            assertEquals(ConnectionQuality.Streaming, vm.uiState.value.quality())

            passTime(2.seconds)
            assertEquals(SessionState.Streaming, vm.uiState.value.session, "the session has not noticed yet")
            assertEquals(ConnectionQuality.Reconnecting, vm.uiState.value.quality())

            sessions.created[0].frames.emit(frame(2))
            runCurrent()
            assertEquals(ConnectionQuality.Streaming, vm.uiState.value.quality())
        }

    @Test
    fun `the 30 seconds of connection lost start at the stale point when the camera goes quiet`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].frames.emit(frame(1))
        runCurrent()

        passTime(2.seconds + 30.seconds - 1.milliseconds)
        assertFalse(vm.uiState.value.connectionLost, "29.999 seconds after the picture turned stale")

        passTime(1.milliseconds)
        assertTrue(vm.uiState.value.connectionLost, "30 seconds after the picture turned stale")
        assertEquals(ConnectionQuality.Lost, vm.uiState.value.quality())
    }

    @Test
    fun `the stale point and the session noticing are one outage, not two`() = runTest {
        val vm = streamingViewModel()
        sessions.created[0].frames.emit(frame(1))
        runCurrent()
        passTime(10.seconds)
        sessions.created[0].state.value = SessionState.Reconnecting

        passTime(22.seconds - 1.milliseconds)
        assertFalse(vm.uiState.value.connectionLost, "31.999 seconds after the picture")
        passTime(1.milliseconds)
        assertTrue(vm.uiState.value.connectionLost, "32 seconds after the picture, 30 after it turned stale")
    }

    @Test
    fun `a streaming session that never showed a picture is neither stale nor lost`() = runTest {
        val vm = streamingViewModel()

        passTime(120.seconds)

        assertFalse(vm.uiState.value.frameStale)
        assertFalse(vm.uiState.value.connectionLost)
    }

    /** The phone is on the scope's Wi-Fi from Android's settings, the viewer is up, and the user presses Back. */
    private fun TestScope.leftWhileOnSettingsWifi(): ViewerViewModel {
        connection.releaseGoesIdle = true
        connection.scopeOnCurrentWifi = true
        val vm = viewModel()
        vm.onStart()
        runCurrent()
        assertEquals(ScreenChoice.Viewer, vm.uiState.value.screen(), "the cold launch uses the scope's Wi-Fi")
        vm.leaveViewer()
        passTime(SCOPE_WIFI_SETTLE + 100.milliseconds)
        return vm
    }

    @Test
    fun `after Back the viewer does not return when the screen goes off and on while still on the scope's Wi-Fi`() =
        runTest {
            val vm = leftWhileOnSettingsWifi()
            val probes = connection.probes

            vm.onStop(changingConfigurations = false)
            advanceTimeBy(5.seconds)
            vm.onStart()
            runCurrent()
            vm.onStop(changingConfigurations = false)
            vm.onStart()
            advanceTimeBy(120.seconds)

            assertEquals(probes, connection.probes, "no taking of the scope's Wi-Fi without a tap")
            assertEquals(1, sessions.created.size)
            assertEquals(ScreenChoice.Connect(ConnectMessage.StillOnScopeWifi), vm.uiState.value.screen())
        }

    @Test
    fun `Connect after Back takes the scope's Wi-Fi again, and the next start does too`() = runTest {
        val vm = leftWhileOnSettingsWifi()

        vm.onConnectTapped()
        runCurrent()
        assertEquals(ScreenChoice.Viewer, vm.uiState.value.screen())
        assertFalse(vm.uiState.value.stillOnScopeWifi)
        assertEquals(2, sessions.created.size)

        // The tap cleared the user's choice: with the network dropped, the next start is the usual cold start.
        connection.state.value = ScopeNetwork.Idle
        runCurrent()
        val probes = connection.probes
        vm.onStop(changingConfigurations = false)
        vm.onStart()
        runCurrent()
        assertEquals(probes + 1, connection.probes)
        assertEquals(ScreenChoice.Viewer, vm.uiState.value.screen())
    }

    @Test
    fun `leaving the scope's Wi-Fi in settings after Back clears the notice at the next start`() = runTest {
        val vm = leftWhileOnSettingsWifi()
        assertTrue(vm.uiState.value.stillOnScopeWifi)

        connection.scopeOnCurrentWifi = false
        vm.onStop(changingConfigurations = false)
        vm.onStart()
        passTime(SCOPE_WIFI_RECHECK)

        assertFalse(vm.uiState.value.stillOnScopeWifi)
        assertEquals(ScreenChoice.Connect(ConnectMessage.Idle), vm.uiState.value.screen())
    }

    @Test
    fun `after Back with the phone no longer on the scope's Wi-Fi the Connect screen is the plain idle one`() = runTest {
        connection.releaseGoesIdle = true
        connection.scopeOnCurrentWifi = true
        val vm = viewModel()
        vm.onStart()
        runCurrent()
        connection.scopeOnCurrentWifi = false

        vm.leaveViewer()
        runCurrent()

        assertEquals(ScreenChoice.Connect(ConnectMessage.Idle), vm.uiState.value.screen())
    }

    @Test
    fun `a Connect tap that lands while the Wi-Fi check is in flight is not undone by its answer`() = runTest {
        connection.releaseGoesIdle = true
        connection.scopeOnCurrentWifi = true
        connection.scopeCheckDelay = 200.milliseconds
        val vm = viewModel()
        vm.onStart()
        runCurrent()
        vm.leaveViewer()
        passTime(SCOPE_WIFI_SETTLE + 100.milliseconds)
        assertEquals(1, connection.scopeChecks, "the check is on its way")

        vm.onConnectTapped()
        passTime(10.seconds)

        assertFalse(vm.uiState.value.stillOnScopeWifi)
        assertEquals(1, connection.scopeChecks, "and nothing asks again once Connect was tapped")
    }

    @Test
    fun `the notice waits for the settle time and is never shown for a network that goes away by itself`() = runTest {
        connection.releaseGoesIdle = true
        connection.scopeOnCurrentWifi = true
        val vm = viewModel()
        vm.onStart()
        runCurrent()
        vm.leaveViewer()
        passTime(SCOPE_WIFI_SETTLE - 100.milliseconds)
        assertEquals(0, connection.scopeChecks, "the network the app asked for may still be going")
        assertFalse(vm.uiState.value.stillOnScopeWifi)

        connection.scopeOnCurrentWifi = false
        passTime(10.seconds)

        assertFalse(vm.uiState.value.stillOnScopeWifi)
        assertEquals(2, connection.scopeChecks, "two noes in a row end the asking")
    }

    @Test
    fun `the notice clears by itself when the phone leaves the scope's Wi-Fi while the app stays in front`() = runTest {
        val vm = leftWhileOnSettingsWifi()
        assertTrue(vm.uiState.value.stillOnScopeWifi)

        passTime(SCOPE_WIFI_RECHECK * 3)
        assertTrue(vm.uiState.value.stillOnScopeWifi, "still on it, still told so")

        connection.scopeOnCurrentWifi = false
        passTime(SCOPE_WIFI_RECHECK)
        assertTrue(vm.uiState.value.stillOnScopeWifi, "one miss does not clear it")
        passTime(SCOPE_WIFI_RECHECK)

        assertFalse(vm.uiState.value.stillOnScopeWifi)
        assertEquals(ScreenChoice.Connect(ConnectMessage.Idle), vm.uiState.value.screen())
    }

    @Test
    fun `a miss between answers that say yes does not clear the notice, and the count starts again`() = runTest {
        val vm = leftWhileOnSettingsWifi()

        connection.scopeOnCurrentWifi = false
        passTime(SCOPE_WIFI_RECHECK)
        connection.scopeOnCurrentWifi = true
        passTime(SCOPE_WIFI_RECHECK)
        connection.scopeOnCurrentWifi = false
        passTime(SCOPE_WIFI_RECHECK)
        assertTrue(vm.uiState.value.stillOnScopeWifi, "two misses, but not in a row")

        passTime(SCOPE_WIFI_RECHECK)
        assertFalse(vm.uiState.value.stillOnScopeWifi)
    }

    @Test
    fun `a first answer that misses does not hide the notice for good`() = runTest {
        connection.releaseGoesIdle = true
        connection.scopeOnCurrentWifi = false
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        vm.leaveViewer()
        passTime(SCOPE_WIFI_SETTLE + 100.milliseconds)

        connection.scopeOnCurrentWifi = true
        passTime(SCOPE_WIFI_RECHECK)

        assertTrue(vm.uiState.value.stillOnScopeWifi)
    }

    @Test
    fun `the Wi-Fi is not asked about while the app is off screen`() = runTest {
        val vm = leftWhileOnSettingsWifi()

        vm.onStop(changingConfigurations = false)
        val checks = connection.scopeChecks
        passTime(60.seconds)

        assertEquals(checks, connection.scopeChecks)
    }

    @Test
    fun `a failing Wi-Fi check is logged and the notice stays off`() = runTest {
        connection.releaseGoesIdle = true
        connection.scopeOnCurrentWifi = true
        connection.scopeCheckFailure = java.net.SocketException("bind failed")
        val vm = viewModel()
        vm.onStart()
        runCurrent()

        vm.leaveViewer()
        passTime(10.seconds)

        assertFalse(vm.uiState.value.stillOnScopeWifi)
        assertTrue("Looking for the scope on the current Wi-Fi failed" in logged, "$logged")
        assertEquals(2, connection.scopeChecks)
    }

    @Test
    fun `leaving the mock camera's viewer never asks whether the phone is on the scope's Wi-Fi`() = runTest {
        connection.releaseGoesIdle = true
        connection.scopeOnCurrentWifi = true
        val vm = viewModel()
        vm.cameraHostOverride = "10.0.2.2"
        activeNetwork = FakeNetwork(7)
        vm.onStart()
        vm.onConnectTapped()
        runCurrent()

        vm.leaveViewer()
        passTime(30.seconds)

        assertEquals(0, connection.scopeChecks, "the mock host is not the scope")
        assertEquals(ScreenChoice.Connect(ConnectMessage.Idle), vm.uiState.value.screen())
    }

    @Test
    fun `a restart without a stop does not leave two Wi-Fi checks running`() = runTest {
        val vm = leftWhileOnSettingsWifi()
        val checks = connection.scopeChecks

        vm.onStop(changingConfigurations = true)
        vm.onStart()
        passTime(SCOPE_WIFI_RECHECK)

        assertEquals(checks + 2, connection.scopeChecks, "one at the start, one a recheck later")
    }

    @Test
    fun `the user's Back outlives the view model, as when the activity was finished and the process lived on`() = runTest {
        connection.releaseGoesIdle = true
        connection.scopeOnCurrentWifi = true
        val userLeft = UserLeft()
        val first = viewModel(userLeft)
        first.onStart()
        runCurrent()
        first.leaveViewer()
        first.onStop(changingConfigurations = false)
        val probes = connection.probes

        val second = viewModel(userLeft)
        second.onStart()
        passTime(SCOPE_WIFI_RECHECK)

        assertEquals(probes, connection.probes, "the new view model does not take the scope's Wi-Fi")
        assertEquals(ScreenChoice.Connect(ConnectMessage.StillOnScopeWifi), second.uiState.value.screen())
        assertEquals(1, sessions.created.size)
    }

    @Test
    fun `a lost network that needs a permission nobody asked for says connection lost, not reconnecting`() = runTest {
        val vm = streamingViewModel()
        connection.permissions = listOf("android.permission.NEARBY_WIFI_DEVICES")
        connection.reconnectLive = false

        connection.state.value = ScopeNetwork.Lost
        runCurrent()

        assertTrue(vm.uiState.value.reconnectBlocked)
        assertEquals(ScreenChoice.Connect(ConnectMessage.Lost), vm.uiState.value.screen())
    }

    @Test
    fun `a lost network behind a VPN says reconnecting while the request is live, and connection lost when it is not`() =
        runTest {
            connection.bindBlocked = BlockCause.Vpn
            val vm = viewModel()
            connection.state.value = SCOPE_WIFI
            vm.onStart()
            runCurrent()
            assertEquals(BlockCause.Vpn, vm.uiState.value.blocked)

            connection.state.value = ScopeNetwork.Lost
            runCurrent()
            assertEquals(ScreenChoice.Connect(ConnectMessage.Reconnecting), vm.uiState.value.screen(), "it is retrying")

            connection.reconnectLive = false
            connection.state.value = ScopeNetwork.Idle
            runCurrent()
            connection.state.value = ScopeNetwork.Lost
            runCurrent()
            assertEquals(ScreenChoice.Connect(ConnectMessage.Lost), vm.uiState.value.screen(), "nothing is retrying")
        }

    @Test
    fun `Wi-Fi coming back after being off shows reconnecting while the app asks for the network by itself`() = runTest {
        val vm = streamingViewModel()
        connection.state.value = ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff)
        runCurrent()
        assertEquals(ScreenChoice.Connect(ConnectMessage.WifiOff), vm.uiState.value.screen())

        connection.state.value = ScopeNetwork.Lost
        runCurrent()

        assertFalse(vm.uiState.value.reconnectBlocked)
        assertEquals(ScreenChoice.Connect(ConnectMessage.Reconnecting), vm.uiState.value.screen())
    }

    @Test
    fun `Try again on the Reconnecting page uses a scope Wi-Fi the user joined meanwhile`() = runTest {
        val vm = streamingViewModel()
        connection.state.value = ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff)
        runCurrent()
        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        assertEquals(ScreenChoice.Connect(ConnectMessage.Reconnecting), vm.uiState.value.screen())
        val probes = connection.probes
        connection.scopeOnCurrentWifi = true

        vm.onConnectTapped()
        runCurrent()

        assertEquals(probes + 1, connection.probes)
        assertEquals(ScreenChoice.Viewer, vm.uiState.value.screen())
    }

    @Test
    fun `Try again with no scope Wi-Fi asks for the lost network again at once, and only then`() = runTest {
        val vm = streamingViewModel()
        connection.state.value = ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff)
        runCurrent()
        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        val connects = connection.connects

        vm.onConnectTapped()

        assertEquals(1, connection.retries)
        assertEquals(connects, connection.connects, "the reconnect is live, so no second request is started")
    }

    @Test
    fun `Try again does not retry when a scope Wi-Fi was found or nothing is being retried`() = runTest {
        val vm = streamingViewModel()
        connection.state.value = ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff)
        runCurrent()
        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        connection.scopeOnCurrentWifi = true
        vm.onConnectTapped()
        assertEquals(0, connection.retries, "the probe found the scope")

        connection.scopeOnCurrentWifi = false
        connection.reconnectLive = false
        connection.state.value = ScopeNetwork.Idle
        runCurrent()
        val connects = connection.connects
        vm.onConnectTapped()
        assertEquals(0, connection.retries)
        assertEquals(connects + 1, connection.connects, "a normal connect")
    }

    private fun low(percent: Int, charging: Boolean = false) = Battery(percent, charging, sensorOk = true)

    private fun TestScope.collectWarnings(vm: ViewerViewModel): List<Int> {
        val warnings = mutableListOf<Int>()
        backgroundScope.launch { vm.lowBattery.collect { warnings += it } }
        runCurrent()
        return warnings
    }

    @Test
    fun `the low-battery warning comes once while the scope stays low, in the same session`() = runTest {
        val vm = streamingViewModel()
        val warnings = collectWarnings(vm)

        listOf(20, 19, 18).forEach {
            sessions.created[0].battery.value = low(it)
            runCurrent()
        }

        assertEquals(listOf(20), warnings)
    }

    @Test
    fun `a reconnect with a new session does not bring the warning back, and the old reading is dropped`() = runTest {
        val vm = streamingViewModel()
        val warnings = collectWarnings(vm)
        sessions.created[0].battery.value = low(15)
        runCurrent()

        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        assertNull(vm.uiState.value.battery, "the old session's reading is not kept")
        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()
        sessions.created[1].battery.value = low(15)
        runCurrent()

        assertEquals(listOf(15), warnings)
    }

    @Test
    fun `the warning comes back after a Connect tap`() = runTest {
        val vm = streamingViewModel()
        val warnings = collectWarnings(vm)
        sessions.created[0].battery.value = low(15)
        runCurrent()

        vm.onConnectTapped()
        runCurrent()
        sessions.created[1].battery.value = low(15)
        runCurrent()

        assertEquals(listOf(15, 15), warnings)
    }

    @Test
    fun `the warning comes back after the level recovered, and a new view model starts armed`() = runTest {
        val vm = streamingViewModel()
        val warnings = collectWarnings(vm)

        listOf(low(15), low(30), low(15)).forEach {
            sessions.created[0].battery.value = it
            runCurrent()
        }
        assertEquals(listOf(15, 15), warnings)

        val fresh = viewModel()
        val freshWarnings = collectWarnings(fresh)
        fresh.onStart()
        connection.state.value = ScopeNetwork.Connected(FakeNetwork(3), "Suear-1234")
        runCurrent()
        sessions.created.last().battery.value = low(10)
        runCurrent()
        assertEquals(listOf(10), freshWarnings, "a cold start is a connect")
    }

    @Test
    fun `no warning for a charging scope or a reading above the limit`() = runTest {
        val vm = streamingViewModel()
        val warnings = collectWarnings(vm)

        listOf(low(10, charging = true), low(21)).forEach {
            sessions.created[0].battery.value = it
            runCurrent()
        }

        assertEquals(emptyList(), warnings)
    }
}

/** Android's side of [ScopeLink], recording what the link registers and letting a test deliver the callbacks. */
private class RecordingPlatform : WifiPlatform<Network> {
    var wifiEnabled = true
    var stored: KnownScope? = null
    var failNextRequest: RuntimeException? = null

    class Request(val events: LinkEvents<Network>) : Registration {
        var cancelled = false

        override fun cancel() {
            require(!cancelled) { "callback was not registered" }
            cancelled = true
        }
    }

    class Timer(private val action: () -> Unit) : Registration {
        var cancelled = false

        override fun cancel() {
            cancelled = true
        }

        fun fire() {
            if (!cancelled) action()
        }
    }

    val requests = mutableListOf<Request>()
    val timers = mutableListOf<Timer>()
    val live get() = requests.filter { !it.cancelled }

    override fun currentWifi(): CurrentWifi<Network>? = null

    override fun isWifiEnabled() = wifiEnabled

    override fun isGranted(permission: String) = true

    override fun requestScope(
        events: LinkEvents<Network>,
        exact: ScopeAccessPoint?,
        giveUpAfter: kotlin.time.Duration?,
    ): Request {
        failNextRequest?.let {
            failNextRequest = null
            throw it
        }
        return Request(events).also { requests += it }
    }

    override fun holdWifi(events: LinkEvents<Network>) = Request(events).also { requests += it }

    override fun identify(network: Network, onIdentified: (ScopeAccessPoint) -> Unit) = Unit

    override fun schedule(delay: kotlin.time.Duration, action: () -> Unit) = Timer(action).also { timers += it }

    override fun loadKnownScope() = stored

    override fun saveKnownScope(scope: KnownScope?) {
        stored = scope
    }
}

/** The real [ScopeLink] behind the view model's port, as [dev.aldis.endope.wifi.WifiConnector] puts it. */
private class LinkConnection(platform: WifiPlatform<Network>) : ScopeConnection {
    private val _state = MutableStateFlow<ScopeNetwork>(ScopeNetwork.Idle)
    override val state: StateFlow<ScopeNetwork> = _state
    private val link = ScopeLink(platform, sdkInt = 36) { change: LinkState<Network> -> _state.value = change.toScopeNetwork() }

    override fun missingPermissions() = link.missingPermissions()

    override val isReconnecting get() = link.isReconnecting

    override fun retryReconnect() = link.retryNow()

    override fun connect() = link.connect()

    override fun release() = link.release()

    override suspend fun useCurrentWifiIfScope(address: CameraAddress) = false

    override suspend fun isCurrentWifiScope(address: CameraAddress) = false

    override fun blockedBy(network: Network): BlockCause? = null

    override fun blockCause() = BlockCause.Unknown
}

class ViewerWithRealLinkTest {
    @Test
    fun `Wi-Fi off and on twice keeps the reconnect re-arming and the viewer returns when the scope does`() {
        val platform = RecordingPlatform()
        platform.stored = KnownScope(ScopeAccessPoint("Suear-1b0b", "44:73:07:27:a1:9f"), approved = true, confirmed = true)
        val sessions = FakeSessions()
        // Unconfined, like Main.immediate on the main thread where WifiConnector delivers its callbacks: the view
        // model reacts inside the link's own state change.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val connection = LinkConnection(platform)
        val vm = ViewerViewModel(
            userLeft = UserLeft(),
            connection = connection,
            sessions = sessions,
            pictures = FakePictures(),
            settingsStore = FakeSettingsStore(),
            activeNetwork = { null },
            log = { _, _ -> },
            scope = scope,
        )
        fun screen() = vm.uiState.value.let { screenFor(it.network, it.blocked, it.keepViewer, it.stillOnScopeWifi, it.reconnectBlocked) }
        try {
            vm.onStart()
            runBlocking { vm.onConnectTapped() }
            assertEquals(ScopeNetwork.Searching, connection.state.value)
            platform.live.single().events.onAvailable(FakeNetwork(1))
            assertEquals(ScreenChoice.Viewer, screen())
            assertEquals(1, sessions.created.size)

            // Wi-Fi goes off: the network is lost, the reconnect is asked for, then the Wi-Fi state is reported.
            platform.live.single().events.onLost(FakeNetwork(1))
            assertEquals(ScopeNetwork.Lost, connection.state.value)
            assertEquals(1, platform.live.size, "one reconnect request")
            platform.wifiEnabled = false
            platform.live.single().events.onWifiDisabled()
            assertEquals(ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff), connection.state.value)
            assertEquals(ScreenChoice.Connect(ConnectMessage.WifiOff), screen())

            // Wi-Fi back: the app reconnects by itself and says so; the re-arm timer is live, and still works.
            platform.wifiEnabled = true
            platform.live.single().events.onWifiEnabled()
            assertEquals(ScopeNetwork.Lost, connection.state.value)
            assertEquals(ScreenChoice.Connect(ConnectMessage.Reconnecting), screen())
            assertEquals(1, platform.live.size)
            val firstRequest = platform.live.single()
            platform.timers.single { !it.cancelled }.fire()
            assertEquals(ScopeNetwork.Lost, connection.state.value, "re-armed, not given up")
            assertEquals(1, platform.live.size)
            assertTrue(platform.live.single() !== firstRequest, "a fresh request was registered")
            assertEquals(1, platform.timers.count { !it.cancelled }, "and the next re-arm is scheduled")

            // A second Wi-Fi off and on.
            platform.wifiEnabled = false
            platform.live.single().events.onWifiDisabled()
            assertEquals(ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff), connection.state.value)
            platform.wifiEnabled = true
            platform.live.single().events.onWifiEnabled()
            assertEquals(ScopeNetwork.Lost, connection.state.value)
            assertEquals(1, platform.live.size)
            assertEquals(1, platform.timers.count { !it.cancelled })

            // The scope is back.
            platform.live.single().events.onAvailable(FakeNetwork(2))
            assertEquals(ScreenChoice.Viewer, screen())
            assertEquals(2, sessions.created.size, "a new session on the new network")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a reconnect that cannot be registered after Wi-Fi comes back says connection lost, with Try again, not reconnecting`() {
        val platform = RecordingPlatform()
        platform.stored = KnownScope(ScopeAccessPoint("Suear-1b0b", "44:73:07:27:a1:9f"), approved = true, confirmed = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val connection = LinkConnection(platform)
        val vm = ViewerViewModel(
            userLeft = UserLeft(),
            connection = connection,
            sessions = FakeSessions(),
            pictures = FakePictures(),
            settingsStore = FakeSettingsStore(),
            activeNetwork = { null },
            log = { _, _ -> },
            scope = scope,
        )
        fun screen() = vm.uiState.value.let {
            screenFor(it.network, it.blocked, it.keepViewer, it.stillOnScopeWifi, it.reconnectBlocked)
        }
        try {
            vm.onStart()
            runBlocking { vm.onConnectTapped() }
            platform.live.single().events.onAvailable(FakeNetwork(1))
            platform.live.single().events.onLost(FakeNetwork(1))
            platform.wifiEnabled = false
            platform.live.single().events.onWifiDisabled()
            assertEquals(ScreenChoice.Connect(ConnectMessage.WifiOff), screen())

            platform.wifiEnabled = true
            platform.failNextRequest = IllegalStateException("too many requests")
            platform.requests.last { !it.cancelled }.events.onWifiEnabled()

            assertEquals(ScopeNetwork.Lost, connection.state.value)
            assertEquals(ScreenChoice.Connect(ConnectMessage.Lost), screen(), "nothing is being retried")
            assertTrue(platform.live.isEmpty())
        } finally {
            scope.cancel()
        }
    }
}
