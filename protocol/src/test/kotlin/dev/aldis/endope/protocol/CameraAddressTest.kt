package dev.aldis.endope.protocol

import kotlin.test.Test
import kotlin.test.assertEquals

class CameraAddressTest {
    @Test
    fun `the default address is the real camera on the three documented ports`() {
        val address = CameraAddress()

        assertEquals("192.168.1.1", address.host)
        assertEquals(10005, address.infoPort)
        assertEquals(10006, address.videoPort)
        assertEquals(10007, address.statusPort)
    }
}
