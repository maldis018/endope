package dev.aldis.endope.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RawDumpTest {
    private fun fileHeader(magic: String = "SUEARDMP", version: Int = 1, reserved: Int = 0): ByteArray =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .put(magic.toByteArray(Charsets.US_ASCII)).putInt(version).putInt(reserved).array()

    private fun record(timestamp: Long, channel: Int, direction: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(12 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(timestamp).put(channel.toByte()).put(direction.toByte())
            .putShort(payload.size.toShort()).put(payload).array()

    @Test
    fun `parses records in file order with every field little endian`() {
        val dump = fileHeader(reserved = 0x12345678) +
            record(1_500_000L, 0, 0, byteArrayOf(1, 2, 3)) +
            record(0x1_0000_0002L, 3, 1, ByteArray(300) { it.toByte() })

        val records = parseRawDump(dump)

        assertEquals(2, records.size)
        assertEquals(1_500_000L, records[0].timestampMicros)
        assertEquals(DumpChannel.PICTURE, records[0].channel)
        assertEquals(DumpDirection.RECEIVED, records[0].direction)
        assertContentEquals(byteArrayOf(1, 2, 3), records[0].payload)
        assertEquals(0x1_0000_0002L, records[1].timestampMicros)
        assertEquals(DumpChannel.VIDEO_COMMAND, records[1].channel)
        assertEquals(DumpDirection.SENT, records[1].direction)
        assertEquals(300, records[1].payload.size)
        assertEquals(255.toByte(), records[1].payload[255])
    }

    @Test
    fun `a dump with a header and no records is empty`() {
        assertTrue(parseRawDump(fileHeader()).isEmpty())
    }

    @Test
    fun `rejects a bad magic`() {
        val dump = fileHeader(magic = "SUEARDMX") + record(0, 0, 0, byteArrayOf(1))

        val error = assertFailsWith<RawDumpFormatException> { parseRawDump(dump) }
        assertTrue("magic" in error.message.orEmpty())
    }

    @Test
    fun `rejects a version other than 1`() {
        val error = assertFailsWith<RawDumpFormatException> { parseRawDump(fileHeader(version = 2)) }
        assertTrue("version 2" in error.message.orEmpty())
    }

    @Test
    fun `rejects a file shorter than its header`() {
        assertFailsWith<RawDumpFormatException> { parseRawDump(fileHeader().copyOf(15)) }
    }

    @Test
    fun `rejects a record header cut short`() {
        val dump = fileHeader() + record(0, 0, 0, byteArrayOf(1)) + record(5, 0, 0, byteArrayOf(2)).copyOf(7)

        val error = assertFailsWith<RawDumpFormatException> { parseRawDump(dump) }
        assertTrue("record header" in error.message.orEmpty())
    }

    @Test
    fun `rejects a record whose payload is cut short`() {
        val whole = record(5, 0, 0, ByteArray(40))
        val dump = fileHeader() + whole.copyOf(whole.size - 1)

        val error = assertFailsWith<RawDumpFormatException> { parseRawDump(dump) }
        assertTrue("payload" in error.message.orEmpty())
    }

    @Test
    fun `loads the Phase 0 fixture with the documented datagram counts`() {
        val records = loadFixtureDump()

        assertEquals(2132, records.size)
        assertEquals(2121, records.count { it.channel == DumpChannel.PICTURE && it.direction == DumpDirection.RECEIVED })
        assertEquals(7, records.count { it.channel == DumpChannel.STATUS && it.direction == DumpDirection.RECEIVED })
        assertEquals(9_697_904L, records.last().timestampMicros)
    }
}
