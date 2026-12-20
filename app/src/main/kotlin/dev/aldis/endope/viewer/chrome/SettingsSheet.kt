package dev.aldis.endope.viewer.chrome

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.aldis.endope.R
import dev.aldis.endope.settings.ViewerSettings
import dev.aldis.endope.viewer.formatFps
import kotlinx.coroutines.launch

/**
 * The settings bottom sheet. Every change goes out through [onChange] as a function from the old settings to the new, so
 * two quick taps never overwrite each other. The debug section starts collapsed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    settings: ViewerSettings,
    debug: DebugInfo,
    onChange: ((ViewerSettings) -> ViewerSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    // The sheet is its own window, which would apply the theme's status bar icons (dark on the light theme) over the
    // black viewer, so it is told which icons to draw.
    val icons = sheetBarIcons(darkTheme = isSystemInDarkTheme())
    val sheetState = rememberModalBottomSheetState()
    val scope = rememberCoroutineScope()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(
            // The sheet's own Back only collapses a fully expanded sheet to half height; ours closes it at once.
            shouldDismissOnBackPress = false,
            isAppearanceLightStatusBars = icons.darkStatusBarIcons,
            isAppearanceLightNavigationBars = icons.darkNavigationBarIcons,
        ),
    ) {
        BackHandler {
            // Slides the sheet away, then drops it; the sheet's own Back would only go from full to half height.
            scope.launch { sheetState.hide() }.invokeOnCompletion { if (!sheetState.isVisible) onDismiss() }
        }
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                stringResource(R.string.settings_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
            )
            SwitchRow(
                title = stringResource(R.string.settings_auto_rotate),
                detail = stringResource(R.string.settings_auto_rotate_detail),
                checked = settings.autoRotate,
                onCheckedChange = { on -> onChange { it.copy(autoRotate = on) } },
            )
            SwitchRow(
                title = stringResource(R.string.settings_circular_mask),
                detail = stringResource(R.string.settings_circular_mask_detail),
                checked = settings.circularMask,
                onCheckedChange = { on -> onChange { it.copy(circularMask = on) } },
            )
            SwitchRow(
                title = stringResource(R.string.settings_flip_rotation),
                detail = stringResource(R.string.settings_flip_rotation_detail),
                checked = settings.flipRotation,
                onCheckedChange = { on -> onChange { it.copy(flipRotation = on) } },
            )
            SwitchRow(
                title = stringResource(R.string.settings_keep_screen_on),
                detail = stringResource(R.string.settings_keep_screen_on_detail),
                checked = settings.keepScreenOn,
                onCheckedChange = { on -> onChange { it.copy(keepScreenOn = on) } },
            )
            SwitchRow(
                title = stringResource(R.string.settings_light),
                detail = stringResource(R.string.settings_light_detail),
                checked = settings.lightOn,
                onCheckedChange = { on -> onChange { it.copy(lightOn = on) } },
            )
            SwitchRow(
                title = stringResource(R.string.settings_snapshot_as_seen),
                detail = stringResource(R.string.settings_snapshot_as_seen_detail),
                checked = settings.snapshotAsSeen,
                onCheckedChange = { on -> onChange { it.copy(snapshotAsSeen = on) } },
            )
            OutlinedButton(onClick = { onChange(::resetCalibration) }) {
                Text(stringResource(R.string.settings_reset_calibration))
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            DebugSection(debug)
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text(
                stringResource(R.string.settings_about),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(stringResource(R.string.settings_about_version, debug.version))
        }
    }
}

/** The smallest touch target Android recommends. */
private val MIN_TOUCH_TARGET = 48.dp

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MIN_TOUCH_TARGET)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun DebugSection(debug: DebugInfo) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val state = stringResource(if (expanded) R.string.settings_debug_expanded else R.string.settings_debug_collapsed)
    Text(
        text = stringResource(R.string.settings_debug),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MIN_TOUCH_TARGET)
            .clickable(role = Role.Button) { expanded = !expanded }
            .semantics { stateDescription = state }
            .padding(vertical = 8.dp),
    )
    if (expanded) {
        Text(stringResource(R.string.settings_debug_fps, formatFps(debug.framesPerSecond)))
        Text(stringResource(R.string.settings_debug_dropped, debug.framesDropped))
        Text(stringResource(R.string.settings_debug_accel, formatAccel(debug.accel)))
        Text(
            stringResource(
                R.string.settings_debug_ssid,
                debug.ssid ?: stringResource(R.string.settings_debug_ssid_unknown),
            ),
        )
    }
}

/** The app's version name from the package info, or null if the system has none. */
fun appVersionName(context: Context): String? = try {
    val manager = context.packageManager
    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        manager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        manager.getPackageInfo(context.packageName, 0)
    }
    info.versionName
} catch (_: PackageManager.NameNotFoundException) {
    null
}
