package dev.aldis.endope.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StatusTest {
    private val tail = "01 00 00 00 00 00 00 00 00 00 00 00 00 00"

    @Test
    fun `decodeStatus reads the observed push as 11 percent, not charging, sensor ok`() {
        val push = bytes("ee ff ee ff 86 00 09 00 00 00 11 00 01 16 01 01 00 00 00 00 00 00 00 00 00 00 00 00 00")

        assertEquals(Battery(percent = 11, charging = false, sensorOk = true), decodeStatus(push))
    }

    @Test
    fun `decodeStatus reads the fixture push as 0 percent, not charging, sensor ok`() {
        val push = bytes("ee ff ee ff 6e 05 09 00 00 00 11 00 01 00 01 01 00 00 00 00 00 00 00 00 00 00 00 00 00")

        assertEquals(Battery(percent = 0, charging = false, sensorOk = true), decodeStatus(push))
    }

    @Test
    fun `decodeStatus reads the charging bit and a cleared sensor bit`() {
        val charging = bytes("ee ff ee ff 01 00 09 00 00 00 11 00 01 17 01 $tail")
        val sensorBad = bytes("ee ff ee ff 01 00 09 00 00 00 11 00 01 64 00 $tail")

        assertEquals(Battery(percent = 11, charging = true, sensorOk = true), decodeStatus(charging))
        assertEquals(Battery(percent = 50, charging = false, sensorOk = false), decodeStatus(sensorBad))
    }

    @Test
    fun `decodeStatus accepts subtype 2`() {
        val push = bytes("ee ff ee ff 01 00 09 00 00 00 11 00 02 16 01 $tail")

        assertEquals(Battery(percent = 11, charging = false, sensorOk = true), decodeStatus(push))
    }

    @Test
    fun `decodeStatus limits a level above 100 to 100`() {
        val push = bytes("ee ff ee ff 01 00 09 00 00 00 11 00 01 fe 01 $tail")

        assertEquals(100, decodeStatus(push)?.percent)
    }

    @Test
    fun `decodeStatus is null for subtype 3 and for subtype 0`() {
        assertNull(decodeStatus(bytes("ee ff ee ff 01 00 09 00 00 00 11 00 03 16 01 $tail")))
        assertNull(decodeStatus(bytes("ee ff ee ff 01 00 09 00 00 00 11 00 00 16 01 $tail")))
    }

    @Test
    fun `decodeStatus is null for another cmd and for a wrong magic`() {
        assertNull(decodeStatus(bytes("ee ff ee ff 01 00 0a 00 00 00 11 00 01 16 01 $tail")))
        assertNull(decodeStatus(bytes("ee ff ee fe 01 00 09 00 00 00 11 00 01 16 01 $tail")))
    }

    @Test
    fun `decodeStatus is null when the push is too short for the u16`() {
        val push = bytes("ee ff ee ff 01 00 09 00 00 00 11 00 01 16 01")

        assertEquals(11, decodeStatus(push)?.percent)
        assertNull(decodeStatus(push, length = 14))
        assertNull(decodeStatus(push.copyOf(14), length = 100))
        assertNull(decodeStatus(bytes("ee ff ee ff 01 00 09 00 00 00 11 00 01 16")))
        assertNull(decodeStatus(bytes("ee ff ee ff 01 00 09 00 00 00 00 00")))
    }
}
