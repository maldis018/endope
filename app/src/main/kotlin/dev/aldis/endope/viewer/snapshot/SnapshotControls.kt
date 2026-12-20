package dev.aldis.endope.viewer.snapshot

import android.util.Log
import android.util.Size
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.aldis.endope.R
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val FLASH_PEAK_ALPHA = 0.6f
private const val FLASH_MILLIS = 220
private const val DISABLED_ALPHA = 0.4f
private const val TOGGLE_OFF_ALPHA = 0.5f
private const val TAG = "SnapshotControls"

/** The shutter's diameter in dp, the widest control; the landscape rail is sized from it. */
internal const val SHUTTER_SIZE_DP = 76f

/**
 * The shutter with the thumbnail of the last picture before it and the auto-rotate toggle after it: left to right, or
 * top to bottom when [vertical] (the landscape layout puts the column down the right side).
 *
 * Every control is at least 48 dp square and says what it does to TalkBack.
 *
 * @param shutterEnabled whether the shutter works (see [shutterEnabled])
 * @param thumbnailUri the content URI of the last saved picture, or null before the first
 */
@Composable
internal fun SnapshotControls(
    shutterEnabled: Boolean,
    onShutter: () -> Unit,
    thumbnailUri: String?,
    onThumbnail: (uri: String) -> Unit,
    autoRotate: Boolean,
    onAutoRotateChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
) {
    val controls = @Composable {
        Thumbnail(thumbnailUri, onThumbnail)
        Shutter(shutterEnabled, onShutter)
        AutoRotateToggle(autoRotate, onAutoRotateChange)
    }
    if (vertical) {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) { controls() }
    } else {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) { controls() }
    }
}

/** A switch, not a checkbox, since it turns a setting on and off; TalkBack adds its on/off state. */
@Composable
private fun AutoRotateToggle(autoRotate: Boolean, onChange: (Boolean) -> Unit) {
    Box(
        modifier = Modifier
            .size(56.dp)
            .clip(CircleShape)
            .toggleable(value = autoRotate, role = Role.Switch, onValueChange = onChange),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_auto_rotate),
            contentDescription = stringResource(R.string.snapshot_auto_rotate),
            tint = Color.White.copy(alpha = if (autoRotate) 1f else TOGGLE_OFF_ALPHA),
        )
    }
}

@Composable
private fun Shutter(enabled: Boolean, onClick: () -> Unit) {
    val description = stringResource(R.string.snapshot_shutter)
    Box(
        modifier = Modifier
            .size(SHUTTER_SIZE_DP.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clip(CircleShape)
            .border(4.dp, Color.White, CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            // The control has no text, so the name is its description; a disabled shutter is announced as disabled.
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(58.dp).background(Color.White, CircleShape))
    }
}

@Composable
private fun Thumbnail(uri: String?, onClick: (String) -> Unit) {
    if (uri == null) {
        // Keeps the shutter in the middle before the first picture.
        Box(Modifier.size(56.dp))
        return
    }
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) { loadThumbnail(context, uri) }
    }
    val shape = RoundedCornerShape(8.dp)
    val description = stringResource(R.string.snapshot_thumbnail)
    Box(
        modifier = Modifier
            .size(56.dp)
            .clip(shape)
            .border(2.dp, Color.White, shape)
            .clickable(role = Role.Button) { onClick(uri) }
            // On the button, not the image, so it is there while the thumbnail is still loading.
            .semantics { contentDescription = description },
    ) {
        bitmap?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private fun loadThumbnail(context: android.content.Context, uri: String): ImageBitmap? = try {
    context.contentResolver.loadThumbnail(uri.toUri(), Size(168, 168), null).asImageBitmap()
} catch (e: IOException) {
    // The picture may have been deleted since; the thumbnail then stays an empty frame.
    Log.w(TAG, "No thumbnail for $uri", e)
    null
}

/**
 * A brief white flash over the whole viewer each time [shots] goes up while this is on screen (see [flashDue]). Draws
 * nothing and takes no touches.
 */
@Composable
internal fun SnapshotFlash(shots: Int, modifier: Modifier = Modifier) {
    val alpha = remember { Animatable(0f) }
    val shotsAtStart = remember { shots }
    LaunchedEffect(shots) {
        if (flashDue(shotsAtStart, shots)) {
            alpha.snapTo(FLASH_PEAK_ALPHA)
            alpha.animateTo(0f, tween(FLASH_MILLIS))
        }
    }
    Box(modifier.fillMaxSize().graphicsLayer { this.alpha = alpha.value }.background(Color.White))
}
