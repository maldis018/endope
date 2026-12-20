package dev.aldis.endope.viewer.snapshot

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SnapshotLogicTest {
    @Test
    fun `the shutter works only with a picture and no save in progress`() {
        assertEquals(true, shutterEnabled(hasPicture = true, saving = false, live = true))
        assertEquals(false, shutterEnabled(hasPicture = false, saving = false, live = true), "nothing to save")
        assertEquals(
            false,
            shutterEnabled(hasPicture = true, saving = true, live = true),
            "the last one is still being saved",
        )
        assertEquals(false, shutterEnabled(hasPicture = false, saving = true, live = true))
    }

    @Test
    fun `the shutter is off while the link is not live`() {
        assertEquals(false, shutterEnabled(hasPicture = true, saving = false, live = false), "the picture is stale")
        assertEquals(true, shutterEnabled(hasPicture = true, saving = false, live = true))
    }

    @Test
    fun `the flash is due only for a shot taken while the screen was up`() {
        assertEquals(false, flashDue(shotsAtStart = 0, shots = 0), "nothing shot yet")
        assertEquals(false, flashDue(shotsAtStart = 3, shots = 3), "a screen rebuilt after earlier shots")
        assertEquals(true, flashDue(shotsAtStart = 0, shots = 1), "the first shot")
        assertEquals(true, flashDue(shotsAtStart = 3, shots = 4), "a shot after the screen came back")
    }

    @Test
    fun `an unturned frame keeps its own size`() {
        assertEquals(SnapshotSize(480, 480), snapshotSize(480, 480, 0.0, masked = false))
        assertEquals(SnapshotSize(640, 480), snapshotSize(640, 480, 0.0, masked = false))
        assertEquals(SnapshotSize(640, 480), snapshotSize(640, 480, 180.0, masked = false))
    }

    @Test
    fun `a quarter turn swaps width and height without gaining a pixel from float error`() {
        assertEquals(SnapshotSize(480, 640), snapshotSize(640, 480, 90.0, masked = false))
        assertEquals(SnapshotSize(480, 640), snapshotSize(640, 480, -90.0, masked = false))
        assertEquals(SnapshotSize(480, 640), snapshotSize(640, 480, 270.0, masked = false))
    }

    @Test
    fun `a turn gives the bounding box of the turned frame whichever way it turns`() {
        // 480 * (cos 45 + sin 45) = 678.82, so 679.
        assertEquals(SnapshotSize(679, 679), snapshotSize(480, 480, 45.0, masked = false))
        assertEquals(SnapshotSize(679, 679), snapshotSize(480, 480, -45.0, masked = false))
        // 640 cos 30 + 480 sin 30 = 794.26 wide, 640 sin 30 + 480 cos 30 = 735.69 high.
        assertEquals(SnapshotSize(795, 736), snapshotSize(640, 480, 30.0, masked = false))
        assertEquals(SnapshotSize(795, 736), snapshotSize(640, 480, -30.0, masked = false))
    }

    @Test
    fun `a masked snapshot is the square of the frame's shorter side at any angle`() {
        for (angle in listOf(0.0, 33.0, 90.0, -120.0)) {
            assertEquals(SnapshotSize(480, 480), snapshotSize(640, 480, angle, masked = true), "at $angle")
            assertEquals(SnapshotSize(480, 480), snapshotSize(480, 640, angle, masked = true), "at $angle")
        }
    }

    @Test
    fun `a frame with no area or an angle that is not a number is refused`() {
        assertFailsWith<IllegalArgumentException> { snapshotSize(0, 480, 0.0, masked = false) }
        assertFailsWith<IllegalArgumentException> { snapshotSize(480, 0, 0.0, masked = false) }
        assertFailsWith<IllegalArgumentException> { snapshotSize(-1, 480, 0.0, masked = true) }
        assertFailsWith<IllegalArgumentException> { snapshotSize(480, 480, Double.NaN, masked = false) }
        assertFailsWith<IllegalArgumentException> { snapshotSize(480, 480, Double.POSITIVE_INFINITY, masked = true) }
    }

    @Test
    fun `a file name is the time down to the second, zero padded`() {
        val namer = SnapshotNamer()

        assertEquals("Endope_20261219_134502.jpg", namer.next(LocalDateTime.of(2026, 12, 19, 13, 45, 2)))
        assertEquals("Endope_20260102_030405.jpg", namer.next(LocalDateTime.of(2026, 1, 2, 3, 4, 5)))
    }

    @Test
    fun `pictures in the same second get a counter and a new second starts over`() {
        val namer = SnapshotNamer()
        val second = LocalDateTime.of(2026, 12, 19, 13, 45, 2)

        assertEquals("Endope_20261219_134502.jpg", namer.next(second))
        assertEquals("Endope_20261219_134502_1.jpg", namer.next(second.plusNanos(300_000_000)))
        assertEquals("Endope_20261219_134502_2.jpg", namer.next(second.plusNanos(600_000_000)))
        assertEquals("Endope_20261219_134503.jpg", namer.next(second.plusSeconds(1)), "no counter in a new second")
        assertEquals("Endope_20261219_134503_1.jpg", namer.next(second.plusSeconds(1)))
        assertEquals("Endope_20261219_134502.jpg", namer.next(second), "the counter belongs to the latest second only")
    }
}
