package dev.aldis.endope.ui.connect

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.Settings
import android.util.Log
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.aldis.endope.R
import dev.aldis.endope.ui.theme.EndopeTheme
import dev.aldis.endope.viewer.ConnectMessage

/**
 * The screen shown when there is no session: the app icon, a short headline with one line of advice, and one primary
 * button.
 *
 * [message] says where the connection stands, from the first launch to a failed or lost connection; [connectPresentation]
 * picks the button and an optional link to the system settings page that can fix the cause. While a request is in
 * flight the button is disabled and a progress indicator shows. The status and the button are separate composables
 * so the layout does not change between states. [onOpenSettings] opens a settings page for a helper link; the default
 * starts the system page.
 */
@Composable
fun ConnectScreen(
    message: ConnectMessage,
    onConnect: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSettings: (ConnectHelper) -> Unit = rememberSettingsOpener(),
) {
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
                        ConnectActions(message, onConnect, onOpenSettings)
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
                    ConnectActions(message, onConnect, onOpenSettings)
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

/**
 * The headline and advice for [message]. The pair is one live region, so TalkBack announces it when the state changes
 * (a search starting, a failure arriving) without the user having to find it.
 */
@Composable
private fun ConnectStatus(message: ConnectMessage, modifier: Modifier = Modifier) {
    val presentation = connectPresentation(message)
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(
            modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(presentation.headline),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(presentation.detail),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        // Keeps its space when hidden so the button does not jump when a search starts. The headline already says a
        // search is running, so the spinner stays out of the accessibility tree.
        Box(modifier = Modifier.size(32.dp).clearAndSetSemantics {}) {
            if (message.busy) CircularProgressIndicator()
        }
    }
}

/** The main button for [message] and, when [connectPresentation] has one, the quiet link to a system settings page. */
@Composable
private fun ConnectActions(
    message: ConnectMessage,
    onConnect: () -> Unit,
    onOpenSettings: (ConnectHelper) -> Unit,
    modifier: Modifier = Modifier,
) {
    val presentation = connectPresentation(message)
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(onClick = onConnect, enabled = presentation.actionEnabled) {
            Text(
                stringResource(
                    when (presentation.action) {
                        ConnectAction.Connect -> R.string.connect_button
                        ConnectAction.TryAgain -> R.string.connect_button_retry
                    },
                ),
            )
        }
        presentation.helper?.let { helper ->
            TextButton(onClick = { onOpenSettings(helper) }) {
                Text(
                    stringResource(
                        when (helper) {
                            ConnectHelper.WifiSettings -> R.string.connect_helper_wifi_settings
                            ConnectHelper.AppSettings -> R.string.connect_helper_app_settings
                            ConnectHelper.VpnSettings -> R.string.connect_helper_vpn_settings
                        },
                    ),
                )
            }
        }
    }
}

/**
 * Opens the system settings page for a helper link. A phone whose Settings app lacks that page gets the main Settings
 * screen instead, so the tap always goes somewhere; only a phone with no Settings at all logs it and stays put.
 */
@Composable
private fun rememberSettingsOpener(): (ConnectHelper) -> Unit {
    val context = LocalContext.current
    return remember(context) {
        { helper ->
            val intent = when (helper) {
                ConnectHelper.WifiSettings -> Intent(Settings.ACTION_WIFI_SETTINGS)
                ConnectHelper.VpnSettings -> Intent(Settings.ACTION_VPN_SETTINGS)
                ConnectHelper.AppSettings -> Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                )
            }
            try {
                context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Log.w("ConnectScreen", "No settings page for $helper, opening Settings", e)
                try {
                    context.startActivity(Intent(Settings.ACTION_SETTINGS))
                } catch (e: ActivityNotFoundException) {
                    Log.w("ConnectScreen", "No Settings app", e)
                }
            }
        }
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

@Preview(showBackground = true, widthDp = 360, heightDp = 640, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun ConnectScreenVpnDarkPreview() {
    EndopeTheme { ConnectScreen(message = ConnectMessage.VpnBlocking, onConnect = {}) }
}
