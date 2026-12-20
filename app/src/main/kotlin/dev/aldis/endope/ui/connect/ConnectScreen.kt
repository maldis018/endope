package dev.aldis.endope.ui.connect

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.aldis.endope.R
import dev.aldis.endope.ui.theme.EndopeTheme
import dev.aldis.endope.viewer.ConnectMessage

/**
 * The screen shown when there is no session: the app icon, one line of status and one primary button.
 *
 * [message] says where the connection stands, from the first launch to a failed or lost connection. While a request
 * is in flight the button is disabled and a progress indicator shows. The status line and the button are separate
 * composables so the layout does not change between states.
 */
@Composable
fun ConnectScreen(message: ConnectMessage, onConnect: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(modifier = Modifier.safeDrawingPadding()) {
            val scroll = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            if (maxWidth > maxHeight) {
                Row(
                    modifier = scroll.padding(horizontal = 32.dp),
                    horizontalArrangement = Arrangement.spacedBy(48.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ConnectIllustration()
                    Column(
                        modifier = Modifier.width(280.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        ConnectStatus(message)
                        ConnectButton(message, onConnect)
                    }
                }
            } else {
                Column(
                    modifier = scroll.padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
                ) {
                    ConnectIllustration()
                    Spacer(Modifier.size(8.dp))
                    ConnectStatus(message)
                    ConnectButton(message, onConnect)
                }
            }
        }
    }
}

/** The launcher icon artwork: the adaptive foreground on the brand color, clipped to a circle. */
@Composable
private fun ConnectIllustration(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(160.dp)
            .clip(CircleShape)
            .background(colorResource(R.color.ic_launcher_background)),
    ) {
        Image(
            painter = painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            // The adaptive canvas is 108 dp but only the central 72 dp is guaranteed visible, so
            // zoom the mark the way a launcher mask would.
            modifier = Modifier.fillMaxSize().scale(ADAPTIVE_CANVAS_TO_VISIBLE),
        )
    }
}

private const val ADAPTIVE_CANVAS_TO_VISIBLE = 108f / 72f

@Composable
private fun ConnectStatus(message: ConnectMessage, modifier: Modifier = Modifier) {
    val text = when (message) {
        ConnectMessage.Idle -> R.string.connect_status_idle
        ConnectMessage.Searching -> R.string.connect_status_searching
        ConnectMessage.NotFound -> R.string.connect_status_not_found
        ConnectMessage.Declined -> R.string.connect_status_declined
        ConnectMessage.WifiOff -> R.string.connect_status_wifi_off
        ConnectMessage.PermissionDenied -> R.string.connect_status_permission_denied
        ConnectMessage.Lost -> R.string.connect_status_lost
        ConnectMessage.VpnBlocking -> R.string.connect_status_vpn
    }
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = stringResource(text),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        // Keeps its space when hidden so the button does not jump when a search starts.
        Box(modifier = Modifier.size(32.dp)) {
            if (message.busy) CircularProgressIndicator()
        }
    }
}

@Composable
private fun ConnectButton(message: ConnectMessage, onConnect: () -> Unit, modifier: Modifier = Modifier) {
    val label = when (message) {
        ConnectMessage.NotFound,
        ConnectMessage.Declined,
        ConnectMessage.WifiOff,
        ConnectMessage.PermissionDenied,
        ConnectMessage.VpnBlocking,
        -> R.string.connect_button_retry
        else -> R.string.connect_button
    }
    Button(onClick = onConnect, enabled = !message.busy, modifier = modifier) {
        Text(stringResource(label))
    }
}

@Preview(showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun ConnectScreenPortraitPreview() {
    EndopeTheme { ConnectScreen(message = ConnectMessage.Idle, onConnect = {}) }
}

@Preview(showBackground = true, widthDp = 640, heightDp = 360)
@Composable
private fun ConnectScreenLandscapePreview() {
    EndopeTheme { ConnectScreen(message = ConnectMessage.Idle, onConnect = {}) }
}
