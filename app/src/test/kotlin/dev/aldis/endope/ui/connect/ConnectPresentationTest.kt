package dev.aldis.endope.ui.connect

import dev.aldis.endope.R
import dev.aldis.endope.viewer.ConnectMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectPresentationTest {
    @Test
    fun `the first visit and a search in flight say Connect`() {
        assertEquals(ConnectAction.Connect, connectPresentation(ConnectMessage.Idle).action)
        assertEquals(ConnectAction.Connect, connectPresentation(ConnectMessage.Searching).action)
    }

    @Test
    fun `still being on the scope's Wi-Fi offers Connect and a link to Wi-Fi settings`() {
        val shown = connectPresentation(ConnectMessage.StillOnScopeWifi)
        assertEquals(ConnectAction.Connect, shown.action)
        assertEquals(ConnectHelper.WifiSettings, shown.helper)
        assertTrue(shown.actionEnabled)
    }

    @Test
    fun `every failure or refusal says Try again`() {
        val failures = listOf(
            ConnectMessage.NotFound,
            ConnectMessage.Declined,
            ConnectMessage.WifiOff,
            ConnectMessage.PermissionDenied,
            ConnectMessage.Lost,
            ConnectMessage.Reconnecting,
            ConnectMessage.VpnBlocking,
            ConnectMessage.Blocked,
        )
        failures.forEach { assertEquals(ConnectAction.TryAgain, connectPresentation(it).action, "$it") }
    }

    @Test
    fun `the button is disabled exactly while a request is in flight`() {
        assertFalse(connectPresentation(ConnectMessage.Searching).actionEnabled)
        ConnectMessage.entries.filter { !it.busy }.forEach {
            assertTrue(connectPresentation(it).actionEnabled, "$it")
        }
    }

    @Test
    fun `only the states with a cause outside the app get a settings helper`() {
        assertEquals(ConnectHelper.WifiSettings, connectPresentation(ConnectMessage.WifiOff).helper)
        assertEquals(ConnectHelper.AppSettings, connectPresentation(ConnectMessage.PermissionDenied).helper)
        assertEquals(ConnectHelper.VpnSettings, connectPresentation(ConnectMessage.VpnBlocking).helper)
        val without = ConnectMessage.entries - setOf(
            ConnectMessage.StillOnScopeWifi,
            ConnectMessage.WifiOff,
            ConnectMessage.PermissionDenied,
            ConnectMessage.VpnBlocking,
        )
        without.forEach { assertNull(connectPresentation(it).helper, "$it") }
    }

    @Test
    fun `each state has its own headline and its own advice`() {
        val expected = mapOf(
            ConnectMessage.Idle to (R.string.connect_status_idle to R.string.connect_detail_idle),
            ConnectMessage.Searching to (R.string.connect_status_searching to R.string.connect_detail_searching),
            ConnectMessage.NotFound to (R.string.connect_status_not_found to R.string.connect_detail_not_found),
            ConnectMessage.Declined to (R.string.connect_status_declined to R.string.connect_detail_declined),
            ConnectMessage.WifiOff to (R.string.connect_status_wifi_off to R.string.connect_detail_wifi_off),
            ConnectMessage.PermissionDenied to
                (R.string.connect_status_permission_denied to R.string.connect_detail_permission_denied),
            ConnectMessage.Lost to (R.string.connect_status_lost to R.string.connect_detail_lost),
            ConnectMessage.VpnBlocking to (R.string.connect_status_vpn to R.string.connect_detail_vpn),
            ConnectMessage.Blocked to (R.string.connect_status_blocked to R.string.connect_detail_blocked),
            ConnectMessage.Reconnecting to
                (R.string.connect_status_reconnecting to R.string.connect_detail_reconnecting),
            ConnectMessage.StillOnScopeWifi to
                (R.string.connect_status_on_scope_wifi to R.string.connect_detail_on_scope_wifi),
        )
        assertEquals(ConnectMessage.entries.toSet(), expected.keys, "every state is covered")
        expected.forEach { (message, copy) ->
            val shown = connectPresentation(message)
            assertEquals(copy, shown.headline to shown.detail, "$message")
        }
    }
}
