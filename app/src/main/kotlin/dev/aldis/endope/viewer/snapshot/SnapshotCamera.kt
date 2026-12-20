package dev.aldis.endope.viewer.snapshot

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import dev.aldis.endope.R
import dev.aldis.endope.settings.ViewerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private const val TAG = "Snapshots"

/**
 * What the viewer needs to take pictures: the state the shutter, the flash and the thumbnail draw from, and [shoot].
 * Use [rememberSnapshotCamera]. The decisions are in [SnapshotTaker] and [shutterEnabled]; this only joins them to the
 * screen.
 */
@Stable
internal class SnapshotCamera(
    private val taker: SnapshotTaker,
    private val scope: CoroutineScope,
    private val onHaptic: () -> Unit,
    private val onFailure: () -> Unit,
    savedUri: String?,
    private val onSaved: (String) -> Unit,
) {
    /** The newest saved picture, whose thumbnail is shown. */
    var lastUri by mutableStateOf(savedUri)
        private set

    /** A picture is being saved. */
    var saving by mutableStateOf(false)
        private set

    /** Counts shots, so the flash can start again for each. */
    var shots by mutableIntStateOf(0)
        private set

    /** Whether [shoot] has an effect now, given whether a picture is up. */
    fun enabled(hasPicture: Boolean): Boolean = shutterEnabled(hasPicture, saving)

    /** Flashes, ticks and saves [jpeg], the picture as received, shown turned by [rotationDegrees]. */
    fun shoot(jpeg: ByteArray?, settings: ViewerSettings, rotationDegrees: Float) {
        if (!enabled(hasPicture = jpeg != null)) return
        saving = true
        shots++
        onHaptic()
        scope.launch {
            val result = try {
                taker.take(jpeg, settings, rotationDegrees)
            } finally {
                saving = false
            }
            when (result) {
                is SnapshotResult.Saved -> {
                    lastUri = result.uri
                    onSaved(result.uri)
                }
                SnapshotResult.NoPicture, SnapshotResult.Failed -> onFailure()
            }
        }
    }
}

/** A [SnapshotCamera] that saves to Pictures/Endope, reports a failure on [snackbar], and remembers the last picture. */
@Composable
internal fun rememberSnapshotCamera(snackbar: SnackbarHostState): SnapshotCamera {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val failed = stringResource(R.string.snapshot_failed)
    // Saved across turning the tablet. A new session or the Connect screen starts without a thumbnail.
    var savedUri by rememberSaveable { mutableStateOf<String?>(null) }
    return remember(context, scope) {
        val taker = SnapshotTaker(
            renderer = BitmapSnapshotRenderer,
            writer = MediaStoreSnapshotWriter(context.contentResolver),
            log = { message, error -> Log.w(TAG, message, error) },
        )
        SnapshotCamera(
            taker = taker,
            scope = scope,
            onHaptic = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
            onFailure = { scope.launch { snackbar.showSnackbar(failed) } },
            savedUri = savedUri,
            onSaved = { savedUri = it },
        )
    }
}

/** Opens the saved picture at [uri] in the system viewer. False when no app can show it. */
internal fun openSnapshot(context: Context, uri: String): Boolean {
    val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri.toUri(), "image/jpeg")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        context.startActivity(view)
        true
    } catch (e: ActivityNotFoundException) {
        Log.w(TAG, "No app opens $uri", e)
        false
    }
}
