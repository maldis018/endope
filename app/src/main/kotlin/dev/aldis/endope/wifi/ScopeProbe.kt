package dev.aldis.endope.wifi

import dev.aldis.endope.protocol.COMMAND_HEADER_SIZE
import dev.aldis.endope.protocol.CameraAddress
import dev.aldis.endope.protocol.Cmd
import dev.aldis.endope.protocol.SocketFactory
import dev.aldis.endope.protocol.decodeHeader
import dev.aldis.endope.protocol.devinfoRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Largest UDP payload, so no reply is cut short. */
private const val MAX_DATAGRAM = 65_536

/** How often the request is sent again while waiting, since UDP may drop it. */
private val RESEND_EVERY = 100.milliseconds

/**
 * Asks [address] for device info over a socket from [sockets] and returns the reply when a protocol-correct one
 * ([isDevinfoReply]) arrives within [timeout], or null otherwise. Anything else that answers, such as a home router
 * that also sits at 192.168.1.1, is ignored. A socket or network error gives null too: this never throws, apart from
 * cancellation. Blocking socket work runs on [Dispatchers.IO]; the request is sent again every 100 ms.
 */
internal suspend fun devinfoProbe(
    sockets: SocketFactory,
    address: CameraAddress,
    timeout: Duration,
    seq: Int = Random.nextInt(0x10000),
): ByteArray? = withContext(Dispatchers.IO) {
    try {
        sockets.create(null).use { socket ->
            val request = devinfoRequest(seq)
            val out = DatagramPacket(request, request.size, InetSocketAddress(address.host, address.infoPort))
            exchange(socket, out, seq, System.nanoTime() + timeout.inWholeNanoseconds)
        }
    } catch (_: IOException) {
        // No route, a refused port (an ICMP error), a socket bound to a network that went away: not the scope.
        null
    } catch (_: SecurityException) {
        // bindSocket refused by the platform: not usable, so not the scope.
        null
    } catch (_: IllegalArgumentException) {
        // A camera address that is not a valid host and port (only possible with the debug override).
        null
    }
}

/** Sends [out] every [RESEND_EVERY] and returns the first reply to [seq], or null at [deadline]. */
private fun exchange(socket: DatagramSocket, out: DatagramPacket, seq: Int, deadline: Long): ByteArray? {
    val buffer = ByteArray(MAX_DATAGRAM)
    val reply = DatagramPacket(buffer, buffer.size)
    var nextSend = System.nanoTime()
    while (true) {
        val now = System.nanoTime()
        if (now >= deadline) return null
        if (now >= nextSend) {
            socket.send(out)
            nextSend = now + RESEND_EVERY.inWholeNanoseconds
        }
        val waitNanos = minOf(deadline, nextSend) - now
        socket.soTimeout = ((waitNanos + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
        reply.length = buffer.size
        try {
            socket.receive(reply)
        } catch (_: SocketTimeoutException) {
            continue
        }
        if (isDevinfoReply(buffer, reply.length, seq)) return buffer.copyOf(reply.length)
    }
}

/** True for a device info reply to request [seq]: the command magic, the same seq and command 1. */
internal fun isDevinfoReply(data: ByteArray, length: Int, seq: Int): Boolean {
    val header = decodeHeader(data, length) ?: return false
    return header.seq == (seq and 0xFFFF) && header.cmd == Cmd.DEVINFO
}

/**
 * The scope's access point as its device info reply describes it, or null when the reply doesn't say. The payload
 * holds the SSID inside a string like `BK7231U-XRH-Suear-1b0b` and a MAC at payload offset 0x71 (docs/protocol.md
 * "Observed"). On the one scope tested (Suear-1b0b, 2026-12-19) that MAC was the access point's BSSID: Android's
 * Wi-Fi records for the network carried the same 44:73:07:27:a1:9f. Other units may differ, which [ScopeLink] allows
 * for: a pair whose exact request never connects is forgotten.
 */
internal fun accessPointOf(reply: ByteArray): ScopeAccessPoint? {
    val payload = reply.copyOfRange(minOf(COMMAND_HEADER_SIZE, reply.size), reply.size)
    if (payload.size < MAC_OFFSET + MAC_SIZE) return null

    val text = String(payload, Charsets.ISO_8859_1)
    val at = text.indexOf(SCOPE_SSID_PREFIX)
    if (at < 0) return null
    val id = text.substring(at + SCOPE_SSID_PREFIX.length)
        .takeWhile { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    if (id.isEmpty()) return null

    val mac = payload.copyOfRange(MAC_OFFSET, MAC_OFFSET + MAC_SIZE)
    if (mac.all { it == 0.toByte() } || mac.all { it == 0xFF.toByte() }) return null
    return ScopeAccessPoint(SCOPE_SSID_PREFIX + id, mac.joinToString(":") { "%02x".format(it.toInt() and 0xFF) })
}

private const val MAC_OFFSET = 0x71
private const val MAC_SIZE = 6

/** True for a MAC address written as [accessPointOf] writes it: six two-digit hex groups joined by colons. */
internal fun isMacAddress(text: String): Boolean = MAC_TEXT.matches(text)

private val MAC_TEXT = Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")

/** One scope's access point: its exact SSID and BSSID (lower-case, colon separated), for a request without a dialog. */
internal data class ScopeAccessPoint(val ssid: String, val bssid: String)
