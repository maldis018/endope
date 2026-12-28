package dev.aldis.endope.wifi

import dev.aldis.endope.protocol.CameraAddress
import dev.aldis.endope.protocol.Cmd
import dev.aldis.endope.protocol.SocketFactory
import dev.aldis.endope.protocol.encodeCommand
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private const val HOST = "127.0.0.1"
private val LOOPBACK = InetAddress.getByName(HOST)
private const val SEQ = 0x1234

/** A devinfo reply payload laid out as the real scope's (docs/protocol.md "Observed"), with its MAC at 0x71. */
private fun devinfoPayload(
    name: String = "BK7231U-XRH-Suear-1b0b",
    mac: List<Int> = listOf(0x44, 0x73, 0x07, 0x27, 0xa1, 0x9f),
) =
    ByteArray(0x80).also { payload ->
        payload[0] = 1
        val strings = "YPC\u0000BK7231U-XRH-X6\u0000wifi disconnected V10\u0000$name\u0000"
            .toByteArray(Charsets.ISO_8859_1)
        strings.copyInto(payload, destinationOffset = 4)
        mac.forEachIndexed { i, b -> payload[0x71 + i] = b.toByte() }
    }

private fun devinfoReply(seq: Int = SEQ, cmd: Int = Cmd.DEVINFO, payload: ByteArray = devinfoPayload()) =
    encodeCommand(seq, cmd, payload)

/** A fake camera info port on loopback that answers each request with [replies] for that request's bytes. */
private class FakeInfoPort(private val replies: (request: ByteArray) -> List<ByteArray>) : AutoCloseable {
    private val socket = DatagramSocket(InetSocketAddress(LOOPBACK, 0))
    val address = CameraAddress(host = HOST, infoPort = socket.localPort)
    @Volatile var requests = 0

    private val worker = thread(isDaemon = true) {
        val buffer = ByteArray(2048)
        while (!socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: IOException) {
                return@thread
            }
            requests++
            for (reply in replies(buffer.copyOf(packet.length))) {
                socket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
            }
        }
    }

    override fun close() {
        socket.close()
        worker.join(1_000)
    }
}

class ScopeProbeTest {
    private val opened = mutableListOf<DatagramSocket>()
    private val sockets = SocketFactory { port -> DatagramSocket(InetSocketAddress(port ?: 0)).also { opened += it } }

    @AfterTest
    fun closeAll() = opened.forEach { it.close() }

    private fun probe(address: CameraAddress, timeout: Int = 300) =
        runBlocking { devinfoProbe(sockets, address, timeout.milliseconds, seq = SEQ) }

    @Test
    fun `a devinfo reply with the right seq is the scope, and the socket is closed after`() {
        FakeInfoPort { listOf(devinfoReply()) }.use { camera ->
            assertContentEquals(devinfoReply(), probe(camera.address))
        }
        assertTrue(opened.single().isClosed)
    }

    @Test
    fun `a reply with another seq, another command or no magic is not the scope`() {
        val wrong = listOf(
            devinfoReply(seq = SEQ + 1),
            devinfoReply(cmd = Cmd.LED),
            ByteArray(140) { 0x7f },
        )
        FakeInfoPort { wrong }.use { router ->
            assertNull(probe(router.address))
        }
    }

    @Test
    fun `wrong replies before the right one are skipped`() {
        FakeInfoPort { listOf(devinfoReply(seq = SEQ + 1), byteArrayOf(1, 2, 3), devinfoReply()) }.use { camera ->
            assertContentEquals(devinfoReply(), probe(camera.address))
        }
    }

    @Test
    fun `silence until the timeout is not the scope, and the request is sent again meanwhile`() {
        FakeInfoPort { emptyList() }.use { silent ->
            val started = System.nanoTime()
            assertNull(probe(silent.address, timeout = 350))
            val tookMillis = (System.nanoTime() - started) / 1_000_000

            assertTrue(tookMillis >= 340, "returned after $tookMillis ms")
            assertTrue(silent.requests >= 2, "sent ${silent.requests} requests")
        }
    }

    @Test
    fun `a request that only the resend gets through is still answered`() {
        var seen = 0
        FakeInfoPort { if (++seen == 1) emptyList() else listOf(devinfoReply()) }.use { camera ->
            assertContentEquals(devinfoReply(), probe(camera.address))
        }
    }

    @Test
    fun `a socket that can't be made gives no answer instead of throwing`() {
        val address = CameraAddress(host = HOST, infoPort = 9)

        assertNull(runBlocking { devinfoProbe({ throw IOException("network gone") }, address, 100.milliseconds) })
        assertNull(runBlocking { devinfoProbe({ throw SecurityException("no access") }, address, 100.milliseconds) })
    }

    @Test
    fun `an invalid camera address gives no answer instead of throwing`() {
        assertNull(probe(CameraAddress(host = HOST, infoPort = 70_000)))
        assertTrue(opened.single().isClosed)
    }

    @Test
    fun `accessPointOf reads the SSID and the MAC from a devinfo reply`() {
        assertEquals(ScopeAccessPoint("Suear-1b0b", "44:73:07:27:a1:9f"), accessPointOf(devinfoReply()))
    }

    @Test
    fun `accessPointOf stops the SSID at the first character that is not a letter or digit`() {
        val reply = devinfoReply(payload = devinfoPayload(name = "BK7231U-XRH-Suear-1b0b wifi"))

        assertEquals("Suear-1b0b", accessPointOf(reply)?.ssid)
    }

    @Test
    fun `accessPointOf gives null without a scope name, with an empty id, a blank MAC or a short reply`() {
        assertNull(accessPointOf(devinfoReply(payload = devinfoPayload(name = "BK7231U-XRH-X6"))))
        assertNull(accessPointOf(devinfoReply(payload = devinfoPayload(name = "BK7231U-XRH-Suear-"))))
        assertNull(accessPointOf(devinfoReply(payload = devinfoPayload(mac = List(6) { 0 }))))
        assertNull(accessPointOf(devinfoReply(payload = devinfoPayload(mac = List(6) { 0xff }))))
        assertNull(accessPointOf(devinfoReply().copyOf(12 + 0x76)))
    }

    @Test
    fun `isMacAddress accepts the form accessPointOf writes and nothing else`() {
        assertTrue(isMacAddress("44:73:07:27:a1:9f"))
        assertFalse(isMacAddress("44:73:07:27:A1:9F"))
        assertFalse(isMacAddress("44:73:07:27:a1"))
        assertFalse(isMacAddress("44:73:07:27:a1:9f:00"))
        assertFalse(isMacAddress("44-73-07-27-a1-9f"))
        assertFalse(isMacAddress(""))
    }
}
