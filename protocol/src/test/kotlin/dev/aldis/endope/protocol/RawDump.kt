package dev.aldis.endope.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Channel numbers in a raw dump record (see "Raw dump format" in docs/protocol.md). */
internal object DumpChannel {
    const val PICTURE: Int = 0
    const val STATUS: Int = 1
    const val INFO: Int = 2
    const val VIDEO_COMMAND: Int = 3
}

/** Direction values in a raw dump record. */
internal object DumpDirection {
    const val RECEIVED: Int = 0
    const val SENT: Int = 1
}

/** One datagram from a raw dump, exactly as the capturing client saw it. */
internal class DumpRecord(
    val timestampMicros: Long,
    val channel: Int,
    val direction: Int,
    val payload: ByteArray,
)

/** A dump that is not a whole, version 1 raw dump. */
internal class RawDumpFormatException(message: String) : Exception(message)

private const val FILE_HEADER_SIZE = 16
private const val RECORD_HEADER_SIZE = 12
private const val SUPPORTED_VERSION = 1
private val MAGIC = "SUEARDMP".toByteArray(Charsets.US_ASCII)

/**
 * Parses a raw dump (format version 1) into its records, in file order.
 *
 * The reserved header word is ignored. A dump that ends in the middle of a record is an error,
 * as the format contract says: the capturing client cuts a stopped capture back to a whole record.
 */
internal fun parseRawDump(bytes: ByteArray): List<DumpRecord> {
    if (bytes.size < FILE_HEADER_SIZE) {
        throw RawDumpFormatException("file header needs $FILE_HEADER_SIZE bytes, got ${bytes.size}")
    }
    if (!bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
        throw RawDumpFormatException("bad magic, not a SUEARDMP raw dump")
    }
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val version = buffer.getInt(8)
    if (version != SUPPORTED_VERSION) {
        throw RawDumpFormatException("unsupported raw dump version $version")
    }

    val records = ArrayList<DumpRecord>()
    var offset = FILE_HEADER_SIZE
    while (offset < bytes.size) {
        if (bytes.size - offset < RECORD_HEADER_SIZE) {
            throw RawDumpFormatException("truncated record header at offset $offset")
        }
        val timestamp = buffer.getLong(offset)
        val channel = bytes[offset + 8].toInt() and 0xFF
        val direction = bytes[offset + 9].toInt() and 0xFF
        val length = buffer.getShort(offset + 10).toInt() and 0xFFFF
        val payloadStart = offset + RECORD_HEADER_SIZE
        if (bytes.size - payloadStart < length) {
            throw RawDumpFormatException("truncated payload at offset $payloadStart: need $length bytes")
        }
        records += DumpRecord(timestamp, channel, direction, bytes.copyOfRange(payloadStart, payloadStart + length))
        offset = payloadStart + length
    }
    return records
}

/** Loads and parses a dump from the test resources under `fixtures/`. */
internal fun loadFixtureDump(name: String = "p0_fixture.sdump"): List<DumpRecord> {
    val stream = DumpRecord::class.java.getResourceAsStream("/fixtures/$name")
        ?: throw IllegalStateException("fixture $name is missing from the test resources")
    return parseRawDump(stream.use { it.readBytes() })
}
