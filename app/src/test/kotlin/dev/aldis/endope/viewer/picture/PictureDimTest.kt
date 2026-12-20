package dev.aldis.endope.viewer.picture

import android.net.FakeNetwork
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.wifi.ScopeNetwork
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val connected = ScopeNetwork.Connected(FakeNetwork(1), ssid = "Suear-1234")

class PictureDimTest {
    @Test
    fun `a streaming session on a connected network is not dimmed`() {
        assertFalse(isPictureDimmed(connected, SessionState.Streaming, hasFrame = true))
    }

    @Test
    fun `a reconnecting session dims the last frame`() {
        assertTrue(isPictureDimmed(connected, SessionState.Reconnecting, hasFrame = true))
    }

    @Test
    fun `a lost network dims the last frame whatever the session says`() {
        assertTrue(isPictureDimmed(ScopeNetwork.Lost, SessionState.Streaming, hasFrame = true))
        assertTrue(isPictureDimmed(ScopeNetwork.Lost, SessionState.Idle, hasFrame = true))
    }

    @Test
    fun `with no frame there is nothing to dim`() {
        assertFalse(isPictureDimmed(ScopeNetwork.Lost, SessionState.Reconnecting, hasFrame = false))
    }
}
