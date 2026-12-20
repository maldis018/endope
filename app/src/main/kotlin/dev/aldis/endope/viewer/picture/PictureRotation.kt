package dev.aldis.endope.viewer.picture

import dev.aldis.endope.protocol.Accel
import dev.aldis.endope.protocol.RollFilter
import dev.aldis.endope.settings.ViewerSettings

/**
 * Turns accelerometer samples into the angle the picture is drawn at, applying the viewer settings. Not thread-safe:
 * use it from the main thread.
 */
internal class PictureRotation {
    private val filter = RollFilter()
    private var autoRotate = true

    /** Takes the settings that change the angle. Changing them needs no reconnect; the next read reflects them. */
    fun configure(settings: ViewerSettings) {
        autoRotate = settings.autoRotate
        filter.offsetDegrees = settings.uprightOffsetDegrees
        filter.direction = if (settings.flipRotation) -1 else 1
    }

    /**
     * A frame was drawn, or the picture was cleared when [frameShown] is false (a new session, so the old reading is
     * stale and the next sample should set the angle afresh). A frame that carried no accelerometer sample leaves the
     * angle as it was.
     */
    fun onFrame(frameShown: Boolean, accel: Accel?) {
        if (!frameShown) {
            filter.reset()
        } else if (accel != null) {
            filter.update(accel)
        }
    }

    /**
     * The `graphicsLayer` rotation in degrees (clockwise, as Compose counts it), in the range -180 up to 180. The
     * roll filter's correction turns counterclockwise, so it is negated. 0 while auto-rotate is off or before the
     * first usable sample.
     */
    val layerRotationDegrees: Float
        get() = if (autoRotate) normalizeDegrees(-filter.correctionDegrees).toFloat() else 0f

    /**
     * Treats the current orientation as upright and returns the new offset to store, or null when there is no usable
     * reading yet (nothing was calibrated).
     */
    fun calibrate(): Double? {
        if (filter.rollDegrees == null) return null
        filter.calibrate()
        return filter.offsetDegrees
    }
}

/** [degrees] turned by whole turns into the range -180 up to 180. */
internal fun normalizeDegrees(degrees: Double): Double {
    return (degrees + 180.0).mod(360.0) - 180.0
}
