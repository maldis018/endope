package dev.aldis.endope.protocol

import kotlin.math.atan2

/** Accelerometer samples with a roll magnitude below this are ignored (the probe points straight up or down). */
private const val MIN_ROLL_MAGNITUDE_COUNTS: Double = 20.0

/** How far each usable sample pulls the smoothed unit vector toward itself. */
private const val ROLL_SMOOTHING: Double = 0.35

private const val RADIANS_TO_DEGREES: Double = 180.0 / Math.PI

/**
 * Smooths the roll angle and applies calibration and direction, so the viewer can keep the picture upright.
 *
 * Smoothing is done on the unit vector rather than the angle, so it behaves across the -180/180 wrap.
 * This is a straight port of `RollFilter` in `viewer/live_view.py`. Not thread-safe.
 *
 * @param offsetDegrees roll reading that counts as upright
 * @param direction +1 or -1, the sign applied to the correction
 * @throws IllegalArgumentException when [direction] is not +1 or -1
 */
public class RollFilter(offsetDegrees: Double = 0.0, direction: Int = 1) {
    /** Roll reading that counts as upright. */
    public var offsetDegrees: Double = offsetDegrees

    /** The sign applied to the correction, +1 or -1. Anything else is rejected with [IllegalArgumentException]. */
    public var direction: Int = requireValidDirection(direction)
        set(value) {
            field = requireValidDirection(value)
        }

    private var cosPart: Double = 0.0
    private var sinPart: Double = 0.0
    private var hasSample: Boolean = false

    /** Feeds one sample. Ignored while the probe points straight up or down (small roll magnitude). */
    public fun update(accel: Accel) {
        val magnitude = accel.rollMagnitude
        if (magnitude < MIN_ROLL_MAGNITUDE_COUNTS) return
        val sampleCos = accel.z / magnitude
        val sampleSin = accel.y / magnitude
        if (!hasSample) {
            cosPart = sampleCos
            sinPart = sampleSin
            hasSample = true
            return
        }
        cosPart += ROLL_SMOOTHING * (sampleCos - cosPart)
        sinPart += ROLL_SMOOTHING * (sampleSin - sinPart)
    }

    /** The smoothed roll reading in degrees, or null before the first usable sample. */
    public val rollDegrees: Double?
        get() = if (hasSample) atan2(sinPart, cosPart) * RADIANS_TO_DEGREES else null

    /** The counter-clockwise rotation to apply to the frame for display; 0 before the first usable sample. */
    public val correctionDegrees: Double
        get() = rollDegrees?.let { direction * (it - offsetDegrees) } ?: 0.0

    /** Treats the current orientation as upright. Does nothing before the first usable sample. */
    public fun calibrate() {
        rollDegrees?.let { offsetDegrees = it }
    }

    /** Forgets the smoothed reading, so the next usable sample sets the angle afresh. Offset and direction are kept. */
    public fun reset() {
        hasSample = false
        cosPart = 0.0
        sinPart = 0.0
    }
}

private fun requireValidDirection(direction: Int): Int {
    require(direction == 1 || direction == -1) { "direction must be +1 or -1, was $direction" }
    return direction
}
