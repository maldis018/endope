package dev.aldis.endope.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aldis.endope.ui.connect.ConnectScreen
import dev.aldis.endope.viewer.ScreenChoice
import dev.aldis.endope.viewer.ViewerScreen
import dev.aldis.endope.viewer.ViewerViewModel
import dev.aldis.endope.viewer.screenFor

/**
 * Root of the app UI: the Connect screen until the scope's network is up, then the viewer.
 *
 * Tapping Connect first asks for the runtime permissions the connector still needs, if any. Whatever the answer, the
 * connector is then asked for the network: it reports a denied permission as its own state, which the Connect screen
 * shows.
 */
@Composable
fun EndopeApp(viewModel: ViewerViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.connect()
    }
    when (val screen = screenFor(state.network)) {
        is ScreenChoice.Connect -> ConnectScreen(
            message = screen.message,
            onConnect = {
                val missing = viewModel.missingPermissions()
                if (missing.isEmpty()) viewModel.connect() else permissions.launch(missing.toTypedArray())
            },
            modifier = modifier,
        )
        ScreenChoice.Viewer -> ViewerScreen(state, modifier)
    }
}
