package dev.aldis.endope.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.aldis.endope.ui.connect.ConnectScreen

/** Root of the app UI. Shows the Connect screen; tapping Connect does nothing until Phase 3. */
@Composable
fun EndopeApp(modifier: Modifier = Modifier) {
    ConnectScreen(onConnect = {}, modifier = modifier)
}
