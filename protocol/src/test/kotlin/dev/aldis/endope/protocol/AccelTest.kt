package dev.aldis.endope.protocol

import kotlin.test.Test
import kotlin.test.assertEquals

class AccelTest {
    @Test
    fun `decodeAccel reads the 2026-12-19 rest word`() {
        assertEquals(Accel(x = 6, y = 23, z = -68), decodeAccel(0x00605e44L))
    }

    @Test
    fun `decodeAccel reads the 2026-12-09 rest sample with a negative x and z`() {
        assertEquals(Accel(x = -4, y = 58, z = -31), decodeAccel(0x2040ea1fL))
    }

    @Test
    fun `decodeAccel reads the word from the protocol doc header example`() {
        assertEquals(Accel(x = 5, y = 63, z = 2), decodeAccel(0x0050fc02L))
    }

    @Test
    fun `each sign bit negates only its own axis`() {
        assertEquals(Accel(x = -5, y = 0, z = 0), decodeAccel((1L shl 29) or (5L shl 20)))
        assertEquals(Accel(x = 0, y = -7, z = 0), decodeAccel((1L shl 19) or (7L shl 10)))
        assertEquals(Accel(x = 0, y = 0, z = -9), decodeAccel((1L shl 9) or 9L))
    }

    @Test
    fun `the largest magnitudes decode on every axis`() {
        assertEquals(Accel(x = 511, y = 511, z = 511), decodeAccel(0x1FFL or (0x1FFL shl 10) or (0x1FFL shl 20)))
        assertEquals(
            Accel(x = -511, y = -511, z = -511),
            decodeAccel(0x3FFFFFFFL),
        )
    }

    @Test
    fun `roll is atan2 of y over z in degrees and the magnitude is the length of y and z`() {
        val rest = Accel(x = 6, y = 23, z = -68)

        assertEquals(161.31264849478885, rest.rollDegrees, 1e-9)
        assertEquals(71.78439941937245, rest.rollMagnitude, 1e-9)
    }

    @Test
    fun `roll covers the four directions around the probe`() {
        assertEquals(0.0, Accel(0, 0, 10).rollDegrees, 1e-9)
        assertEquals(90.0, Accel(0, 10, 0).rollDegrees, 1e-9)
        assertEquals(-90.0, Accel(0, -10, 0).rollDegrees, 1e-9)
        assertEquals(180.0, Accel(0, 0, -10).rollDegrees, 1e-9)
    }

    @Test
    fun `roll ignores x`() {
        assertEquals(Accel(0, 3, 4).rollDegrees, Accel(300, 3, 4).rollDegrees, 0.0)
        assertEquals(5.0, Accel(300, 3, 4).rollMagnitude, 1e-9)
    }
}
