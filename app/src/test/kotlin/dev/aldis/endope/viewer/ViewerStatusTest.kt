package dev.aldis.endope.viewer

import android.net.FakeNetwork
import dev.aldis.endope.protocol.CameraAddress
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.wifi.BlockCause
import dev.aldis.endope.wifi.ScopeNetwork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun connected() = ScopeNetwork.Connected(FakeNetwork(1), ssid = "Suear-1234")

/** [screenFor] with the connector's retrying left on, as in the common case; a test passes [reconnectBlocked] to change it. */
private fun screen(
    network: ScopeNetwork,
    blocked: BlockCause? = null,
    keepViewer: Boolean = false,
    stillOnScopeWifi: Boolean = false,
    reconnectBlocked: Boolean = false,
) = screenFor(network, blocked, keepViewer, stillOnScopeWifi, reconnectBlocked)

class ViewerStatusTest {
    @Test
    fun `the viewer replaces the Connect screen only once the network is connected`() {
        assertEquals(ScreenChoice.Viewer, screen(connected()))
        val others = listOf(
            ScopeNetwork.Idle,
            ScopeNetwork.Searching,
            ScopeNetwork.Lost,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.NotFound),
        )
        others.forEach { assertTrue(screen(it) is ScreenChoice.Connect, "$it") }
    }

    @Test
    fun `each network state without a connection gets its own message`() {
        val expected = mapOf(
            ScopeNetwork.Idle to ConnectMessage.Idle,
            ScopeNetwork.Searching to ConnectMessage.Searching,
            ScopeNetwork.Lost to ConnectMessage.Reconnecting,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.PermissionDenied) to ConnectMessage.PermissionDenied,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.NotFound) to ConnectMessage.NotFound,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.Declined) to ConnectMessage.Declined,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff) to ConnectMessage.WifiOff,
        )
        expected.forEach { (network, message) ->
            assertEquals(ScreenChoice.Connect(message), screen(network), "$network")
        }
    }

    @Test
    fun `a lost network the app asks for again by itself says reconnecting, and connection lost only when it cannot`() {
        assertEquals(ScreenChoice.Connect(ConnectMessage.Reconnecting), screen(ScopeNetwork.Lost))
        assertEquals(
            ScreenChoice.Connect(ConnectMessage.Lost),
            screen(ScopeNetwork.Lost, reconnectBlocked = true),
            "nothing is being retried",
        )
        assertEquals(ScreenChoice.Viewer, screen(ScopeNetwork.Lost, keepViewer = true, reconnectBlocked = true))
    }

    @Test
    fun `an idle network shows the still-on-the-scope notice only when asked`() {
        assertEquals(ScreenChoice.Connect(ConnectMessage.StillOnScopeWifi), screen(ScopeNetwork.Idle, stillOnScopeWifi = true))
        assertEquals(ScreenChoice.Connect(ConnectMessage.Idle), screen(ScopeNetwork.Idle, stillOnScopeWifi = false))
        assertEquals(ScreenChoice.Viewer, screen(connected(), stillOnScopeWifi = true), "the notice never covers a viewer")
        assertEquals(ScreenChoice.Connect(ConnectMessage.Searching), screen(ScopeNetwork.Searching, stillOnScopeWifi = true))
    }

    @Test
    fun `only the search in flight blocks the Connect button`() {
        val busy = ConnectMessage.entries.filter { it.busy }
        assertEquals(listOf(ConnectMessage.Searching), busy)
    }

    @Test
    fun `a connected network shows the session state in the readout`() {
        val net = connected()
        assertEquals(ReadoutLabel.Stopped, readoutLabel(net, SessionState.Idle, true, 0))
        assertEquals(ReadoutLabel.Connecting, readoutLabel(net, SessionState.Connecting, false, 0))
        assertEquals(ReadoutLabel.Live, readoutLabel(net, SessionState.Streaming, true, 0))
        assertEquals(ReadoutLabel.Reconnecting, readoutLabel(net, SessionState.Reconnecting, true, 0))
        assertEquals(ReadoutLabel.Failed, readoutLabel(net, SessionState.Failed("network unavailable"), true, 0))
    }

    @Test
    fun `without a network the readout says reconnecting whatever the old session state was`() {
        listOf(ScopeNetwork.Lost, ScopeNetwork.Searching).forEach {
            assertEquals(ReadoutLabel.Reconnecting, readoutLabel(it, SessionState.Streaming, true, 0), "$it")
        }
    }

    @Test
    fun `a streaming session over a stale picture reads as reconnecting`() {
        val net = connected()
        assertEquals(ReadoutLabel.Reconnecting, readoutLabel(net, SessionState.Streaming, true, 0, frameStale = true))
        assertEquals(ReadoutLabel.Live, readoutLabel(net, SessionState.Streaming, true, 0, frameStale = false))
        assertEquals(ReadoutLabel.Stopped, readoutLabel(net, SessionState.Idle, true, 0, frameStale = true))
        assertEquals(ReadoutLabel.Failed, readoutLabel(net, SessionState.Failed("x"), true, 0, frameStale = true))
        assertEquals(ReadoutLabel.ConnectionLost, readoutLabel(net, SessionState.Streaming, true, 0, true, true))
    }

    @Test
    fun `a lost connection replaces the connecting and reconnecting words and nothing else`() {
        val net = connected()
        assertEquals(ReadoutLabel.ConnectionLost, readoutLabel(net, SessionState.Reconnecting, true, 0, true))
        assertEquals(ReadoutLabel.ConnectionLost, readoutLabel(net, SessionState.Connecting, true, 0, true))
        assertEquals(ReadoutLabel.ConnectionLost, readoutLabel(ScopeNetwork.Lost, SessionState.Streaming, true, 0, true))
        assertEquals(ReadoutLabel.Live, readoutLabel(net, SessionState.Streaming, true, 0, true))
        assertEquals(ReadoutLabel.Failed, readoutLabel(net, SessionState.Failed("x"), true, 0, true), "keeps its reason")
        assertEquals(ReadoutLabel.Stopped, readoutLabel(net, SessionState.Idle, true, 0, true))
    }

    @Test
    fun `frames that arrive but never decode are called out instead of reading as live`() {
        val net = connected()
        assertEquals(ReadoutLabel.CannotDecode, readoutLabel(net, SessionState.Streaming, false, 5))
        assertEquals(ReadoutLabel.Live, readoutLabel(net, SessionState.Streaming, true, 5), "some pictures did decode")
        assertEquals(ReadoutLabel.Live, readoutLabel(net, SessionState.Streaming, false, 0), "no failures yet")
        assertEquals(ReadoutLabel.Connecting, readoutLabel(net, SessionState.Connecting, false, 5), "not streaming yet")
        assertEquals(ReadoutLabel.Reconnecting, readoutLabel(net, SessionState.Reconnecting, false, 5))
    }

    @Test
    fun `a VPN that blocks the scope keeps the Connect screen over a connected network`() {
        assertEquals(ScreenChoice.Connect(ConnectMessage.VpnBlocking), screen(connected(), blocked = BlockCause.Vpn))
        assertEquals(ScreenChoice.Viewer, screen(connected(), blocked = null))
    }

    @Test
    fun `a block without a VPN never says VPN`() {
        assertEquals(
            ScreenChoice.Connect(ConnectMessage.PermissionDenied),
            screen(connected(), blocked = BlockCause.LocalNetworkPermission),
        )
        assertEquals(ScreenChoice.Connect(ConnectMessage.Blocked), screen(connected(), blocked = BlockCause.Unknown))
    }

    @Test
    fun `a search or a lost network keeps the viewer in front only while it was showing`() {
        assertEquals(ScreenChoice.Viewer, screen(ScopeNetwork.Lost, keepViewer = true))
        assertEquals(ScreenChoice.Viewer, screen(ScopeNetwork.Searching, keepViewer = true))
        assertEquals(ScreenChoice.Connect(ConnectMessage.Reconnecting), screen(ScopeNetwork.Lost, keepViewer = false))
        assertEquals(ScreenChoice.Connect(ConnectMessage.Searching), screen(ScopeNetwork.Searching))
        val failed = ScopeNetwork.Unavailable(ScopeNetwork.Reason.NotFound)
        assertEquals(ScreenChoice.Connect(ConnectMessage.NotFound), screen(failed, keepViewer = true))
    }

    @Test
    fun `a bind refused by the system is recognized as a block and other failures are not`() {
        assertTrue(isBlockedFailure("network unavailable: Binding socket to network 102 failed: EPERM"))
        assertTrue(isBlockedFailure("network unavailable: Operation not permitted"))
        assertFalse(isBlockedFailure("network unavailable: Network is unreachable"))
        assertFalse(isBlockedFailure("unexpected error: java.lang.IllegalStateException"))
    }

    @Test
    fun `the frame rate is shown with one decimal`() {
        assertEquals("17.0", formatFps(17.0))
        assertEquals("16.5", formatFps(16.5))
        assertEquals("0.5", formatFps(0.45))
    }

    @Test
    fun `a frame rate that is not a positive number reads as zero`() {
        listOf(0.0, -3.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach {
            assertEquals("0.0", formatFps(it), "$it")
        }
    }

    @Test
    fun `without an override the camera is the real scope`() {
        assertEquals(CameraAddress(), cameraAddressFor(null))
        assertEquals("192.168.1.1", cameraAddressFor(null).host)
    }

    @Test
    fun `a blank override is ignored rather than becoming the host`() {
        assertEquals(CameraAddress(), cameraAddressFor(""))
        assertEquals(CameraAddress(), cameraAddressFor("   "))
    }

    @Test
    fun `an override replaces only the host and trims it`() {
        val address = cameraAddressFor(" 10.0.2.2 ")
        assertEquals(CameraAddress(host = "10.0.2.2"), address)
    }
}
