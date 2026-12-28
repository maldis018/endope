package dev.aldis.endope.viewer.chrome

import android.net.FakeNetwork
import dev.aldis.endope.protocol.Accel
import dev.aldis.endope.protocol.Battery
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.settings.ViewerSettings
import dev.aldis.endope.wifi.ScopeNetwork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun connected() = ScopeNetwork.Connected(FakeNetwork(1), ssid = "Suear-1234")

private fun battery(percent: Int, charging: Boolean = false) = Battery(percent, charging, sensorOk = true)

class ConnectionQualityTest {
    @Test
    fun `only a streaming session on a connected network is green`() {
        assertEquals(ConnectionQuality.Streaming, connectionQuality(connected(), SessionState.Streaming))
    }

    @Test
    fun `a session that is connecting or reconnecting on a connected network is amber`() {
        assertEquals(ConnectionQuality.Reconnecting, connectionQuality(connected(), SessionState.Connecting))
        assertEquals(ConnectionQuality.Reconnecting, connectionQuality(connected(), SessionState.Reconnecting))
    }

    @Test
    fun `a failed session on a connected network is amber because the view model retries it`() {
        assertEquals(ConnectionQuality.Reconnecting, connectionQuality(connected(), SessionState.Failed("boom")))
    }

    @Test
    fun `the lost flag turns amber into lost and changes nothing else`() {
        assertEquals(ConnectionQuality.Lost, connectionQuality(connected(), SessionState.Reconnecting, true))
        assertEquals(ConnectionQuality.Lost, connectionQuality(connected(), SessionState.Failed("x"), true))
        assertEquals(ConnectionQuality.Lost, connectionQuality(ScopeNetwork.Lost, SessionState.Streaming, true))
        assertEquals(ConnectionQuality.Streaming, connectionQuality(connected(), SessionState.Streaming, true))
        assertEquals(ConnectionQuality.Down, connectionQuality(connected(), SessionState.Idle, true))
        assertEquals(ConnectionQuality.Down, connectionQuality(ScopeNetwork.Idle, SessionState.Idle, true))
    }

    @Test
    fun `a streaming session over a stale picture is amber, and lost once the flag says so`() {
        assertEquals(ConnectionQuality.Reconnecting, connectionQuality(connected(), SessionState.Streaming, frameStale = true))
        assertEquals(
            ConnectionQuality.Lost,
            connectionQuality(connected(), SessionState.Streaming, connectionLost = true, frameStale = true),
        )
    }

    @Test
    fun `a stale picture changes nothing for a session that is not streaming`() {
        assertEquals(ConnectionQuality.Reconnecting, connectionQuality(connected(), SessionState.Reconnecting, frameStale = true))
        assertEquals(ConnectionQuality.Down, connectionQuality(connected(), SessionState.Idle, frameStale = true))
        assertEquals(ConnectionQuality.Down, connectionQuality(ScopeNetwork.Idle, SessionState.Streaming, frameStale = true))
    }

    @Test
    fun `a stopped session on a connected network is grey`() {
        assertEquals(ConnectionQuality.Down, connectionQuality(connected(), SessionState.Idle))
    }

    @Test
    fun `a network being won back is amber even if the old session still says streaming`() {
        assertEquals(ConnectionQuality.Reconnecting, connectionQuality(ScopeNetwork.Lost, SessionState.Streaming))
        assertEquals(ConnectionQuality.Reconnecting, connectionQuality(ScopeNetwork.Searching, SessionState.Streaming))
    }

    @Test
    fun `no network and no request is grey`() {
        assertEquals(ConnectionQuality.Down, connectionQuality(ScopeNetwork.Idle, SessionState.Streaming))
        val unavailable = ScopeNetwork.Unavailable(ScopeNetwork.Reason.NotFound)
        assertEquals(ConnectionQuality.Down, connectionQuality(unavailable, SessionState.Streaming))
    }
}

class StatusChipTest {
    @Test
    fun `the chip shows only while reconnecting`() {
        assertNull(statusChipFor(ConnectionQuality.Streaming, hasPicture = true))
        assertNull(statusChipFor(ConnectionQuality.Down, hasPicture = true))
        assertEquals(StatusChip.Reconnecting, statusChipFor(ConnectionQuality.Reconnecting, hasPicture = true))
    }

    @Test
    fun `a lost link shows the lost chip with or without a picture`() {
        assertEquals(StatusChip.Lost, statusChipFor(ConnectionQuality.Lost, hasPicture = true))
        assertEquals(StatusChip.Lost, statusChipFor(ConnectionQuality.Lost, hasPicture = false))
    }

    @Test
    fun `without a picture to keep the chip says connecting`() {
        assertEquals(StatusChip.Connecting, statusChipFor(ConnectionQuality.Reconnecting, hasPicture = false))
        assertNull(statusChipFor(ConnectionQuality.Streaming, hasPicture = false))
        assertNull(statusChipFor(ConnectionQuality.Down, hasPicture = false))
    }

    @Test
    fun `the picture is dimmed only while reconnecting`() {
        assertTrue(isPictureDimmed(ConnectionQuality.Reconnecting))
        assertFalse(isPictureDimmed(ConnectionQuality.Streaming))
        assertFalse(isPictureDimmed(ConnectionQuality.Down))
    }

    @Test
    fun `a lost link keeps the stale picture dimmed`() {
        assertTrue(isPictureDimmed(ConnectionQuality.Lost))
    }
}

class BatteryWhileLinkedTest {
    private val reading = battery(50, charging = true)

    @Test
    fun `the reading shows while streaming`() {
        assertEquals(reading, batteryWhileLinked(reading, ConnectionQuality.Streaming))
    }

    @Test
    fun `the reading is unknown while the link is being won back or lost`() {
        assertNull(batteryWhileLinked(reading, ConnectionQuality.Reconnecting))
        assertNull(batteryWhileLinked(reading, ConnectionQuality.Lost))
    }

    @Test
    fun `a link that is not running keeps the last reading`() {
        assertEquals(reading, batteryWhileLinked(reading, ConnectionQuality.Down))
    }

    @Test
    fun `no reading stays no reading`() {
        assertNull(batteryWhileLinked(null, ConnectionQuality.Streaming))
    }
}

class BatteryDisplayTest {
    @Test
    fun `no reading shows the unknown icon and dashes`() {
        assertEquals(BatteryIcon.Unknown, batteryIconFor(null))
        assertEquals("--", batteryTextFor(null))
    }

    @Test
    fun `the icon steps at the level thresholds`() {
        val expected = listOf(
            0 to BatteryIcon.Empty,
            10 to BatteryIcon.Empty,
            11 to BatteryIcon.Low,
            35 to BatteryIcon.Low,
            36 to BatteryIcon.Half,
            70 to BatteryIcon.Half,
            71 to BatteryIcon.Full,
            100 to BatteryIcon.Full,
        )
        expected.forEach { (percent, icon) -> assertEquals(icon, batteryIconFor(battery(percent)), "$percent%") }
    }

    @Test
    fun `the text is the percentage`() {
        assertEquals("85%", batteryTextFor(battery(85)))
        assertEquals("0%", batteryTextFor(battery(0)))
    }

    @Test
    fun `the bolt shows only for a reading that says charging`() {
        assertTrue(showsChargingBolt(battery(50, charging = true)))
        assertFalse(showsChargingBolt(battery(50, charging = false)))
        assertFalse(showsChargingBolt(null))
    }
}

class LowBatteryRuleTest {
    @Test
    fun `reaching 20 percent while not charging shows the snackbar`() {
        assertEquals(LowBatteryStep(armed = false, show = true), lowBatteryStep(armed = true, battery(20)))
        assertEquals(LowBatteryStep(armed = false, show = true), lowBatteryStep(armed = true, battery(5)))
    }

    @Test
    fun `above 20 percent it stays quiet`() {
        assertEquals(LowBatteryStep(armed = true, show = false), lowBatteryStep(armed = true, battery(21)))
    }

    @Test
    fun `a charging scope does not trigger it`() {
        assertEquals(LowBatteryStep(armed = true, show = false), lowBatteryStep(armed = true, battery(10, charging = true)))
    }

    @Test
    fun `no reading does not trigger it and leaves the flag as it was`() {
        assertEquals(LowBatteryStep(armed = true, show = false), lowBatteryStep(armed = true, null))
        assertEquals(LowBatteryStep(armed = false, show = false), lowBatteryStep(armed = false, null))
    }

    @Test
    fun `it shows once while the level stays low`() {
        var armed = true
        val shown = (listOf(20, 19, 18, 17).map { battery(it) }).count { reading ->
            val step = lowBatteryStep(armed, reading)
            armed = step.armed
            step.show
        }
        assertEquals(1, shown)
    }

    @Test
    fun `it comes back after the level recovers above 20 percent`() {
        var armed = true
        val readings = listOf(battery(20), battery(15), battery(25), battery(20))
        val shown = readings.map { reading ->
            val step = lowBatteryStep(armed, reading)
            armed = step.armed
            step.show
        }
        assertEquals(listOf(true, false, false, true), shown)
    }

    @Test
    fun `it comes back after charging has started and stopped`() {
        var armed = true
        val readings = listOf(battery(20), battery(19, charging = true), battery(19))
        val shown = readings.map { reading ->
            val step = lowBatteryStep(armed, reading)
            armed = step.armed
            step.show
        }
        assertEquals(listOf(true, false, true), shown)
    }

    @Test
    fun `stalls and reconnects, which come with no reading, do not bring it back`() {
        var armed = true
        val readings = listOf(battery(15), null, battery(15), null, null, battery(15), battery(14))
        val shown = readings.map { reading ->
            val step = lowBatteryStep(armed, reading)
            armed = step.armed
            step.show
        }
        assertEquals(listOf(true, false, false, false, false, false, false), shown)
    }

    @Test
    fun `a recovery after a gap with no reading still brings it back`() {
        var armed = true
        val readings = listOf(battery(15), null, battery(30), null, battery(15))
        val shown = readings.map { reading ->
            val step = lowBatteryStep(armed, reading)
            armed = step.armed
            step.show
        }
        assertEquals(listOf(true, false, false, false, true), shown)
    }
}

class KeepScreenOnTest {
    @Test
    fun `the screen is held on while streaming with the setting on`() {
        assertTrue(keepScreenOnFor(SessionState.Streaming, ViewerSettings(keepScreenOn = true)))
    }

    @Test
    fun `the setting off lets the screen sleep even while streaming`() {
        assertFalse(keepScreenOnFor(SessionState.Streaming, ViewerSettings(keepScreenOn = false)))
    }

    @Test
    fun `no other session state holds the screen on`() {
        val settings = ViewerSettings(keepScreenOn = true)
        listOf(
            SessionState.Idle,
            SessionState.Connecting,
            SessionState.Reconnecting,
            SessionState.Failed("boom"),
        ).forEach { assertFalse(keepScreenOnFor(it, settings), "$it") }
    }
}

class SettingsEditTest {
    @Test
    fun `reset calibration clears the offset and leaves every other choice`() {
        val before = ViewerSettings(
            autoRotate = false,
            circularMask = true,
            flipRotation = true,
            uprightOffsetDegrees = 37.5,
            keepScreenOn = false,
            lightOn = false,
        )
        assertEquals(before.copy(uprightOffsetDegrees = 0.0), resetCalibration(before))
    }
}

class DebugTextTest {
    @Test
    fun `the accelerometer reads as its three axes`() {
        assertEquals("x 12  y -3  z 250", formatAccel(Accel(12, -3, 250)))
    }

    @Test
    fun `a frame without an accelerometer reading says none`() {
        assertEquals("none", formatAccel(null))
    }
}

class SheetBarIconsTest {
    @Test
    fun `the status bar icons stay light in both themes because the viewer behind the sheet is black`() {
        assertFalse(sheetBarIcons(darkTheme = false).darkStatusBarIcons)
        assertFalse(sheetBarIcons(darkTheme = true).darkStatusBarIcons)
    }

    @Test
    fun `the navigation bar icons contrast with the sheet surface`() {
        assertTrue(sheetBarIcons(darkTheme = false).darkNavigationBarIcons, "light sheet, dark icons")
        assertFalse(sheetBarIcons(darkTheme = true).darkNavigationBarIcons, "dark sheet, light icons")
    }
}
