package dev.aldis.endope.protocol

import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RollFilterTest {
    /** A sample at the given roll angle with a large magnitude (roll = atan2(y, z)). */
    private fun sampleAt(degrees: Double, magnitude: Double = 1000.0): Accel {
        val radians = Math.toRadians(degrees)
        return Accel(0, (magnitude * sin(radians)).roundToInt(), (magnitude * cos(radians)).roundToInt())
    }

    @Test
    fun `has no roll and no correction before any usable sample`() {
        val filter = RollFilter(offsetDegrees = 12.0)

        assertNull(filter.rollDegrees)
        assertEquals(0.0, filter.correctionDegrees)
    }

    @Test
    fun `first sample sets the angle directly`() {
        val filter = RollFilter()

        filter.update(sampleAt(40.0))

        assertEquals(40.0, assertNotNull(filter.rollDegrees), 0.1)
    }

    @Test
    fun `second sample moves 0_35 of the way along the unit vector`() {
        val filter = RollFilter()

        filter.update(sampleAt(0.0))
        filter.update(sampleAt(90.0))

        // Vector (1, 0) pulled 0.35 toward (0, 1) gives (0.65, 0.35), which is 28.3 degrees.
        assertEquals(28.30, assertNotNull(filter.rollDegrees), 0.01)
    }

    @Test
    fun `smooths through 180 rather than through 0 across the wrap`() {
        val filter = RollFilter()

        filter.update(sampleAt(170.0))
        filter.update(sampleAt(-170.0))

        // Averaging the angles would give about 0; the unit vector stays near 180 (176.97 after one step).
        assertEquals(176.97, assertNotNull(filter.rollDegrees), 0.05)
    }

    @Test
    fun `ignores samples whose roll magnitude is under 20`() {
        val filter = RollFilter()
        filter.update(sampleAt(30.0))

        filter.update(Accel(0, 0, -19)) // magnitude 19, pointing the other way

        assertEquals(30.0, assertNotNull(filter.rollDegrees), 0.1)
    }

    @Test
    fun `a low magnitude sample alone leaves the filter without a roll`() {
        val filter = RollFilter()

        filter.update(Accel(500, 5, 5))

        assertNull(filter.rollDegrees)
    }

    @Test
    fun `accepts a sample whose roll magnitude is exactly 20`() {
        val filter = RollFilter()

        filter.update(Accel(0, 20, 0))

        assertEquals(90.0, assertNotNull(filter.rollDegrees), 0.001)
    }

    @Test
    fun `correction is the direction times the roll minus the offset`() {
        val forward = RollFilter(offsetDegrees = 10.0, direction = 1)
        val reversed = RollFilter(offsetDegrees = 10.0, direction = -1)

        forward.update(sampleAt(30.0))
        reversed.update(sampleAt(30.0))

        assertEquals(20.0, forward.correctionDegrees, 0.1)
        assertEquals(-20.0, reversed.correctionDegrees, 0.1)
    }

    @Test
    fun `calibrate makes the current orientation upright`() {
        val filter = RollFilter(offsetDegrees = 10.0, direction = -1)
        filter.update(sampleAt(55.0))

        filter.calibrate()

        assertEquals(assertNotNull(filter.rollDegrees), filter.offsetDegrees, 0.0)
        assertEquals(0.0, filter.correctionDegrees, 1e-9)
    }

    @Test
    fun `calibrate before any usable sample keeps the offset`() {
        val filter = RollFilter(offsetDegrees = 10.0)

        filter.calibrate()

        assertEquals(10.0, filter.offsetDegrees)
    }

    @Test
    fun `rejects a direction other than plus or minus 1 in the constructor`() {
        assertFailsWith<IllegalArgumentException> { RollFilter(direction = 0) }
        assertFailsWith<IllegalArgumentException> { RollFilter(direction = 2) }
    }

    @Test
    fun `rejects a direction other than plus or minus 1 when assigned and keeps the old one`() {
        val filter = RollFilter(direction = 1)

        assertFailsWith<IllegalArgumentException> { filter.direction = 0 }
        assertEquals(1, filter.direction)

        filter.direction = -1
        assertEquals(-1, filter.direction)
    }

    @Test
    fun `reset forgets the smoothed angle but keeps offset and direction`() {
        val filter = RollFilter(offsetDegrees = 10.0, direction = -1)
        filter.update(sampleAt(30.0))
        filter.update(sampleAt(60.0))

        filter.reset()

        assertNull(filter.rollDegrees)
        assertEquals(0.0, filter.correctionDegrees)
        assertEquals(10.0, filter.offsetDegrees)
        assertEquals(-1, filter.direction)

        filter.update(sampleAt(-80.0))
        assertEquals(-80.0, assertNotNull(filter.rollDegrees), 0.1)
    }
}
