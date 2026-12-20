package dev.aldis.endope.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import dev.aldis.endope.R
import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.settings.ViewerSettings
import dev.aldis.endope.viewer.picture.ScopePicture
import dev.aldis.endope.viewer.picture.isPictureDimmed

/**
 * The viewer: the newest picture on black, kept upright by the roll filter (see [ScopePicture]) with pinch zoom, pan,
 * double-tap reset and long-press calibration, and a small readout of the session state and frame rate.
 *
 * @param onSettingsChange applies a change to the stored viewer settings; a long-press calibration uses it to store
 * the new upright offset
 */
@Composable
fun ViewerScreen(
    state: ViewerUiState,
    modifier: Modifier = Modifier,
    onSettingsChange: ((ViewerSettings) -> ViewerSettings) -> Unit = {},
) {
    LightSystemBarIcons()
    Box(modifier = modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        val frame = state.frame
        if (frame != null) {
            ScopePicture(
                frame = frame,
                accel = state.accel,
                settings = state.settings,
                dimmed = isPictureDimmed(state.network, state.session, hasFrame = true),
                onCalibrated = { offset -> onSettingsChange { it.copy(uprightOffsetDegrees = offset) } },
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(
            text = readoutText(state),
            color = Color.White,
            fontSize = 12.sp,
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
        )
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
