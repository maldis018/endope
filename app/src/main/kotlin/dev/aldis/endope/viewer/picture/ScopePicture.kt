package dev.aldis.endope.viewer.picture

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import dev.aldis.endope.R
import dev.aldis.endope.protocol.Accel
import dev.aldis.endope.settings.ViewerSettings

/** How opaque the picture is while it is stale (the network is lost or the session is reconnecting). */
private const val DIMMED_ALPHA = 0.4f

/**
 * The scope's picture, kept upright by the roll filter, with pinch zoom, pan, double-tap reset and long-press
 * calibration. Fills the space it is given; the picture sits in the middle on whatever is behind it.
 *
 * Zoom and pan survive turning the tablet (the activity is recreated) but not the picture leaving composition, which
 * is what a new session does. The picture turns only by the offset in [settings]: a long press asks for a new offset
 * through [onCalibrated] and the picture changes once the caller has stored it.
 *
 * @param frame the newest picture, or null for nothing to draw yet
 * @param accel the accelerometer sample the shown [frame] carried, or null if it carried none
 * @param dimmed the picture is stale (the network is lost or the session is reconnecting): it stays up, dimmed
 * @param onCalibrated the user long-pressed to calibrate "this way up"; called with the offset to store
 * @param onRotationChanged the angle in degrees the picture is turned by (clockwise, as drawn) changed; snapshots
 * saved "as seen" are turned by the last one reported
 */
@Composable
fun ScopePicture(
    frame: ImageBitmap?,
    accel: Accel?,
    settings: ViewerSettings,
    dimmed: Boolean,
    onCalibrated: (uprightOffsetDegrees: Double) -> Unit,
    modifier: Modifier = Modifier,
    onRotationChanged: (degrees: Float) -> Unit = {},
) {
    val rotation = remember { PictureRotation() }
    var layerRotation by remember { mutableFloatStateOf(0f) }
    var transform by rememberSaveable(stateSaver = PictureTransformSaver) { mutableStateOf(PictureTransform()) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val currentOnCalibrated by rememberUpdatedState(onCalibrated)
    val currentOnRotationChanged by rememberUpdatedState(onRotationChanged)
    val haptics = LocalHapticFeedback.current

    // The settings go in before the sample, so the first sample is read with the right offset and direction.
    LaunchedEffect(settings.autoRotate, settings.uprightOffsetDegrees, settings.flipRotation) {
        rotation.configure(settings)
        layerRotation = rotation.layerRotationDegrees
    }
    LaunchedEffect(frame, accel) {
        rotation.onFrame(frameShown = frame != null, accel = accel)
        layerRotation = rotation.layerRotationDegrees
    }

    LaunchedEffect(layerRotation) { currentOnRotationChanged(layerRotation) }

    val alpha by animateFloatAsState(if (dimmed) DIMMED_ALPHA else 1f, label = "pictureAlpha")
    val density = LocalDensity.current

    // The long press and the TalkBack action both calibrate; the double tap and the other action both reset the zoom.
    val calibrate = {
        val offset = rotation.calibrate()
        if (offset != null) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            currentOnCalibrated(offset)
        }
        offset != null
    }
    val view = LocalView.current
    val calibratedMessage = stringResource(R.string.viewer_calibrated)
    val noTiltMessage = stringResource(R.string.viewer_calibrate_no_tilt)
    val resetZoom = { transform = PictureTransform() }
    val calibrateLabel = stringResource(R.string.viewer_action_calibrate)
    val resetZoomLabel = stringResource(R.string.viewer_action_reset_zoom)

    Box(
        modifier = modifier
            .clipToBounds()
            // The gestures cannot be done with TalkBack's, so the picture offers them as actions.
            .semantics(mergeDescendants = true) {
                customActions = listOf(
                    CustomAccessibilityAction(calibrateLabel) {
                        // Nothing to calibrate against before the first tilt reading: say so, and report the failure.
                        val done = calibrate()
                        announce(view, if (done) calibratedMessage else noTiltMessage)
                        done
                    },
                    CustomAccessibilityAction(resetZoomLabel) {
                        resetZoom()
                        true
                    },
                )
            }
            .onSizeChanged { viewSize = it }
            .pointerInput(viewSize) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    transform = transform.transformedBy(
                        centroidX = centroid.x - viewSize.width / 2f,
                        centroidY = centroid.y - viewSize.height / 2f,
                        dragX = pan.x,
                        dragY = pan.y,
                        zoomChange = zoom,
                        viewWidth = viewSize.width.toFloat(),
                        viewHeight = viewSize.height.toFloat(),
                    )
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { resetZoom() },
                    // The result matters only to the accessibility action.
                    onLongPress = { calibrate().let {} },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (frame != null) {
            val size = pictureSize(frame.width, frame.height, viewSize.width, viewSize.height, settings.circularMask)
            if (size.width > 0f) {
                // The view may have changed size (the tablet turned) since the transform was set, so clamp on use.
                val shown = transform.clampedTo(viewSize.width.toFloat(), viewSize.height.toFloat())
                Image(
                    bitmap = frame,
                    contentDescription = stringResource(R.string.viewer_picture_description),
                    modifier = Modifier
                        .requiredSize(with(density) { size.width.toDp() }, with(density) { size.height.toDp() })
                        .graphicsLayer {
                            scaleX = shown.zoom
                            scaleY = shown.zoom
                            translationX = shown.panX
                            translationY = shown.panY
                            rotationZ = layerRotation
                            this.alpha = alpha
                            // The mask is part of the layer, so it turns with the picture and its edge looks still.
                            clip = settings.circularMask
                            shape = CircleShape
                        },
                    contentScale = if (settings.circularMask) ContentScale.Crop else ContentScale.Fit,
                )
            }
        }
    }
}

/** Keeps zoom and pan across the activity being recreated, which turning the tablet does. */
private val PictureTransformSaver = listSaver<PictureTransform, Float>(
    save = { listOf(it.zoom, it.panX, it.panY) },
    restore = { PictureTransform(it[0], it[1], it[2]) },
)

/** Tells a TalkBack user what a custom action did, since its result is otherwise silent. */
@Suppress("DEPRECATION") // announceForAccessibility is deprecated in API 36 but has no replacement for a one-off result.
private fun announce(view: android.view.View, message: String) = view.announceForAccessibility(message)
