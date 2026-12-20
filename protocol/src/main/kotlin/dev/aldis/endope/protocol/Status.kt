package dev.aldis.endope.protocol

/**
 * Battery state from a status push.
 *
 * @property percent 0 to 100.
 * @property charging whether the scope reports it is charging.
 * @property sensorOk whether the scope reports its sensor as ok.
 */
public data class Battery(val percent: Int, val charging: Boolean, val sensorOk: Boolean)

private const val STATUS_SUBTYPE_OFFSET: Int = COMMAND_HEADER_SIZE
private const val STATUS_WORD_OFFSET: Int = COMMAND_HEADER_SIZE + 1
private const val STATUS_MIN_SIZE: Int = COMMAND_HEADER_SIZE + 3
private const val SUBTYPE_STATUS: Int = 1
private const val SUBTYPE_STATUS_AND_BUTTONS: Int = 2
private const val MAX_PERCENT: Int = 100

/**
 * Decodes a status push (cmd 0x09) of subtype 1 or 2, looking at no more than [length] bytes of [data].
 *
 * The u16 at payload bytes 1 and 2 holds charging in bit 0, the battery level in bits 1 to 7 and sensor ok in bit 8,
 * so `0x0116` is 11%, not charging, sensor ok. A level above 100 is limited to 100. Returns null for a short
 * packet, a wrong magic, another cmd, or another subtype (3 is device discovery).
 */
public fun decodeStatus(data: ByteArray, length: Int = data.size): Battery? {
    val header = decodeHeader(data, length) ?: return null
    if (header.cmd != Cmd.STATUS || usableLength(data, length) < STATUS_MIN_SIZE) return null
    val subtype = readU8(data, STATUS_SUBTYPE_OFFSET)
    if (subtype != SUBTYPE_STATUS && subtype != SUBTYPE_STATUS_AND_BUTTONS) return null
    val word = readU16(data, STATUS_WORD_OFFSET)
    return Battery(
        percent = ((word shr 1) and 0x7F).coerceAtMost(MAX_PERCENT),
        charging = (word and 1) != 0,
        sensorOk = (word shr 8) and 1 != 0,
    )
}
