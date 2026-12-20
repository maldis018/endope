package dev.aldis.endope.viewer.picture

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** The most the picture can be zoomed in, and the zoom of a picture that is not zoomed. */
internal const val MAX_ZOOM: Float = 4f
internal const val MIN_ZOOM: Float = 1f

/** The size in pixels the unzoomed picture is drawn at. */
internal data class PictureSize(val width: Float, val height: Float)

/**
 * The size the picture is drawn at inside a view of [viewWidth] by [viewHeight] pixels.
 *
 * Unmasked, the picture's diagonal is fitted to the shorter side of the view, so the picture stays inside the view
 * at every angle and does not pulse in size while it turns (the same rule as the desktop viewer). Masked, the picture
 * is the circle inscribed in the frame, which looks the same at every angle, so the frame's shorter side is fitted
 * instead and the picture comes out about 40% larger. In both cases the circle around the picture is exactly the
 * shorter side of the view across, which [PictureTransform.clampedTo] relies on.
 *
 * Returns a zero size when the frame or the view has no area.
 */
internal fun pictureSize(frameWidth: Int, frameHeight: Int, viewWidth: Int, viewHeight: Int, masked: Boolean): PictureSize {
    // A view with no area gives a zero size by itself, below; a frame with none would divide by zero.
    if (frameWidth <= 0 || frameHeight <= 0) return PictureSize(0f, 0f)
    val shorterView = min(viewWidth, viewHeight).toFloat()
    if (masked) return PictureSize(shorterView, shorterView)
    val scale = shorterView / hypot(frameWidth.toFloat(), frameHeight.toFloat())
    return PictureSize(frameWidth * scale, frameHeight * scale)
}

/**
 * Zoom and pan of the picture. [panX] and [panY] are the picture's offset from the middle of the view in pixels, with
 * the zoom applied about that middle.
 */
internal data class PictureTransform(val zoom: Float = MIN_ZOOM, val panX: Float = 0f, val panY: Float = 0f) {
    /**
     * The same transform with the zoom kept between [MIN_ZOOM] and [MAX_ZOOM] and the pan kept so the circle around
     * the picture, which is the shorter side of the view across when unzoomed, never leaves the view: a side the
     * zoomed circle does not fill the view on cannot be panned at all.
     *
     * The bound is the circle, not the picture's own outline, on purpose: it does not move as the picture turns, so
     * the picture is never pulled under the finger by the twisting probe. The cost is that an unmasked picture, whose
     * corners are inside the circle, can be panned until some of the view shows black.
     */
    fun clampedTo(viewWidth: Float, viewHeight: Float): PictureTransform {
        val clampedZoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val diameter = min(viewWidth, viewHeight) * clampedZoom
        val maxPanX = max(0f, (diameter - viewWidth) / 2)
        val maxPanY = max(0f, (diameter - viewHeight) / 2)
        return PictureTransform(clampedZoom, panX.coerceIn(-maxPanX, maxPanX), panY.coerceIn(-maxPanY, maxPanY))
    }

    /**
     * Applies one step of a pinch or drag. The point under the fingers' centroid ([centroidX], [centroidY], measured
     * from the middle of the view) stays under it while the zoom changes by [zoomChange], then the picture moves by
     * ([dragX], [dragY]). The result is clamped.
     */
    fun transformedBy(
        centroidX: Float,
        centroidY: Float,
        dragX: Float,
        dragY: Float,
        zoomChange: Float,
        viewWidth: Float,
        viewHeight: Float,
    ): PictureTransform {
        val newZoom = (zoom * zoomChange).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val ratio = newZoom / zoom
        return PictureTransform(
            zoom = newZoom,
            panX = centroidX - ratio * (centroidX - panX) + dragX,
            panY = centroidY - ratio * (centroidY - panY) + dragY,
        ).clampedTo(viewWidth, viewHeight)
    }
}
