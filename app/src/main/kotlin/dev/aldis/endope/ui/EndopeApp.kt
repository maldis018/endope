package dev.aldis.endope.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aldis.endope.ui.connect.ConnectScreen
import dev.aldis.endope.viewer.ScreenChoice
import dev.aldis.endope.viewer.ViewerScreen
import dev.aldis.endope.viewer.ViewerViewModel
import dev.aldis.endope.viewer.screenFor
import kotlinx.coroutines.launch

/**
 * Root of the app UI: the Connect screen until the scope's network is up, then the viewer.
 *
 * Tapping Connect first checks whether the phone is already on the scope's Wi-Fi; if not, it asks for the runtime
 * permissions the connector still needs, if any. The view model takes it from the answer
 * ([ViewerViewModel.onPermissionsAnswered]); a denied permission comes back as a state the Connect screen shows.
 */
@Composable
fun EndopeApp(viewModel: ViewerViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.onPermissionsAnswered()
    }
    when (val screen = screenFor(state.network, state.blocked, state.keepViewer, state.stillOnScopeWifi, state.reconnectBlocked)) {
        is ScreenChoice.Connect -> ConnectScreen(
            message = screen.message,
            onConnect = {
                scope.launch {
                    val missing = viewModel.onConnectTapped()
                    if (missing.isNotEmpty()) permissions.launch(missing.toTypedArray())
                }
            },
            modifier = modifier,
        )
        ScreenChoice.Viewer -> ViewerScreen(
            state,
            modifier,
            onSettingsChange = viewModel::updateSettings,
            latestJpeg = viewModel::latestJpeg,
            pictureCurrent = viewModel::isPictureCurrent,
            lowBattery = viewModel.lowBattery,
            onLeave = viewModel::leaveViewer,
        )
    }
}
