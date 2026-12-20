package dev.aldis.endope

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.aldis.endope.ui.EndopeApp
import dev.aldis.endope.ui.theme.EndopeTheme
import dev.aldis.endope.viewer.ViewerViewModel

class MainActivity : ComponentActivity() {
    private val viewModel: ViewerViewModel by viewModels { ViewerViewModel.Factory }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        viewModel.cameraHostOverride = intent.cameraHostOverride()
        setContent {
            EndopeTheme {
                EndopeApp(viewModel)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onStart()
    }

    override fun onStop() {
        super.onStop()
        // Rotating the phone stops this activity and starts a new one; the session should run through that.
        if (!isChangingConfigurations) viewModel.onStop()
    }
}
