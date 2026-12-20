package dev.aldis.endope.protocol

/** Parses `"ee ff 01"` into bytes. Whitespace separates bytes. */
internal fun bytes(hex: String): ByteArray =
    hex.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()
