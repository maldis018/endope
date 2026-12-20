package dev.aldis.endope.protocol

import kotlin.math.atan2
import kotlin.math.hypot

/**
 * One accelerometer sample in sensor counts (about 64 to 72 per g). X runs along the probe; y and z give the roll
 * around it.
 */
public data class Accel(val x: Int, val y: Int, val z: Int) {
    /** Length of the (y, z) vector; small values mean the probe points up or down and the roll is unreliable. */
    public val rollMagnitude: Double get() = hypot(y.toDouble(), z.toDouble())

    /** Roll around the probe axis in degrees, `atan2(y, z)`, in the range -180 to 180. */
    public val rollDegrees: Double get() = Math.toDegrees(atan2(y.toDouble(), z.toDouble()))
}

private const val AXIS_MASK: Long = 0x1FF
private const val X_SHIFT: Int = 20
private const val Y_SHIFT: Int = 10
private const val Z_SHIFT: Int = 0
private const val SIGN_OFFSET: Int = 9

/**
 * Unpacks the accelerometer word, the u32 at offset 6 of a picture fragment header. Same layout as `decode_accel` in
 * `viewer/live_view.py`: z is bits 0 to 8 with its sign in bit 9, y bits 10 to 18 with sign bit 19, x bits 20 to 28
 * with sign bit 29. A set sign bit means negative. Bits above 29 are ignored.
 *
 * @param word the u32 as an unsigned value in a Long.
 */
public fun decodeAccel(word: Long): Accel {
    fun axis(shift: Int): Int {
        val value = ((word shr shift) and AXIS_MASK).toInt()
        return if (((word shr (shift + SIGN_OFFSET)) and 1L) != 0L) -value else value
    }
    return Accel(x = axis(X_SHIFT), y = axis(Y_SHIFT), z = axis(Z_SHIFT))
}
