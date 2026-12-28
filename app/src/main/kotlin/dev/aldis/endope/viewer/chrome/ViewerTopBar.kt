package dev.aldis.endope.viewer.chrome

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.aldis.endope.R
import dev.aldis.endope.protocol.Battery

private val StreamingGreen = Color(0xFF4CAF50)
private val ReconnectingAmber = Color(0xFFFFC107)
private val DownGrey = Color(0xFF9E9E9E)

/**
 * The translucent bar floating over the top of the picture: the scope's battery with its percentage and a bolt while it
 * charges, the link quality dot, and the button that opens the settings.
 */
@Composable
fun ViewerTopBar(
    battery: Battery?,
    quality: ConnectionQuality,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.45f))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val batteryDescription = if (battery == null) {
            stringResource(R.string.viewer_battery_unknown_description)
        } else {
            stringResource(R.string.viewer_battery_description, batteryTextFor(battery))
        }
        Icon(
            painter = painterResource(batteryIconRes(batteryIconFor(battery))),
            contentDescription = batteryDescription,
            tint = Color.White,
        )
        Text(text = batteryTextFor(battery), color = Color.White)
        if (showsChargingBolt(battery)) {
            Icon(
                painter = painterResource(R.drawable.ic_bolt),
                contentDescription = stringResource(R.string.viewer_charging_description),
                tint = ReconnectingAmber,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.weight(1f))
        val qualityDescription = stringResource(
            when (quality) {
                ConnectionQuality.Streaming -> R.string.viewer_quality_streaming
                ConnectionQuality.Reconnecting -> R.string.viewer_quality_reconnecting
                ConnectionQuality.Down -> R.string.viewer_quality_down
            },
        )
        Spacer(
            Modifier
                .size(12.dp)
                .clip(CircleShape)
                .background(
                    when (quality) {
                        ConnectionQuality.Streaming -> StreamingGreen
                        ConnectionQuality.Reconnecting -> ReconnectingAmber
                        ConnectionQuality.Down -> DownGrey
                    },
                )
                .semantics { contentDescription = qualityDescription },
        )
        IconButton(onClick = onSettings) {
            Icon(
                painter = painterResource(R.drawable.ic_settings),
                contentDescription = stringResource(R.string.viewer_settings_button),
                tint = Color.White,
            )
        }
    }
}

private fun batteryIconRes(icon: BatteryIcon): Int = when (icon) {
    BatteryIcon.Unknown -> R.drawable.ic_battery_unknown
    BatteryIcon.Empty -> R.drawable.ic_battery_empty
    BatteryIcon.Low -> R.drawable.ic_battery_low
    BatteryIcon.Half -> R.drawable.ic_battery_half
    BatteryIcon.Full -> R.drawable.ic_battery_full
}
