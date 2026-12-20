package dev.aldis.endope.protocol

/**
 * The header of one picture datagram. The JPEG slice follows it at [headerSize].
 *
 * @property type 1 (16-byte header) or 6 (28-byte header).
 * @property packetSeq packet sequence, increments across fragments and wraps at 256.
 * @property frameId id of the frame this fragment belongs to, wraps at 256.
 * @property last true on the last fragment of a frame.
 * @property count byte 4: 0 on all but the last fragment, where it is usually the fragment count of the frame (on
 * large frames it was sometimes one lower, so it is a hint only).
 * @property flags byte 5; bit 0 means [word] is a valid accelerometer sample.
 * @property word the u32 at offset 6 as an unsigned value.
 * @property width picture width the header states (the JPEG itself may differ).
 * @property height picture height the header states.
 * @property headerSize bytes before the JPEG slice: 16 or 28.
 */
public data class FragmentHeader(
    val type: Int,
    val packetSeq: Int,
    val frameId: Int,
    val last: Boolean,
    val count: Int,
    val flags: Int,
    val word: Long,
    val width: Int,
    val height: Int,
    val headerSize: Int,
) {
    /** The decoded [word] when flags bit 0 is set, else null. */
    public val accel: Accel? get() = if ((flags and 1) != 0) decodeAccel(word) else null
}

private const val TYPE_V1: Int = 1
private const val TYPE_V6: Int = 6
private const val HEADER_SIZE_V1: Int = 16
private const val HEADER_SIZE_V6: Int = 28

/**
 * Decodes the header of a picture datagram, looking at no more than [length] bytes of [data].
 *
 * Handles types 1 and 6. Returns null for any other type (5 is audio) or for a datagram shorter than its header.
 * The JPEG slice is `data[headerSize until usable]` where `usable` is [length] limited to `data.size`; a [length]
 * beyond the array is accepted here, so limit it the same way before slicing.
 */
public fun decodeFragment(data: ByteArray, length: Int = data.size): FragmentHeader? {
    val available = usableLength(data, length)
    if (available < 1) return null
    val type = readU8(data, 0)
    val headerSize = when (type) {
        TYPE_V1 -> HEADER_SIZE_V1
        TYPE_V6 -> HEADER_SIZE_V6
        else -> return null
    }
    if (available < headerSize) return null
    return FragmentHeader(
        type = type,
        packetSeq = readU8(data, 1),
        frameId = readU8(data, 2),
        last = readU8(data, 3) != 0,
        count = readU8(data, 4),
        flags = readU8(data, 5),
        word = readU32(data, 6),
        width = readS16(data, 12),
        height = readS16(data, 14),
        headerSize = headerSize,
    )
}
