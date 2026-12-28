package dev.aldis.endope.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import dev.aldis.endope.R
import dev.aldis.endope.protocol.Battery
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.settings.ViewerSettings
import dev.aldis.endope.viewer.chrome.DebugInfo
import dev.aldis.endope.viewer.chrome.SettingsSheet
import dev.aldis.endope.viewer.chrome.StatusChip
import dev.aldis.endope.viewer.chrome.ViewerTopBar
import dev.aldis.endope.viewer.chrome.appVersionName
import dev.aldis.endope.viewer.chrome.connectionQuality
import dev.aldis.endope.viewer.chrome.isPictureDimmed
import dev.aldis.endope.viewer.chrome.keepScreenOnFor
import dev.aldis.endope.viewer.chrome.lowBatteryStep
import dev.aldis.endope.viewer.chrome.statusChipFor
import dev.aldis.endope.viewer.picture.ScopePicture
import dev.aldis.endope.wifi.ScopeNetwork
import kotlinx.coroutines.launch

/**
 * The viewer: the newest picture on black, kept upright by the roll filter (see [ScopePicture]) with pinch zoom, pan,
 * double-tap reset and long-press calibration, with the translucent top bar over it, the settings sheet behind the
 * bar's button, a chip while the link is being won back (the last picture stays up, dimmed), a one-time low-battery
 * snackbar, and the screen held on while streaming.
 *
 * @param onSettingsChange applies a change to the stored viewer settings, from the sheet and from a long-press
 * calibration (which stores the new upright offset)
 */
@Composable
fun ViewerScreen(
    state: ViewerUiState,
    modifier: Modifier = Modifier,
    onSettingsChange: ((ViewerSettings) -> ViewerSettings) -> Unit = {},
) {
    LightSystemBarIcons()
    KeepScreenOn(keepScreenOnFor(state.session, state.settings))
    val quality = connectionQuality(state.network, state.session)
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val snackbarHost = remember { SnackbarHostState() }
    LowBatterySnackbar(state.battery, snackbarHost)

    Box(modifier = modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        val frame = state.frame
        if (frame != null) {
            ScopePicture(
                frame = frame,
                accel = state.accel,
                settings = state.settings,
                dimmed = isPictureDimmed(quality),
                onCalibrated = { offset -> onSettingsChange { it.copy(uprightOffsetDegrees = offset) } },
                modifier = Modifier.fillMaxSize(),
            )
        }
        statusChipFor(quality, hasPicture = frame != null)?.let { chip ->
            Surface(
                modifier = Modifier.align(Alignment.Center),
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.7f),
                contentColor = Color.White,
            ) {
                Text(
                    text = stringResource(
                        when (chip) {
                            StatusChip.Reconnecting -> R.string.viewer_chip_reconnecting
                            StatusChip.Connecting -> R.string.viewer_chip_connecting
                        },
                    ),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        ViewerTopBar(
            battery = state.battery,
            quality = quality,
            onSettings = { showSettings = true },
            modifier = Modifier.align(Alignment.TopCenter),
        )
        Text(
            text = readoutText(state),
            color = Color.White,
            fontSize = 12.sp,
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
        )
        SnackbarHost(snackbarHost, modifier = Modifier.align(Alignment.BottomCenter))
    }

    if (showSettings) {
        val context = LocalContext.current
        val unknown = stringResource(R.string.settings_version_unknown)
        SettingsSheet(
            settings = state.settings,
            debug = DebugInfo(
                framesPerSecond = state.framesPerSecond,
                framesDropped = state.framesDropped,
                accel = state.accel,
                ssid = (state.network as? ScopeNetwork.Connected)?.ssid,
                version = appVersionName(context) ?: unknown,
            ),
            onChange = onSettingsChange,
            onDismiss = { showSettings = false },
        )
    }
}

/**
 * Shows the low-battery snackbar when [lowBatteryStep] says so. The armed flag is saved, so turning the phone, which
 * rebuilds the screen but keeps the session and its battery reading, does not show the snackbar again.
 */
@Composable
private fun LowBatterySnackbar(battery: Battery?, host: SnackbarHostState) {
    var armed by rememberSaveable { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    val message = stringResource(R.string.viewer_low_battery, battery?.percent ?: 0)
    LaunchedEffect(battery) {
        val step = lowBatteryStep(armed, battery)
        armed = step.armed
        if (step.show) scope.launch { host.showSnackbar(message) }
    }
}

/** Holds the screen on while [keepOn] is true. */
@Composable
private fun KeepScreenOn(keepOn: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, keepOn) {
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = false }
    }
}

@Composable
private fun readoutText(state: ViewerUiState): String {
    val label = when (readoutLabel(state.network, state.session, state.frame != null, state.decodeFailures)) {
        ReadoutLabel.Connecting -> stringResource(R.string.viewer_state_connecting)
        ReadoutLabel.Live -> stringResource(R.string.viewer_state_live)
        ReadoutLabel.Reconnecting -> stringResource(R.string.viewer_state_reconnecting)
        ReadoutLabel.Stopped -> stringResource(R.string.viewer_state_stopped)
        ReadoutLabel.CannotDecode -> stringResource(R.string.viewer_state_cannot_decode)
        ReadoutLabel.Failed -> stringResource(
            R.string.viewer_state_failed,
            (state.session as? SessionState.Failed)?.reason.orEmpty(),
        )
    }
    val readout = stringResource(R.string.viewer_readout, label, formatFps(state.framesPerSecond))
    return if (state.decodeFailures > 0) {
        readout + "  " + stringResource(R.string.viewer_skipped, state.decodeFailures)
    } else {
        readout
    }
}

/** The viewer is black under the system bars, so their icons must be light whatever the system theme is. */
@Composable
private fun LightSystemBarIcons() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? android.app.Activity)?.window
        if (window == null) {
            onDispose {}
        } else {
            val controller = WindowCompat.getInsetsController(window, view)
            val wasLight = controller.isAppearanceLightStatusBars
            val wasLightNav = controller.isAppearanceLightNavigationBars
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
            onDispose {
                controller.isAppearanceLightStatusBars = wasLight
                controller.isAppearanceLightNavigationBars = wasLightNav
            }
        }
    }
}
