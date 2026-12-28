package dev.aldis.endope.viewer.picture

import dev.aldis.endope.protocol.Accel
import dev.aldis.endope.settings.ViewerSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val EPS = 0.001f

/** A sample whose roll is [degrees] (counts large enough to be used). */
private fun rollingAt(degrees: Double): Accel {
    val radians = Math.toRadians(degrees)
    return Accel(x = 0, y = Math.round(200 * Math.sin(radians)).toInt(), z = Math.round(200 * Math.cos(radians)).toInt())
}

private fun rotation(settings: ViewerSettings = ViewerSettings()) = PictureRotation().also { it.configure(settings) }

class PictureRotationTest {
    @Test
    fun `the picture is not turned before the first sample`() {
        assertEquals(0f, rotation().layerRotationDegrees, EPS)
    }

    @Test
    fun `a probe rolled a quarter turn turns the picture back the other way`() {
        val r = rotation()
        r.onFrame(true, rollingAt(90.0))
        assertEquals(-90f, r.layerRotationDegrees, EPS)
    }

    @Test
    fun `flipping the rotation turns the picture the opposite way`() {
        val r = rotation(ViewerSettings(flipRotation = true))
        r.onFrame(true, rollingAt(90.0))
        assertEquals(90f, r.layerRotationDegrees, EPS)
    }

    @Test
    fun `the upright offset is the reading that counts as level`() {
        val r = rotation(ViewerSettings(uprightOffsetDegrees = 90.0))
        r.onFrame(true, rollingAt(90.0))
        assertEquals(0f, r.layerRotationDegrees, EPS)
        r.onFrame(true, rollingAt(90.0))
        r.configure(ViewerSettings(uprightOffsetDegrees = 60.0))
        assertEquals(-30f, r.layerRotationDegrees, EPS)
    }

    @Test
    fun `an angle beyond a half turn is shown as the equivalent shorter turn`() {
        // Roll 170 with offset -170 asks for a correction of 340 counterclockwise: the same as 20 clockwise.
        val r = rotation(ViewerSettings(uprightOffsetDegrees = -170.0))
        r.onFrame(true, rollingAt(170.0))
        assertEquals(20f, r.layerRotationDegrees, 0.5f)
    }

    @Test
    fun `turning auto-rotate off returns the picture to 0 degrees and turning it on brings the angle back`() {
        val r = rotation()
        r.onFrame(true, rollingAt(90.0))
        r.configure(ViewerSettings(autoRotate = false))
        assertEquals(0f, r.layerRotationDegrees, EPS)
        r.onFrame(true, rollingAt(90.0))
        assertEquals(0f, r.layerRotationDegrees, EPS)
        r.configure(ViewerSettings(autoRotate = true))
        assertEquals(-90f, r.layerRotationDegrees, EPS)
    }

    @Test
    fun `a frame without a sample leaves the angle as it was`() {
        val r = rotation()
        r.onFrame(true, rollingAt(90.0))
        r.onFrame(true, null)
        assertEquals(-90f, r.layerRotationDegrees, EPS)
    }

    @Test
    fun `samples are smoothed so one noisy reading does not jerk the picture`() {
        val r = rotation()
        r.onFrame(true, rollingAt(0.0))
        r.onFrame(true, rollingAt(90.0))
        val angle = r.layerRotationDegrees
        assertTrue(angle < -5f && angle > -85f, "expected a partial turn, was $angle")
    }

    @Test
    fun `a probe pointing straight up does not move the picture`() {
        val r = rotation()
        r.onFrame(true, rollingAt(45.0))
        val before = r.layerRotationDegrees
        r.onFrame(true, Accel(x = 64, y = 3, z = -2))
        assertEquals(before, r.layerRotationDegrees, EPS)
    }

    @Test
    fun `clearing the picture forgets the old reading so the next sample sets the angle outright`() {
        val r = rotation()
        r.onFrame(true, rollingAt(0.0))
        r.onFrame(false, null)
        r.onFrame(true, rollingAt(90.0))
        assertEquals(-90f, r.layerRotationDegrees, EPS)
    }

    @Test
    fun `calibrating returns the offset to store and leaves the picture as it is until the setting arrives`() {
        val r = rotation()
        r.onFrame(true, rollingAt(40.0))
        val before = r.layerRotationDegrees
        val offset = r.calibrate()
        assertEquals(40.0, offset!!, 0.5)
        assertEquals(before, r.layerRotationDegrees, EPS)
        r.configure(ViewerSettings(uprightOffsetDegrees = offset))
        assertEquals(0f, r.layerRotationDegrees, EPS)
    }

    @Test
    fun `calibrating with no reading yet stores nothing`() {
        assertNull(rotation(ViewerSettings(uprightOffsetDegrees = 25.0)).calibrate())
    }

    @Test
    fun `calibrating while auto-rotate is off still stores the offset`() {
        val r = rotation(ViewerSettings(autoRotate = false))
        r.onFrame(true, rollingAt(70.0))
        assertEquals(70.0, r.calibrate()!!, 0.5)
    }

    @Test
    fun `normalizing turns whole turns into the range from minus 180 up to 180`() {
        assertEquals(-170.0, normalizeDegrees(190.0), 1e-9)
        assertEquals(170.0, normalizeDegrees(-190.0), 1e-9)
        assertEquals(10.0, normalizeDegrees(370.0), 1e-9)
        assertEquals(-45.0, normalizeDegrees(-45.0), 1e-9)
    }
}
