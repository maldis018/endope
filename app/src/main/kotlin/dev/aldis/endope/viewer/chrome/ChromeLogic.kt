package dev.aldis.endope.viewer.chrome

import dev.aldis.endope.protocol.Accel
import dev.aldis.endope.protocol.Battery
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.settings.ViewerSettings
import dev.aldis.endope.wifi.ScopeNetwork

// The viewer's chrome (top bar, chip, snackbar, screen lock) is drawn by Compose; every decision behind it lives here as
// a plain function, so the rules run in JVM tests.

/**
 * How well the link to the scope is doing: the dot in the top bar is green, amber, red or grey. [Lost] is
 * [Reconnecting] that has gone on for too long; the app still keeps trying.
 */
enum class ConnectionQuality { Streaming, Reconnecting, Lost, Down }

/**
 * The link quality from the network and the session. Streaming needs both up. A search or a lost network, and a session
 * that is connecting, reconnecting or failed, are amber because the app is winning the link back by itself: the view model
 * starts a failed session again after a pause, and a failure that retrying cannot fix (a VPN) leaves the viewer for the
 * Connect screen. Nothing running is grey.
 *
 * A streaming session whose picture went [frameStale] reads as reconnecting, as the session will moments later.
 *
 * When [connectionLost] says the amber state has lasted too long (the view model times it), it is [ConnectionQuality.Lost]
 * instead. The flag changes nothing else: a streaming or stopped link is never lost.
 */
fun connectionQuality(
    network: ScopeNetwork,
    session: SessionState,
    connectionLost: Boolean = false,
    frameStale: Boolean = false,
): ConnectionQuality {
    val quality = when (network) {
        is ScopeNetwork.Connected -> when (session) {
            // A session that still says streaming over a picture that stopped changing is already being lost: the
            // session only notices after its own, longer silence timeout.
            SessionState.Streaming ->
                if (frameStale) ConnectionQuality.Reconnecting else ConnectionQuality.Streaming
            SessionState.Connecting, SessionState.Reconnecting, is SessionState.Failed -> ConnectionQuality.Reconnecting
            SessionState.Idle -> ConnectionQuality.Down
        }
        ScopeNetwork.Searching, ScopeNetwork.Lost -> ConnectionQuality.Reconnecting
        ScopeNetwork.Idle, is ScopeNetwork.Unavailable -> ConnectionQuality.Down
    }
    return if (quality == ConnectionQuality.Reconnecting && connectionLost) ConnectionQuality.Lost else quality
}

/** The pill over the picture while the link is being won back, or after that has taken too long. */
enum class StatusChip { Connecting, Reconnecting, Lost }

/**
 * The chip to show, or null when the link is not being won back. Without a picture there is nothing to be "reconnecting"
 * to, so the chip says connecting.
 */
fun statusChipFor(quality: ConnectionQuality, hasPicture: Boolean): StatusChip? = when {
    quality == ConnectionQuality.Lost -> StatusChip.Lost
    quality != ConnectionQuality.Reconnecting -> null
    hasPicture -> StatusChip.Reconnecting
    else -> StatusChip.Connecting
}

/** Whether the last picture is shown dimmed: while the link is being won back, so the stale frame reads as stale. */
fun isPictureDimmed(quality: ConnectionQuality): Boolean =
    quality == ConnectionQuality.Reconnecting || quality == ConnectionQuality.Lost

/**
 * The battery for the top bar: the last reading while the link is up, unknown while it is being won back or is lost,
 * since a reading from before the outage says nothing about the scope now. The low-battery warning does not read this:
 * the view model feeds it from the session's own readings, so blanking the bar never re-arms it.
 */
fun batteryWhileLinked(battery: Battery?, quality: ConnectionQuality): Battery? = when (quality) {
    ConnectionQuality.Reconnecting, ConnectionQuality.Lost -> null
    ConnectionQuality.Streaming, ConnectionQuality.Down -> battery
}

/** Which battery drawing the top bar uses. */
enum class BatteryIcon { Unknown, Empty, Low, Half, Full }

private const val EMPTY_UP_TO_PERCENT = 10
private const val LOW_UP_TO_PERCENT = 35
private const val HALF_UP_TO_PERCENT = 70

/** The battery drawing for a level; no reading yet is [BatteryIcon.Unknown]. */
fun batteryIconFor(battery: Battery?): BatteryIcon = when {
    battery == null -> BatteryIcon.Unknown
    battery.percent <= EMPTY_UP_TO_PERCENT -> BatteryIcon.Empty
    battery.percent <= LOW_UP_TO_PERCENT -> BatteryIcon.Low
    battery.percent <= HALF_UP_TO_PERCENT -> BatteryIcon.Half
    else -> BatteryIcon.Full
}

/** The percentage beside the battery, such as `85%`, or `--` before the first reading. */
fun batteryTextFor(battery: Battery?): String = if (battery == null) "--" else "${battery.percent}%"

/** Whether the bolt shows: only for a reading that says charging. */
fun showsChargingBolt(battery: Battery?): Boolean = battery?.charging == true

/** The level at which the low-battery snackbar fires, in percent. */
const val LOW_BATTERY_PERCENT = 20

/**
 * What the low-battery rule decided for one reading.
 *
 * @property armed whether the next reading may show the snackbar.
 * @property show whether to show it now.
 */
data class LowBatteryStep(val armed: Boolean, val show: Boolean)

/**
 * The low-battery rule, called for every battery reading with the [armed] flag it returned last time (true at the start).
 * It shows once when the level reaches 20% or below while not charging, then stays quiet. It arms again when the level
 * is back above 20% or the scope is charging, so the snackbar comes back after a recovery or after charging has started
 * and stopped, and not before. No reading says nothing, so a stall or a new session after a reconnect (which starts
 * with no reading) neither shows it nor re-arms it. The view model keeps the flag and arms it for every new view model
 * and every Connect tap, which makes the warning once per connect.
 */
fun lowBatteryStep(armed: Boolean, battery: Battery?): LowBatteryStep {
    if (battery == null) return LowBatteryStep(armed = armed, show = false)
    if (battery.charging || battery.percent > LOW_BATTERY_PERCENT) {
        return LowBatteryStep(armed = true, show = false)
    }
    return LowBatteryStep(armed = false, show = armed)
}

/** Whether the screen is held on: only while the session streams, and only when the setting allows it. */
fun keepScreenOnFor(session: SessionState, settings: ViewerSettings): Boolean =
    settings.keepScreenOn && session == SessionState.Streaming

/**
 * Which way the system bar icons are drawn in the settings sheet's own window. [darkStatusBarIcons] true means dark
 * icons, which is what the window manager calls a light status bar.
 */
data class SheetBarIcons(val darkStatusBarIcons: Boolean, val darkNavigationBarIcons: Boolean)

/**
 * The icons for the system bars while the settings sheet is open. The status bar sits over the scrim on the black viewer
 * in either theme, so its icons stay light. The navigation bar sits over the sheet, whose surface follows the theme,
 * so its icons are dark on the light theme and light on the dark one.
 */
fun sheetBarIcons(darkTheme: Boolean) = SheetBarIcons(
    darkStatusBarIcons = false,
    darkNavigationBarIcons = !darkTheme,
)

/** The settings with the calibration cleared; every other choice stays. */
fun resetCalibration(settings: ViewerSettings): ViewerSettings = settings.copy(uprightOffsetDegrees = 0.0)

/** What the settings sheet's debug section shows. */
data class DebugInfo(
    val framesPerSecond: Double,
    val framesDropped: Long,
    val accel: Accel?,
    val ssid: String?,
    val version: String,
)

/** The raw accelerometer reading for the debug section, or `none` when the frame carried none. */
fun formatAccel(accel: Accel?): String = if (accel == null) "none" else "x ${accel.x}  y ${accel.y}  z ${accel.z}"
