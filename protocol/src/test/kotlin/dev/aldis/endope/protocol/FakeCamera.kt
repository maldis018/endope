package dev.aldis.endope.protocol

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private val LOOPBACK: InetAddress = InetAddress.getLoopbackAddress()

/** How the fake answers device info. */
internal enum class DevinfoReply { NORMAL, SILENT, WRONG_SEQ, WRONG_MAGIC }

/** A command the fake received, with the fake's [System.nanoTime] when it arrived. */
internal class Received(val header: CommandHeader, val bytes: ByteArray, val atNanos: Long)

/**
 * A Suear camera on 127.0.0.1, enough of one for [ScopeSession] tests: it answers device info, LED and open video on
 * two ephemeral command ports, streams small type-1 frames to the picture port named in open video, pushes status to
 * [statusPort] on demand, and records every command and status ack it receives. The behavior flags can be changed while
 * it runs.
 *
 * Plain threads and blocking sockets, so it shares nothing with the coroutines under test.
 */
internal class FakeCamera : AutoCloseable {
    private val info = DatagramSocket(InetSocketAddress(LOOPBACK, 0))
    private val video = DatagramSocket(InetSocketAddress(LOOPBACK, 0))

    /** Sends pictures and status pushes, and receives the session's status acks. */
    private val out = DatagramSocket(InetSocketAddress(LOOPBACK, 0))

    /** A free local port for the session's status socket (found by binding and releasing it). */
    val statusPort: Int = DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { it.localPort }

    val address: CameraAddress = CameraAddress("127.0.0.1", info.localPort, video.localPort, statusPort)

    @Volatile var devinfoReply: DevinfoReply = DevinfoReply.NORMAL

    /** Reply status for LED commands, or null to ignore them. */
    @Volatile var ledReplyStatus: Int? = 0

    @Volatile var answerOpenVideo: Boolean = true

    /** Whether an open video request starts the picture stream, as on the real scope. */
    @Volatile var streamOnOpenVideo: Boolean = true

    /** Whether frames are being sent now. Set false to make the camera go quiet. */
    @Volatile var streaming: Boolean = false

    /** Stop streaming by itself once this many frames have been sent in total. */
    @Volatile var frameLimit: Int = Int.MAX_VALUE

    /** Leave out a middle fragment of the next frame, so the session drops it. */
    @Volatile var dropFragmentOfNextFrame: Boolean = false

    @Volatile var frameIntervalMillis: Long = 10

    /** The picture port from the last open video request. */
    @Volatile var picturePort: Int? = null

    val commands = CopyOnWriteArrayList<Received>()
    val acks = CopyOnWriteArrayList<ByteArray>()

    private val framesSentCount = AtomicInteger()
    val framesSent: Int get() = framesSentCount.get()

    /** The id of the last frame sent. */
    @Volatile var lastFrameId: Int = -1
        private set

    @Volatile private var closed = false
    private var packetSeq = 0
    private var frameId = 0

    private val threads = listOf(
        thread(name = "fake-info", isDaemon = true) { serve(info) },
        thread(name = "fake-video", isDaemon = true) { serve(video) },
        thread(name = "fake-acks", isDaemon = true) { collectAcks() },
        thread(name = "fake-stream", isDaemon = true) { stream() },
    )

    fun commandsOf(cmd: Int): List<Received> = commands.filter { it.header.cmd == cmd }

    /** The first try of each [cmd] command: a slow reply makes the session retry with the same seq. */
    fun firstTriesOf(cmd: Int): List<Received> = commandsOf(cmd).distinctBy { it.header.seq }

    /** Sends [packet] to the session's status port, as the scope pushes status. */
    fun pushStatus(packet: ByteArray) {
        out.send(DatagramPacket(packet, packet.size, InetSocketAddress(LOOPBACK, statusPort)))
    }

    /**
     * Sends picture [datagrams] to the picture port, pausing briefly whenever the frame id changes so the session's
     * socket buffer never overflows.
     */
    fun replayPictures(datagrams: List<ByteArray>) {
        val port = checkNotNull(picturePort) { "no open video yet" }
        var lastId = -1
        for (datagram in datagrams) {
            val id = datagram[2].toInt() and 0xFF
            if (id != lastId) Thread.sleep(1)
            lastId = id
            out.send(DatagramPacket(datagram, datagram.size, InetSocketAddress(LOOPBACK, port)))
        }
    }

    override fun close() {
        closed = true
        info.close()
        video.close()
        out.close()
        threads.forEach { it.join(2_000) }
    }

    private fun serve(socket: DatagramSocket) {
        val buffer = ByteArray(4096)
        val packet = DatagramPacket(buffer, buffer.size)
        while (!closed) {
            packet.length = buffer.size
            try {
                socket.receive(packet)
            } catch (_: SocketException) {
                return
            }
            val bytes = buffer.copyOf(packet.length)
            val header = decodeHeader(bytes) ?: continue
            commands += Received(header, bytes, System.nanoTime())
            val reply = reply(header, bytes) ?: continue
            socket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
        }
    }

    private fun reply(header: CommandHeader, request: ByteArray): ByteArray? = when (header.cmd) {
        Cmd.DEVINFO -> when (devinfoReply) {
            DevinfoReply.NORMAL -> reply(header.seq, header.cmd, 0, ByteArray(0x80))
            DevinfoReply.SILENT -> null
            DevinfoReply.WRONG_SEQ -> reply(header.seq + 1, header.cmd, 0, ByteArray(0x80))
            DevinfoReply.WRONG_MAGIC -> reply(header.seq, header.cmd, 0, ByteArray(0x80)).also { it[0] = 0 }
        }
        Cmd.LED -> ledReplyStatus?.let { reply(header.seq, header.cmd, it, request.copyOfRange(12, 15)) }
        Cmd.OPEN_VIDEO -> {
            picturePort = readU16(request, 12)
            if (streamOnOpenVideo) streaming = true
            if (answerOpenVideo) reply(header.seq, header.cmd, 0, ByteArray(0)) else null
        }
        else -> reply(header.seq, header.cmd, 2, ByteArray(0))
    }

    private fun reply(seq: Int, cmd: Int, status: Int, payload: ByteArray): ByteArray =
        encodeCommand(seq, cmd, payload).also { it[9] = status.toByte() }

    private fun collectAcks() {
        val buffer = ByteArray(4096)
        val packet = DatagramPacket(buffer, buffer.size)
        while (!closed) {
            packet.length = buffer.size
            try {
                out.receive(packet)
            } catch (_: SocketException) {
                return
            }
            acks += buffer.copyOf(packet.length)
        }
    }

    private fun stream() {
        while (!closed) {
            val port = picturePort
            if (!streaming || port == null || framesSent >= frameLimit) {
                Thread.sleep(2)
                continue
            }
            try {
                sendFrame(port)
            } catch (_: IOException) {
                return
            }
            Thread.sleep(frameIntervalMillis)
        }
    }

    /** One frame of four fragments: a JPEG start, filler naming the frame, the end marker and the 5-byte trailer. */
    private fun sendFrame(port: Int) {
        val id = frameId
        frameId = (frameId + 1) and 0xFF
        val body = ByteArray(3000) { id.toByte() }
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + body + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        val trailer = ByteArray(5).also { writeS32(it, 1, jpeg.size) }
        val data = jpeg + trailer
        val chunks = data.toList().chunked(800).map { it.toByteArray() }
        val skip = if (dropFragmentOfNextFrame) 1 else -1
        dropFragmentOfNextFrame = false
        chunks.forEachIndexed { index, chunk ->
            val last = index == chunks.lastIndex
            val header = ByteArray(16)
            header[0] = 1
            header[1] = packetSeq.toByte()
            header[2] = id.toByte()
            header[3] = if (last) 1 else 0
            header[4] = if (last) chunks.size.toByte() else 0
            header[5] = 1
            writeS32(header, 6, 0x00605e44)
            writeU16(header, 12, 640)
            writeU16(header, 14, 480)
            packetSeq = (packetSeq + 1) and 0xFF
            if (index != skip) {
                val datagram = header + chunk
                out.send(DatagramPacket(datagram, datagram.size, InetSocketAddress(LOOPBACK, port)))
            }
        }
        lastFrameId = id
        framesSentCount.incrementAndGet()
    }
}

/** Loopback sockets for the session, every one remembered so a test can check they were all closed. */
internal class LoopbackSockets(
    /** Called before each socket is made, with the number of sockets made so far; throw from it to fail creation. */
    private val beforeCreate: (made: Int) -> Unit = {},
    /** Called before each send with the index of the sending socket; throw [IOException] to fail the send. */
    private val beforeSend: (socket: Int) -> Unit = {},
    /** Called after each datagram a socket receives, with that socket's index, before the session sees it. */
    private val afterReceive: (socket: Int) -> Unit = {},
) : SocketFactory {
    val created = CopyOnWriteArrayList<DatagramSocket>()

    override fun create(localPort: Int?): DatagramSocket {
        beforeCreate(created.size)
        val index = created.size
        val socket = object : DatagramSocket(InetSocketAddress(LOOPBACK, localPort ?: 0)) {
            override fun send(p: DatagramPacket) {
                beforeSend(index)
                super.send(p)
            }

            override fun receive(p: DatagramPacket) {
                super.receive(p)
                afterReceive(index)
            }
        }
        created += socket
        return socket
    }

    val allClosed: Boolean get() = created.all { it.isClosed }
}
