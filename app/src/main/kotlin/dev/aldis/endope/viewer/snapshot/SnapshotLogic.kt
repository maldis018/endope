package dev.aldis.endope.viewer.snapshot

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

// The decisions behind snapshots, as plain functions so they run in JVM tests. Android only does the drawing and saving.

/**
 * The shutter works when there is a picture to save, the one before it is not still being saved, and the link is [live]
 * (streaming), so a stale picture kept up while reconnecting is not saved as if it were current.
 */
internal fun shutterEnabled(hasPicture: Boolean, saving: Boolean, live: Boolean = true): Boolean =
    hasPicture && !saving && live

/**
 * Whether the flash is due: only for a shot taken while the screen has been on, that is, when [shots] has risen above
 * [shotsAtStart], the count the screen found when it appeared. A screen rebuilt after a shot (the tablet turned) finds
 * the count already above zero and must not flash for it.
 */
internal fun flashDue(shotsAtStart: Int, shots: Int): Boolean = shots > shotsAtStart

/** Width and height in pixels of a saved picture. */
internal data class SnapshotSize(val width: Int, val height: Int)

/** Float error must not add a pixel: a quarter turn of a 480 pixel frame is 480.00000000000006 wide in doubles. */
private const val SIZE_TOLERANCE = 1e-6

/**
 * The size of a snapshot "as seen" of a [frameWidth] by [frameHeight] frame turned by [rotationDegrees].
 *
 * Unmasked, it is the bounding box of the turned frame, so the whole frame is in the picture and nothing but the
 * corners the turn leaves empty is black; an unturned frame keeps its own size. Masked, it is the square the circle
 * inscribed in the frame fits, which looks the same at every angle.
 *
 * @throws IllegalArgumentException when the frame has no area or the angle is not a finite number
 */
internal fun snapshotSize(frameWidth: Int, frameHeight: Int, rotationDegrees: Double, masked: Boolean): SnapshotSize {
    require(frameWidth > 0 && frameHeight > 0) { "The frame has no area: $frameWidth x $frameHeight" }
    require(rotationDegrees.isFinite()) { "The angle is not a number: $rotationDegrees" }
    if (masked) {
        val side = min(frameWidth, frameHeight)
        return SnapshotSize(side, side)
    }
    val radians = Math.toRadians(rotationDegrees)
    val c = abs(cos(radians))
    val s = abs(sin(radians))
    val width = frameWidth * c + frameHeight * s
    val height = frameWidth * s + frameHeight * c
    return SnapshotSize(ceil(width - SIZE_TOLERANCE).toInt(), ceil(height - SIZE_TOLERANCE).toInt())
}

private val STAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)

/**
 * Makes the file names `Endope_yyyyMMdd_HHmmss.jpg`, where a second picture in the same second gets `_1` before the
 * extension, a third `_2`, and so on. Not thread-safe.
 */
internal class SnapshotNamer {
    private var lastStamp: String? = null
    private var repeats = 0

    /** The name for a picture taken at [time]. */
    fun next(time: LocalDateTime): String {
        val stamp = STAMP_FORMAT.format(time)
        repeats = if (stamp == lastStamp) repeats + 1 else 0
        lastStamp = stamp
        val suffix = if (repeats == 0) "" else "_$repeats"
        return "Endope_$stamp$suffix.jpg"
    }
}
