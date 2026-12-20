package dev.aldis.endope.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/*
 * Expected request bytes are derived from client/suear_snap.c, which the fixture's own requests agree with:
 * command() writes magic, u16 seq, u16 cmd, byte 8 = 1, byte 9 = 0, u16 len_field, then the payload.
 *  - devinfo: command(CMD_DEVINFO 0x01, no payload, len_field 0).
 *  - LED: led_set() sends b0 = 0x11 (id 1, op set), status 0 or 1 and value 0 or 100, payload 3, len_field 3, cmd 0x0a.
 *  - open video: open_video() puts the picture port in payload[0..1], leaves payload[2..3] zero, sends 4 payload
 *    bytes with len_field 2 at 192.168.1.1, cmd 0x04.
 * The devinfo and open video bytes below are also the requests recorded in the p0 fixture (see its README).
 */
class PacketsTest {
    @Test
    fun `a header survives encode then decode with the high bits of seq and cmd intact`() {
        val packet = encodeCommand(seq = 0xFFFE, cmd = 0xABCD, payload = byteArrayOf(1, 2, 3))

        assertEquals(CommandHeader(seq = 0xFFFE, cmd = 0xABCD, flag = 1, status = 0, length = 3), decodeHeader(packet))
        assertContentEquals(byteArrayOf(1, 2, 3), packet.copyOfRange(COMMAND_HEADER_SIZE, packet.size))
    }

    @Test
    fun `decodeHeader reads the fixture replies, which echo byte 8 as 1`() {
        val devinfoReply = bytes("ee ff ee ff a9 db 01 00 01 00 80 00")
        val openVideoReply = bytes("ee ff ee ff aa db 04 00 01 00 00 00")

        assertEquals(
            CommandHeader(seq = 0xDBA9, cmd = 1, flag = 1, status = 0, length = 0x80),
            decodeHeader(devinfoReply),
        )
        assertEquals(
            CommandHeader(seq = 0xDBAA, cmd = 4, flag = 1, status = 0, length = 0),
            decodeHeader(openVideoReply),
        )
    }

    @Test
    fun `decodeHeader reads a nonzero status byte`() {
        val reply = bytes("ee ff ee ff aa db 04 00 01 02 00 00")

        assertEquals(2, decodeHeader(reply)?.status)
    }

    @Test
    fun `decodeHeader rejects data shorter than a header`() {
        val eleven = bytes("ee ff ee ff aa db 04 00 01 00 02")

        assertNull(decodeHeader(eleven))
        assertNull(decodeHeader(ByteArray(0)))
    }

    @Test
    fun `decodeHeader honors the length argument over the array size`() {
        val full = bytes("ee ff ee ff aa db 04 00 01 00 02 00")

        assertNull(decodeHeader(full, length = 11))
        assertNull(decodeHeader(full, length = -1))
        assertEquals(0xDBAA, decodeHeader(full, length = 100)?.seq)
        assertNull(decodeHeader(bytes("ee ff ee ff aa"), length = 100))
    }

    @Test
    fun `decodeHeader rejects a wrong magic`() {
        assertNull(decodeHeader(bytes("ee ff ee fe aa db 04 00 01 00 02 00")))
        assertNull(decodeHeader(bytes("ff ee ff ee aa db 04 00 01 00 02 00")))
    }

    @Test
    fun `encodeCommand rejects a payload that does not fit the u16 length`() {
        assertFailsWith<IllegalArgumentException> { encodeCommand(1, Cmd.LED, ByteArray(0x10000)) }
        assertEquals(0xFFFF, decodeHeader(encodeCommand(1, Cmd.LED, ByteArray(0xFFFF)))?.length)
    }

    @Test
    fun `devinfoRequest matches the C client bytes`() {
        assertContentEquals(bytes("ee ff ee ff a9 db 01 00 01 00 00 00"), devinfoRequest(0xDBA9))
    }

    @Test
    fun `ledRequest on sends id 1 set, status 1, brightness 100`() {
        assertContentEquals(bytes("ee ff ee ff 05 00 0a 00 01 00 03 00 11 01 64"), ledRequest(5, on = true))
    }

    @Test
    fun `ledRequest off sends id 1 set, status 0, brightness 0`() {
        assertContentEquals(bytes("ee ff ee ff 06 00 0a 00 01 00 03 00 11 00 00"), ledRequest(6, on = false))
    }

    @Test
    fun `openVideoRequest is 16 bytes with the port little-endian and length field 2`() {
        assertContentEquals(
            bytes("ee ff ee ff aa db 04 00 01 00 02 00 25 d4 00 00"),
            openVideoRequest(0xDBAA, picturePort = 54309),
        )
    }

    @Test
    fun `statusAck echoes the header with byte 8 and the length cleared`() {
        val push = bytes("ee ff ee ff 86 00 09 00 01 00 11 00 01 16 01 01 00 00 00 00 00 00 00 00 00 00 00 00 00")

        assertContentEquals(bytes("ee ff ee ff 86 00 09 00 00 00 00 00"), statusAck(push))
    }

    @Test
    fun `statusAck is null when byte 8 is 0 as in every observed push`() {
        val push = bytes("ee ff ee ff 6e 05 09 00 00 00 11 00 01 00 01 01 00 00 00 00 00 00 00 00 00 00 00 00 00")

        assertNull(statusAck(push))
    }

    @Test
    fun `statusAck is null for other commands, a wrong magic and short data`() {
        assertNull(statusAck(bytes("ee ff ee ff 86 00 0a 00 01 00 11 00")))
        assertNull(statusAck(bytes("ee ff ee fe 86 00 09 00 01 00 11 00")))
        assertNull(statusAck(bytes("ee ff ee ff 86 00 09 00 01 00 11")))
        assertNull(statusAck(bytes("ee ff ee ff 86 00 09 00 01 00 11 00"), length = 11))
    }
}
