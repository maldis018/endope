package dev.aldis.endope.viewer

import android.net.FakeNetwork
import android.net.Network
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import dev.aldis.endope.protocol.CameraAddress
import dev.aldis.endope.protocol.Frame
import dev.aldis.endope.protocol.ScopeSession
import dev.aldis.endope.protocol.SessionConfig
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.protocol.SessionStats
import dev.aldis.endope.protocol.SocketFactory
import dev.aldis.endope.wifi.ScopeNetwork
import kotlin.test.Test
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
    var vpnBlocking = false
    var probeDelay = 0.seconds
    var vpnFailures = 0
    var connects = 0
    var releases = 0
    var probes = 0

    override fun missingPermissions() = permissions

    override fun connect() {
        connects++
    }

    override fun release() {
        releases++
    }

    override suspend fun useCurrentWifiIfScope(address: CameraAddress): Boolean {
        probes++
        delay(probeDelay)
        if (scopeOnCurrentWifi) state.value = ScopeNetwork.Connected(NET, null)
        return scopeOnCurrentWifi
    }

    override fun vpnBlocks(network: Network): Boolean {
        if (vpnFailures > 0) {
            vpnFailures--
            throw java.net.SocketException("bind failed")
        }
        return vpnBlocking
    }
}

private class FakeSession : ViewerSession {
    override val state = MutableStateFlow<SessionState>(SessionState.Idle)
    override val stats = MutableStateFlow(SessionStats(0.0, 0, null))
    override val frames = MutableSharedFlow<Frame>()
    var starts = 0
    var stops = 0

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

private fun frame(id: Int = 0) = Frame(ByteArray(0), null, id, 0L)

private val SCOPE_WIFI = ScopeNetwork.Connected(NET, "Suear-1234")

class ViewerViewModelTest {
    private val connection = FakeConnection()
    private val sessions = FakeSessions()
    private val pictures = FakePictures()
    private var activeNetwork: Network? = null
    private val logged = mutableListOf<String>()

    private fun TestScope.viewModel() = ViewerViewModel(
        connection = connection,
        sessions = sessions,
        pictures = pictures,
        activeNetwork = { activeNetwork },
        log = { message, _ -> logged += message },
        scope = backgroundScope,
        networkHold = 60.seconds,
        retryAfterFailure = 3.seconds,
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
        assertFalse(vm.uiState.value.vpnBlocked)
    }

    @Test
    fun `a bind refused by a VPN is shown as such and not retried`() = runTest {
        val vm = viewModel()
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        sessions.created[0].state.value = SessionState.Failed("network unavailable: Binding socket failed: EPERM")
        advanceTimeBy(60.seconds)

        assertTrue(vm.uiState.value.vpnBlocked)
        assertEquals(1, sessions.created[0].starts)
    }

    @Test
    fun `a VPN found before connecting stops the session from starting until the user tries again`() = runTest {
        val vm = viewModel()
        connection.vpnBlocking = true
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()

        assertTrue(vm.uiState.value.vpnBlocked)
        assertEquals(0, sessions.created.size)

        connection.vpnBlocking = false
        assertEquals(emptyList(), vm.onConnectTapped())
        runCurrent()

        assertFalse(vm.uiState.value.vpnBlocked)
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
        vm.onPermissionsAnswered()
        assertEquals(1, connection.connects)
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
        connection.vpnBlocking = true
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        assertTrue(vm.uiState.value.vpnBlocked)

        connection.state.value = ScopeNetwork.Lost
        runCurrent()

        assertEquals(0, connection.connects)
        assertFalse(vm.uiState.value.keepViewer)
    }

    @Test
    fun `a session that could not even be set up is tried again after a pause`() = runTest {
        val vm = viewModel()
        connection.vpnFailures = 1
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
        connection.vpnBlocking = true
        connection.state.value = SCOPE_WIFI
        vm.onStart()
        runCurrent()
        assertTrue(vm.uiState.value.vpnBlocked)

        connection.vpnBlocking = false
        connection.state.value = ScopeNetwork.Lost
        runCurrent()
        connection.state.value = ScopeNetwork.Connected(FakeNetwork(2), "Suear-1234")
        runCurrent()

        assertFalse(vm.uiState.value.vpnBlocked)
        assertEquals(1, sessions.created.size)
    }

    @Test
    fun `clearing the view model releases the scope's network`() {
        val store = ViewModelStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val vm = ViewerViewModel(
            connection = connection,
            sessions = sessions,
            pictures = pictures,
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

    @Test
    fun `an unexpected error inside the session fails the session and not the app`() {
        val uncaught = mutableListOf<Throwable>()
        val logged = mutableListOf<String>()
        val handler = CoroutineExceptionHandler { _, e -> uncaught += e }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + handler)
        val boom = SocketFactory { throw IllegalStateException("boom") }
        val vm = ViewerViewModel(
            connection = connection.apply { state.value = SCOPE_WIFI },
            sessions = { _, address, sessionScope ->
                ScopeViewerSession(ScopeSession(SessionConfig(address = address), boom, sessionScope))
            },
            pictures = pictures,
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
}
