package dev.aldis.endope.protocol

/** First four bytes of every command packet, `0xFFEEFFEE` little-endian (bytes `EE FF EE FF` on the wire). */
public const val COMMAND_MAGIC: Int = 0xFFEEFFEE.toInt()

/** Size of the command header that starts every command, reply and status packet. */
public const val COMMAND_HEADER_SIZE: Int = 12

/** Command ids from docs/protocol.md that the app uses. */
public object Cmd {
    /** Device info, on [PORT_INFO]. The reply payload is 0x80 bytes. */
    public const val DEVINFO: Int = 0x01

    /** Open video, on [PORT_VIDEO]. */
    public const val OPEN_VIDEO: Int = 0x04

    /** Status push from the camera, on [PORT_STATUS]. */
    public const val STATUS: Int = 0x09

    /** LED get or set, on [PORT_INFO]. */
    public const val LED: Int = 0x0a
}

/**
 * The 12-byte command header.
 *
 * @property seq u16 sequence number; a reply echoes the request's.
 * @property cmd u16 command id.
 * @property flag byte 8: 1 in requests and in the replies seen in the fixture (they echo it), 0 in every status push
 * seen so far. Do not use it to tell a reply from a request.
 * @property status byte 9: nonzero in a reply means error.
 * @property length u16 payload length as the header states it.
 */
public data class CommandHeader(val seq: Int, val cmd: Int, val flag: Int, val status: Int, val length: Int)

private const val LED_ID_CAMERA: Int = 1
private const val LED_OP_SET: Int = 1
private const val LED_ON_BRIGHTNESS: Int = 100
private const val MAX_PAYLOAD: Int = 0xFFFF

/**
 * Encodes a request: the header (byte 8 = 1, status 0, length = payload size) followed by [payload].
 *
 * @param seq u16 sequence number; only the low 16 bits are used.
 * @param cmd u16 command id; only the low 16 bits are used.
 * @throws IllegalArgumentException when [payload] does not fit the u16 length field.
 */
public fun encodeCommand(seq: Int, cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray {
    require(payload.size <= MAX_PAYLOAD) { "payload of ${payload.size} bytes does not fit a u16 length" }
    return buildRequest(seq, cmd, payload.size, payload)
}

/**
 * Decodes the command header at the start of [data], looking at no more than [length] bytes.
 *
 * Returns null when fewer than [COMMAND_HEADER_SIZE] bytes are available or the magic is wrong. Never throws on bad
 * input. The payload is not checked against the header's length field, matching the C client.
 */
public fun decodeHeader(data: ByteArray, length: Int = data.size): CommandHeader? {
    if (usableLength(data, length) < COMMAND_HEADER_SIZE) return null
    if (readS32(data, 0) != COMMAND_MAGIC) return null
    return CommandHeader(
        seq = readU16(data, 4),
        cmd = readU16(data, 6),
        flag = readU8(data, 8),
        status = readU8(data, 9),
        length = readU16(data, 10),
    )
}

/** Device info request (cmd 1, no payload) for [PORT_INFO]. */
public fun devinfoRequest(seq: Int): ByteArray = encodeCommand(seq, Cmd.DEVINFO)

/**
 * LED set request (cmd 0x0a) for [PORT_INFO]: a 3-byte payload of id 1 with op set (0x11), the status and the
 * brightness. On is status 1 at brightness 100, off is status 0 at brightness 0, the only two values the Suear app
 * sends.
 */
public fun ledRequest(seq: Int, on: Boolean): ByteArray {
    val status = if (on) 1 else 0
    val brightness = if (on) LED_ON_BRIGHTNESS else 0
    val idAndOp = (LED_OP_SET shl 4) or LED_ID_CAMERA
    return encodeCommand(seq, Cmd.LED, byteArrayOf(idAndOp.toByte(), status.toByte(), brightness.toByte()))
}

/**
 * Open video request (cmd 4) for [PORT_VIDEO] at 192.168.1.1: 16 bytes, the picture port as a u16 and a zero u16
 * after it, with the header's length field at 2 as the app sends it (the payload carries 4 bytes).
 *
 * @param picturePort the local UDP port the camera should send picture datagrams to.
 */
public fun openVideoRequest(seq: Int, picturePort: Int): ByteArray {
    val payload = ByteArray(4)
    writeU16(payload, 0, picturePort)
    return buildRequest(seq, Cmd.OPEN_VIDEO, lengthField = 2, payload = payload)
}

/**
 * The 12-byte ack for a status push: the push's header with byte 8 and the length field cleared.
 *
 * Returns null when [data] is not a status push (short, wrong magic, other cmd) or when its byte 8 is 0, because the
 * C client acks only pushes that set it.
 */
public fun statusAck(data: ByteArray, length: Int = data.size): ByteArray? {
    val header = decodeHeader(data, length) ?: return null
    if (header.cmd != Cmd.STATUS || header.flag == 0) return null
    val ack = data.copyOf(COMMAND_HEADER_SIZE)
    ack[8] = 0
    writeU16(ack, 10, 0)
    return ack
}

private fun buildRequest(seq: Int, cmd: Int, lengthField: Int, payload: ByteArray): ByteArray {
    val packet = ByteArray(COMMAND_HEADER_SIZE + payload.size)
    writeS32(packet, 0, COMMAND_MAGIC)
    writeU16(packet, 4, seq)
    writeU16(packet, 6, cmd)
    packet[8] = 1
    writeU16(packet, 10, lengthField)
    payload.copyInto(packet, COMMAND_HEADER_SIZE)
    return packet
}

/** The number of bytes of [data] a decoder may read: [length] limited to the array, never negative. */
internal fun usableLength(data: ByteArray, length: Int): Int = length.coerceIn(0, data.size)

internal fun readU8(data: ByteArray, offset: Int): Int = data[offset].toInt() and 0xFF

internal fun readU16(data: ByteArray, offset: Int): Int = readU8(data, offset) or (readU8(data, offset + 1) shl 8)

internal fun readS16(data: ByteArray, offset: Int): Int = readU16(data, offset).toShort().toInt()

internal fun readS32(data: ByteArray, offset: Int): Int =
    readU16(data, offset) or (readU16(data, offset + 2) shl 16)

internal fun readU32(data: ByteArray, offset: Int): Long = readS32(data, offset).toLong() and 0xFFFFFFFFL

internal fun writeU16(data: ByteArray, offset: Int, value: Int) {
    data[offset] = value.toByte()
    data[offset + 1] = (value shr 8).toByte()
}

internal fun writeS32(data: ByteArray, offset: Int, value: Int) {
    writeU16(data, offset, value)
    writeU16(data, offset + 2, value shr 16)
}
