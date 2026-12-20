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

/**
 * The screen shown when there is no session: the app icon, one line of status and one primary button.
 *
 * Only the idle state exists for now. The status line and the button are separate composables so later
 * phases can swap in the connecting and failure states without reshaping the layout.
 */
@Composable
fun ConnectScreen(onConnect: () -> Unit, modifier: Modifier = Modifier) {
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
                        ConnectStatus()
                        ConnectButton(onConnect)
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
                    ConnectStatus()
                    ConnectButton(onConnect)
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
private fun ConnectStatus(modifier: Modifier = Modifier) {
    Text(
        text = stringResource(R.string.connect_status_idle),
        modifier = modifier,
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun ConnectButton(onConnect: () -> Unit, modifier: Modifier = Modifier) {
    Button(onClick = onConnect, modifier = modifier) {
        Text(stringResource(R.string.connect_button))
    }
}

@Preview(showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun ConnectScreenPortraitPreview() {
    EndopeTheme { ConnectScreen(onConnect = {}) }
}

@Preview(showBackground = true, widthDp = 640, heightDp = 360)
@Composable
private fun ConnectScreenLandscapePreview() {
    EndopeTheme { ConnectScreen(onConnect = {}) }
}
