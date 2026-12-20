package dev.aldis.endope

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.aldis.endope.ui.EndopeApp
import dev.aldis.endope.ui.theme.EndopeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            EndopeTheme {
                EndopeApp()
            }
        }
    }
}
