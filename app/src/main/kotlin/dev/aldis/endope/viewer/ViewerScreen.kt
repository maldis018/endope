package dev.aldis.endope.viewer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.aldis.endope.R
import dev.aldis.endope.protocol.Battery
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.settings.ViewerSettings
import dev.aldis.endope.viewer.chrome.ConnectionQuality
import dev.aldis.endope.viewer.chrome.DebugInfo
import dev.aldis.endope.viewer.chrome.SIDE_RAIL_WIDTH_DP
import dev.aldis.endope.viewer.chrome.SettingsSheet
import dev.aldis.endope.viewer.chrome.StatusChip
import dev.aldis.endope.viewer.chrome.ViewerLayout
import dev.aldis.endope.viewer.chrome.ViewerTopBar
import dev.aldis.endope.viewer.chrome.appVersionName
import dev.aldis.endope.viewer.chrome.batteryWhileLinked
import dev.aldis.endope.viewer.chrome.connectionQuality
import dev.aldis.endope.viewer.chrome.isPictureDimmed
import dev.aldis.endope.viewer.chrome.keepScreenOnFor
import dev.aldis.endope.viewer.chrome.lowBatteryStep
import dev.aldis.endope.viewer.chrome.statusChipFor
import dev.aldis.endope.viewer.chrome.viewerLayoutFor
import dev.aldis.endope.viewer.picture.ScopePicture
import dev.aldis.endope.viewer.snapshot.SnapshotControls
import dev.aldis.endope.viewer.snapshot.SnapshotFlash
import dev.aldis.endope.viewer.snapshot.openSnapshot
import dev.aldis.endope.viewer.snapshot.shutterEnabled
import dev.aldis.endope.viewer.snapshot.SnapshotViewModel
import dev.aldis.endope.wifi.ScopeNetwork
import kotlinx.coroutines.launch

/**
 * The viewer: the newest picture on black, kept upright by the roll filter (see [ScopePicture]) with pinch zoom, pan,
 * double-tap reset and long-press calibration, with the translucent top bar over it, the settings sheet behind the
 * bar's button, a chip while the link is being won back (the last picture stays up, dimmed), a one-time low-battery
 * snackbar, the screen held on while streaming, and at the bottom the shutter (see [SnapshotViewModel]) with the
 * thumbnail of the last picture and the auto-rotate toggle.
 *
 * In an area wide enough to leave room beside the picture ([viewerLayoutFor] returns [ViewerLayout.SideRails]) the bar
 * becomes a column on the left and the shutter controls a column on the right, so neither covers the picture.
 *
 * @param onSettingsChange applies a change to the stored viewer settings, from the sheet, from the auto-rotate toggle
 * and from a long-press calibration (which stores the new upright offset)
 * @param latestJpeg the JPEG of the picture shown, as received, for the shutter; null when there is none
 * @param pictureCurrent whether the picture is current enough to save, read from the live state when the shutter is
 * tapped (see [ViewerViewModel.isPictureCurrent]); the shutter's look comes from the state drawn
 * @param onLeave Back with no sheet open: leave the viewer for the Connect screen and give the network back. With the
 * sheet open, Back closes the sheet instead (see [SettingsSheet]).
 */
@Composable
fun ViewerScreen(
    state: ViewerUiState,
    modifier: Modifier = Modifier,
    onSettingsChange: ((ViewerSettings) -> ViewerSettings) -> Unit = {},
    latestJpeg: () -> ByteArray? = { null },
    pictureCurrent: () -> Boolean = { false },
    onLeave: () -> Unit = {},
) {
    LightSystemBarIcons()
    KeepScreenOn(keepScreenOnFor(state.session, state.settings))
    val quality = connectionQuality(state.network, state.session, state.connectionLost, state.frameStale)
    // A reading from before an outage says nothing about the scope now.
    val battery = batteryWhileLinked(state.battery, quality)
    var showSettings by rememberSaveable { mutableStateOf(false) }
    // The sheet is a dialog with its own back handling, but this one must stay out of its way while it is open.
    BackHandler(enabled = !showSettings, onBack = onLeave)
    val snackbarHost = remember { SnackbarHostState() }
    // The raw reading, not the one the bar shows: the bar goes unknown during a stall, which must not re-arm the warning.
    LowBatterySnackbar(state.battery, snackbarHost)
    val camera = viewModel<SnapshotViewModel>(factory = SnapshotViewModel.Factory).camera
    val cameraState by camera.state.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    val saveFailed = stringResource(R.string.snapshot_failed)
    LaunchedEffect(camera) {
        while (true) {
            camera.awaitFailure()
            snackbarHost.showSnackbar(saveFailed)
            camera.failureShown()
        }
    }
    var rotationDegrees by remember { mutableFloatStateOf(0f) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val noViewer = stringResource(R.string.snapshot_no_viewer)

    BoxWithConstraints(modifier = modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        val layout = viewerLayoutFor(maxWidth.value, maxHeight.value)
        val rails = layout == ViewerLayout.SideRails
        val frame = state.frame
        if (frame != null) {
            ScopePicture(
                frame = frame,
                accel = state.accel,
                settings = state.settings,
                dimmed = isPictureDimmed(quality),
                onCalibrated = { offset -> onSettingsChange { it.copy(uprightOffsetDegrees = offset) } },
                modifier = Modifier.fillMaxSize(),
                onRotationChanged = { rotationDegrees = it },
            )
        }
        statusChipFor(quality, hasPicture = frame != null)?.let { chip ->
            Surface(
                // A live region, so TalkBack says "Reconnecting" when the link drops, without a touch.
                modifier = Modifier.align(Alignment.Center).semantics { liveRegion = LiveRegionMode.Polite },
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.7f),
                contentColor = Color.White,
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(
                            when (chip) {
                                StatusChip.Reconnecting -> R.string.viewer_chip_reconnecting
                                StatusChip.Connecting -> R.string.viewer_chip_connecting
                                StatusChip.Lost -> R.string.viewer_chip_lost
                            },
                        ),
                    )
                    if (chip == StatusChip.Lost) {
                        Text(text = stringResource(R.string.viewer_chip_lost_hint), fontSize = 12.sp)
                    }
                }
            }
        }
        // Stacked: a bar across the top and the shutter row at the bottom. Side rails (landscape): the status column
        // on the left and the shutter column on the right, over the black beside the picture.
        ViewerTopBar(
            battery = battery,
            quality = quality,
            onSettings = { showSettings = true },
            modifier = Modifier.align(if (rails) Alignment.CenterStart else Alignment.TopCenter),
            vertical = rails,
        )
        SnapshotFlash(cameraState.shots)
        // A stale picture, kept up while the link is being won back or after the camera went quiet, must not be saved
        // as if it were current.
        val live = quality == ConnectionQuality.Streaming
        val controls = @Composable { modifier: Modifier ->
            SnapshotControls(
                shutterEnabled = shutterEnabled(
                    hasPicture = frame != null,
                    saving = cameraState.saving,
                    live = live,
                ),
                onShutter = {
                    if (camera.shoot(latestJpeg(), state.settings, rotationDegrees, live = pictureCurrent())) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                },
                thumbnailUri = cameraState.lastUri,
                onThumbnail = { uri ->
                    if (!openSnapshot(context, uri)) scope.launch { snackbarHost.showSnackbar(noViewer) }
                },
                autoRotate = state.settings.autoRotate,
                onAutoRotateChange = { on -> onSettingsChange { it.copy(autoRotate = on) } },
                modifier = modifier,
                vertical = rails,
            )
        }
        Column(
            modifier = Modifier.align(Alignment.BottomCenter),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            SnackbarHost(snackbarHost)
            Text(text = readoutText(state), color = Color.White, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            if (!rails) controls(Modifier.padding(bottom = 16.dp))
        }
        if (rails) controls(Modifier.align(Alignment.CenterEnd).width(SIDE_RAIL_WIDTH_DP.dp))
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
    val label = when (
        readoutLabel(
            state.network,
            state.session,
            state.frame != null,
            state.decodeFailures,
            state.connectionLost,
            state.frameStale,
        )
    ) {
        ReadoutLabel.Connecting -> stringResource(R.string.viewer_state_connecting)
        ReadoutLabel.Live -> stringResource(R.string.viewer_state_live)
        ReadoutLabel.Reconnecting -> stringResource(R.string.viewer_state_reconnecting)
        ReadoutLabel.ConnectionLost -> stringResource(R.string.viewer_state_lost)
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
