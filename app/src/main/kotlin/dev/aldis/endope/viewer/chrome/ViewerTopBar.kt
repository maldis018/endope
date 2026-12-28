package dev.aldis.endope.viewer.chrome

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import dev.aldis.endope.R
import dev.aldis.endope.protocol.Battery

private val StreamingGreen = Color(0xFF4CAF50)
private val ReconnectingAmber = Color(0xFFFFC107)
private val LostRed = Color(0xFFE57373)
private val DownGrey = Color(0xFF9E9E9E)

/**
 * The translucent bar floating over the picture: the scope's battery with its percentage and a bolt while it charges,
 * the link quality dot, and the button that opens the settings.
 *
 * Across the top by default. With [vertical] it is a narrow column down the left side ([SIDE_RAIL_WIDTH_DP] wide) for
 * the landscape layout, with the settings button on top and the status below it.
 */
@Composable
fun ViewerTopBar(
    battery: Battery?,
    quality: ConnectionQuality,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
) {
    val statusDescription = stringResource(
        R.string.viewer_status_description,
        batteryDescription(battery),
        stringResource(
            when (quality) {
                ConnectionQuality.Streaming -> R.string.viewer_quality_streaming
                ConnectionQuality.Reconnecting -> R.string.viewer_quality_reconnecting
                ConnectionQuality.Lost -> R.string.viewer_quality_lost
                ConnectionQuality.Down -> R.string.viewer_quality_down
            },
        ),
    )
    // Battery and link quality read as one sentence ("Battery 85%, charging. Streaming"), not as four stops.
    val statusSemantics = Modifier.clearAndSetSemantics { contentDescription = statusDescription }
    // IconButton is 48 dp square, the minimum touch target.
    val settingsButton = @Composable {
        IconButton(onClick = onSettings) {
            Icon(
                painter = painterResource(R.drawable.ic_settings),
                contentDescription = stringResource(R.string.viewer_settings_button),
                tint = Color.White,
            )
        }
    }
    if (vertical) {
        Column(
            modifier = modifier
                .fillMaxHeight()
                .width(SIDE_RAIL_WIDTH_DP.dp)
                .background(Color.Black.copy(alpha = BAR_ALPHA))
                .padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            settingsButton()
            Column(
                modifier = statusSemantics,
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BatteryReadout(battery, vertical = true)
                QualityDot(quality)
            }
        }
    } else {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = BAR_ALPHA))
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f).then(statusSemantics),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BatteryReadout(battery, vertical = false)
                Spacer(Modifier.weight(1f))
                QualityDot(quality)
            }
            settingsButton()
        }
    }
}

private const val BAR_ALPHA = 0.45f

/** The battery drawing, its percentage and the charging bolt, in a row or, when [vertical], stacked. */
@Composable
private fun BatteryReadout(battery: Battery?, vertical: Boolean) {
    val parts = @Composable {
        Icon(
            painter = painterResource(batteryIconRes(batteryIconFor(battery))),
            contentDescription = null,
            tint = Color.White,
        )
        Text(text = batteryTextFor(battery), color = Color.White)
        if (showsChargingBolt(battery)) {
            Icon(
                painter = painterResource(R.drawable.ic_bolt),
                contentDescription = null,
                tint = ReconnectingAmber,
                modifier = Modifier.size(20.dp),
            )
        }
    }
    if (vertical) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            parts()
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            parts()
        }
    }
}

@Composable
private fun QualityDot(quality: ConnectionQuality) {
    Spacer(
        Modifier
            .size(12.dp)
            .clip(CircleShape)
            .background(
                when (quality) {
                    ConnectionQuality.Streaming -> StreamingGreen
                    ConnectionQuality.Reconnecting -> ReconnectingAmber
                    ConnectionQuality.Lost -> LostRed
                    ConnectionQuality.Down -> DownGrey
                },
            ),
    )
}

/** "Battery 85%", "Battery 85%, charging", or "Battery level unknown", for the bar's combined description. */
@Composable
private fun batteryDescription(battery: Battery?): String = when {
    battery == null -> stringResource(R.string.viewer_battery_unknown_description)
    showsChargingBolt(battery) -> stringResource(R.string.viewer_battery_charging_description, batteryTextFor(battery))
    else -> stringResource(R.string.viewer_battery_description, batteryTextFor(battery))
}

private fun batteryIconRes(icon: BatteryIcon): Int = when (icon) {
    BatteryIcon.Unknown -> R.drawable.ic_battery_unknown
    BatteryIcon.Empty -> R.drawable.ic_battery_empty
    BatteryIcon.Low -> R.drawable.ic_battery_low
    BatteryIcon.Half -> R.drawable.ic_battery_half
    BatteryIcon.Full -> R.drawable.ic_battery_full
}
