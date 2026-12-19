package dev.aldis.endope.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/*
 * The 16-byte headers below are the first and the last picture datagram of frame 189 in
 * src/test/resources/fixtures/p0_fixture.sdump, read with a few lines of Python over the dump format in
 * docs/protocol.md ("Raw dump format"). The first datagram is 1472 bytes, the last 952.
 */
class FragmentTest {
    private val firstHeader = "01 75 bd 00 00 01 44 5e 60 00 a1 9f 80 02 e0 01"
    private val lastHeader = "01 7d bd 01 0b 01 44 5e 60 00 a1 9f 80 02 e0 01"

    @Test
    fun `decodeFragment reads the first fixture fragment`() {
        val datagram = bytes("$firstHeader ff d8 ff e0 00 10")

        val header = decodeFragment(datagram)

        assertEquals(
            FragmentHeader(
                type = 1, packetSeq = 117, frameId = 189, last = false, count = 0, flags = 1,
                word = 0x00605e44L, width = 640, height = 480, headerSize = 16,
            ),
            header,
        )
        assertEquals(Accel(x = 6, y = 23, z = -68), header?.accel)
    }

    @Test
    fun `decodeFragment reads a last fragment with its count`() {
        val header = decodeFragment(bytes("$lastHeader d9 00 00 00 00 00"))

        assertEquals(true, header?.last)
        assertEquals(11, header?.count)
        assertEquals(125, header?.packetSeq)
    }

    @Test
    fun `decodeFragment accepts a type 1 datagram that is exactly the header`() {
        assertEquals(16, decodeFragment(bytes(firstHeader))?.headerSize)
    }

    @Test
    fun `accel is null when flags bit 0 is clear`() {
        val header = decodeFragment(bytes("01 75 bd 00 00 00 44 5e 60 00 a1 9f 80 02 e0 01"))

        assertNull(header?.accel)
        assertEquals(0x00605e44L, header?.word)
    }

    @Test
    fun `a type 6 fragment has a 28-byte header`() {
        val datagram = bytes("06 01 02 00 00 01 44 5e 60 00 a1 9f 80 02 e0 01") + ByteArray(12) + byteArrayOf(0x55)

        val header = decodeFragment(datagram)

        assertEquals(6, header?.type)
        assertEquals(28, header?.headerSize)
        assertEquals(640, header?.width)
    }

    @Test
    fun `a type 6 datagram shorter than 28 bytes is null even though a type 1 header would fit`() {
        assertNull(decodeFragment(bytes("06 01 02 00 00 01 44 5e 60 00 a1 9f 80 02 e0 01") + ByteArray(11)))
    }

    @Test
    fun `unknown types give null`() {
        for (type in listOf(0, 2, 3, 5, 7, 255)) {
            val datagram = byteArrayOf(type.toByte()) + bytes(firstHeader).copyOfRange(1, 16) + ByteArray(40)

            assertNull(decodeFragment(datagram), "type $type")
        }
    }

    @Test
    fun `a datagram shorter than its header gives null`() {
        assertNull(decodeFragment(ByteArray(0)))
        assertNull(decodeFragment(bytes(firstHeader).copyOf(15)))
        assertNull(decodeFragment(bytes(firstHeader) + ByteArray(40), length = 15))
        assertNull(decodeFragment(bytes(firstHeader).copyOf(15), length = 100))
    }
}
