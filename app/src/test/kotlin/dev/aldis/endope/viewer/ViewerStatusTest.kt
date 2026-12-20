package dev.aldis.endope.viewer

import android.net.Network
import dev.aldis.endope.protocol.CameraAddress
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.wifi.ScopeNetwork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A [ScopeNetwork.Connected] without a real [Network]: the JVM android.jar stub cannot construct one. */
private fun connected(): ScopeNetwork.Connected {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
    val network = unsafeClass.getMethod("allocateInstance", Class::class.java)
        .invoke(field.get(null), Network::class.java) as Network
    return ScopeNetwork.Connected(network, ssid = "Suear-1234")
}

class ViewerStatusTest {
    @Test
    fun `the viewer replaces the Connect screen only once the network is connected`() {
        assertEquals(ScreenChoice.Viewer, screenFor(connected()))
        val others = listOf(
            ScopeNetwork.Idle,
            ScopeNetwork.Searching,
            ScopeNetwork.Lost,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.NotFound),
        )
        others.forEach { assertTrue(screenFor(it) is ScreenChoice.Connect, "$it") }
    }

    @Test
    fun `each network state without a connection gets its own message`() {
        val expected = mapOf(
            ScopeNetwork.Idle to ConnectMessage.Idle,
            ScopeNetwork.Searching to ConnectMessage.Searching,
            ScopeNetwork.Lost to ConnectMessage.Lost,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.PermissionDenied) to ConnectMessage.PermissionDenied,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.NotFound) to ConnectMessage.NotFound,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.Declined) to ConnectMessage.Declined,
            ScopeNetwork.Unavailable(ScopeNetwork.Reason.WifiOff) to ConnectMessage.WifiOff,
        )
        expected.forEach { (network, message) ->
            assertEquals(ScreenChoice.Connect(message), screenFor(network), "$network")
        }
    }

    @Test
    fun `only the search in flight blocks the Connect button`() {
        val busy = ConnectMessage.entries.filter { it.busy }
        assertEquals(listOf(ConnectMessage.Searching), busy)
    }

    @Test
    fun `each session state gets its own readout label`() {
        assertEquals(ReadoutLabel.Stopped, readoutLabel(SessionState.Idle))
        assertEquals(ReadoutLabel.Connecting, readoutLabel(SessionState.Connecting))
        assertEquals(ReadoutLabel.Live, readoutLabel(SessionState.Streaming))
        assertEquals(ReadoutLabel.Reconnecting, readoutLabel(SessionState.Reconnecting))
        assertEquals(ReadoutLabel.Failed, readoutLabel(SessionState.Failed("network unavailable")))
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
