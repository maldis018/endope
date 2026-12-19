package dev.aldis.endope.protocol

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a [ScopeSession] is. See "`ScopeSession` state machine" in docs/android-app-plan.md. */
public sealed interface SessionState {
    /** Not started, or stopped. No sockets are open. */
    public data object Idle : SessionState

    /** Sockets are bound and the session is talking to the camera; no frame has arrived yet. */
    public data object Connecting : SessionState

    /** Frames are arriving. */
    public data object Streaming : SessionState

    /**
     * No frame for [SessionConfig.reconnectAfter] since the last frame, or since open video was sent when no frame came
     * yet; the session is re-running device info and open video.
     */
    public data object Reconnecting : SessionState

    /**
     * The network itself is gone: creating a socket or sending failed with an [IOException], or the run died of an
     * unexpected error. Every socket is closed. A camera that stops answering never causes this state.
     */
    public data class Failed(val reason: String) : SessionState
}

/** Makes the UDP sockets of a [ScopeSession]. */
public fun interface SocketFactory {
    /** A UDP socket bound to localPort, or to an ephemeral port when null. The app binds it to the Wi-Fi Network. */
    @Throws(IOException::class)
    public fun create(localPort: Int?): DatagramSocket
}

/**
 * Timings and options of a [ScopeSession]. The defaults are the Suear app's and the C client's.
 *
 * @property address where the camera listens, and the local port it pushes status to.
 * @property ledOnConnect send LED on during the first connect. Reconnects don't send it, so an LED the user turned
 *   off with [ScopeSession.setLed] stays off.
 * @property resendAfter re-send open video when no frame arrived for this long.
 * @property reconnectAfter move to [SessionState.Reconnecting] when no frame arrived for this long (counted from open
 *   video until the first frame).
 * @property commandTimeout how long to wait for the reply to one try of a command.
 * @property commandRetries how many tries a command gets before it counts as unanswered.
 * @throws IllegalArgumentException when a duration is not positive or [commandRetries] is under 1, since either
 *   would make the session spin.
 */
public data class SessionConfig(
    val address: CameraAddress = CameraAddress(),
    val ledOnConnect: Boolean = true,
    val resendAfter: Duration = 2.seconds,
    val reconnectAfter: Duration = 10.seconds,
    val commandTimeout: Duration = 100.milliseconds,
    val commandRetries: Int = 20,
) {
    init {
        require(resendAfter.isPositive()) { "resendAfter must be positive, was $resendAfter" }
        require(reconnectAfter.isPositive()) { "reconnectAfter must be positive, was $reconnectAfter" }
        require(commandTimeout.isPositive()) { "commandTimeout must be positive, was $commandTimeout" }
        require(commandRetries >= 1) { "commandRetries must be at least 1, was $commandRetries" }
    }
}

/**
 * Numbers for the debug overlay.
 *
 * @property framesPerSecond complete frames per second over the last two seconds.
 * @property framesDropped frames the assembler gave up on since [ScopeSession.start].
 * @property lastStatusAtNanos [System.nanoTime] when the last battery status arrived, or null before the first.
 */
public data class SessionStats(val framesPerSecond: Double, val framesDropped: Long, val lastStatusAtNanos: Long?)

/** Largest UDP payload, so no datagram is ever cut short. */
private const val MAX_DATAGRAM = 65_536

/** Receive buffer asked for on the picture socket, as the C client does; the OS may grant less. */
private const val PICTURE_RECEIVE_BUFFER = 4 * 1024 * 1024

private val FPS_WINDOW = 2.seconds
private val MIN_WATCHDOG_TICK = 10.milliseconds
private val MAX_WATCHDOG_TICK = 250.milliseconds

/**
 * One connection to the scope: binds the picture and status sockets, runs the connect sequence, receives frames and
 * status, and keeps the stream alive. Behavior follows "`ScopeSession` state machine" in docs/android-app-plan.md and
 * the C client `client/suear_snap.c`.
 *
 * Connecting binds the picture socket (ephemeral) and the status socket ([CameraAddress.statusPort]), then sends
 * device info until the camera answers, LED on when [SessionConfig.ledOnConnect], and open video with the picture
 * port. The state becomes [SessionState.Streaming] when the first frame completes. Once open video has been sent, a
 * watchdog re-sends it after [SessionConfig.resendAfter] without a frame, and after [SessionConfig.reconnectAfter] moves
 * Connecting or Streaming to [SessionState.Reconnecting] and re-runs device info and open video until the camera speaks
 * again. Status pushes update [battery] and are acked when their byte 8 is set.
 *
 * Blocking socket work runs on [Dispatchers.IO] in coroutines launched in [scope]. Cancelling [scope] closes every
 * socket and leaves the state [SessionState.Idle]. All members are safe to call from any thread.
 */
public class ScopeSession(
    private val config: SessionConfig,
    private val socketFactory: SocketFactory,
    private val scope: CoroutineScope,
) {
    private val lock = Any()

    /** The run started by the last [start], until it is stopped or fails. Guarded by [lock]. */
    private var current: Run? = null

    /** Command sequence numbers, one per command and shared by its retries, from a random start as in the C client. */
    private val nextSeq = AtomicInteger(Random.nextInt(0x10000))

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    private val _battery = MutableStateFlow<Battery?>(null)
    private val _frames = MutableSharedFlow<Frame>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _stats = MutableStateFlow(SessionStats(0.0, 0, null))

    public val state: StateFlow<SessionState> = _state.asStateFlow()

    /** The last battery status the camera pushed in this run, or null before the first. */
    public val battery: StateFlow<Battery?> = _battery.asStateFlow()

    /** Complete frames. A slow collector skips to the newest frame instead of falling behind. */
    public val frames: SharedFlow<Frame> = _frames.asSharedFlow()

    public val stats: StateFlow<SessionStats> = _stats.asStateFlow()

    /** Idle or Failed moves to Connecting and starts a run; a no-op in any other state. */
    public fun start() {
        synchronized(lock) {
            if (current != null) return
            val run = Run()
            current = run
            _state.value = SessionState.Connecting
            _battery.value = null
            _stats.value = SessionStats(0.0, 0, null)
            run.job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { run.execute() }
            run.job.invokeOnCompletion { cause -> onRunCompleted(run, cause) }
            run.job.start()
        }
    }

    /**
     * Closes every socket and returns to Idle, then waits for the run's coroutines to finish. Safe to call more than
     * once and before [start]. The LED is left as it is.
     */
    public suspend fun stop() {
        val run = synchronized(lock) {
            val run = current
            current = null
            _state.value = SessionState.Idle
            run
        } ?: return
        run.cancelAndClose()
        run.job.join()
    }

    /**
     * Turns the scope's LED on or off. Returns true when the camera acknowledged with status 0, false when it did not
     * answer within [SessionConfig.commandRetries] tries, answered with an error, or no session is running.
     */
    public suspend fun setLed(on: Boolean): Boolean {
        val run = synchronized(lock) { current } ?: return false
        return withContext(Dispatchers.IO) {
            try {
                val reply = run.command(config.address.infoPort) { seq -> ledRequest(seq, on) }
                reply != null && reply.status == 0
            } catch (_: IOException) {
                false
            } catch (_: RunClosedException) {
                false
            }
        }
    }

    private fun onRunCompleted(run: Run, cause: Throwable?) {
        run.closeAll()
        synchronized(lock) {
            if (current !== run) return
            current = null
            _state.value = if (cause == null || cause is CancellationException) {
                SessionState.Idle
            } else {
                SessionState.Failed("unexpected error: $cause")
            }
        }
    }

    /** Thrown inside a run that was stopped while it opened a socket; it ends the run like a cancellation. */
    private class RunClosedException : CancellationException("session stopped")

    /** One start-to-stop lifetime: its job, its sockets and its stream state. */
    private inner class Run {
        lateinit var job: Job

        /** Every socket this run opened and has not closed yet. Guarded by itself, as is [closed]. */
        private val sockets = mutableSetOf<DatagramSocket>()
        private var closed = false

        /**
         * The camera's address, resolved on first use. Lazy and synchronized because [setLed] can send a command before
         * [execute] has run; a failed lookup throws [IOException] from whichever call needs it first.
         */
        private val host: InetAddress by lazy { InetAddress.getByName(config.address.host) }
        private val assembler = FrameAssembler()
        private val fps = RateMeter(FPS_WINDOW.inWholeNanoseconds)

        /** nanoTime of the last frame, or of the end of the last handshake if that is later. */
        @Volatile private var lastActivityAt = System.nanoTime()

        @Volatile private var framesReceived = 0L

        @Volatile private var framesDropped = 0L

        suspend fun execute() {
            try {
                coroutineScope {
                    // Blocking receives ignore cancellation but throw once their socket is closed. Undispatched, so the
                    // closer is waiting before any socket exists: a coroutine cancelled before its first dispatch never
                    // runs its body, which would leave the receivers blocked forever.
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            closeAll()
                        }
                    }
                    val picture = open(null)
                    val status = open(config.address.statusPort)
                    picture.receiveBufferSize = PICTURE_RECEIVE_BUFFER
                    launch { receivePictures(picture) }
                    launch { receiveStatus(status) }
                    control(picture.localPort)
                }
            } catch (e: IOException) {
                // Stop and scope cancellation cancel the run job and close its sockets, so any socket call in flight
                // throws. Only an error while the run job is still active means the network is gone. (A failing child
                // cancels the inner scope, and with it the closer, but not the run job.)
                if (!job.isCancelled) fail("network unavailable: ${e.message ?: e::class.simpleName}")
            }
        }

        /** Opens a socket owned by this run, or closes it at once and ends the run when the run was stopped. */
        fun open(localPort: Int?): DatagramSocket {
            val socket = socketFactory.create(localPort)
            synchronized(sockets) {
                if (!closed) {
                    sockets += socket
                    return socket
                }
            }
            socket.close()
            throw RunClosedException()
        }

        private fun release(socket: DatagramSocket) {
            synchronized(sockets) { sockets -= socket }
            socket.close()
        }

        fun closeAll() {
            val open = synchronized(sockets) {
                closed = true
                sockets.toList().also { sockets.clear() }
            }
            open.forEach { it.close() }
        }

        fun cancelAndClose() {
            job.cancel()
            closeAll()
        }

        /**
         * Runs [block] under the session lock only while this run is still the current one, so a run that was stopped
         * or has failed never writes the session's state, battery or stats after the next run started.
         */
        private inline fun ifCurrent(block: () -> Unit) {
            synchronized(lock) { if (current === this) block() }
        }

        private fun fail(reason: String) {
            ifCurrent {
                current = null
                _state.value = SessionState.Failed(reason)
            }
            cancelAndClose()
        }

        /** Sets the state to [to] when this run is still current and the state passes [from]. */
        private inline fun transition(from: (SessionState) -> Boolean, to: SessionState) {
            ifCurrent { if (from(_state.value)) _state.value = to }
        }

        private fun receivePictures(socket: DatagramSocket) {
            val buffer = ByteArray(MAX_DATAGRAM)
            val packet = DatagramPacket(buffer, buffer.size)
            while (true) {
                packet.length = buffer.size
                socket.receive(packet)
                val frame = assembler.accept(buffer, packet.length)
                framesDropped = assembler.stats.dropped
                if (frame == null) continue
                val now = System.nanoTime()
                lastActivityAt = now
                framesReceived++
                fps.record(now)
                _frames.tryEmit(frame)
                if (_state.value != SessionState.Streaming) {
                    transition(
                        { it == SessionState.Connecting || it == SessionState.Reconnecting },
                        SessionState.Streaming,
                    )
                }
            }
        }

        private fun receiveStatus(socket: DatagramSocket) {
            val buffer = ByteArray(MAX_DATAGRAM)
            val packet = DatagramPacket(buffer, buffer.size)
            while (true) {
                packet.length = buffer.size
                socket.receive(packet)
                val ack = statusAck(buffer, packet.length)
                if (ack != null) socket.send(DatagramPacket(ack, ack.size, packet.socketAddress))
                val battery = decodeStatus(buffer, packet.length) ?: continue
                val now = System.nanoTime()
                ifCurrent {
                    _battery.value = battery
                    _stats.update { it.copy(lastStatusAtNanos = now) }
                }
            }
        }

        /** The connect sequence, then the watchdog. Runs until the run ends. */
        private suspend fun control(picturePort: Int) {
            while (command(config.address.infoPort, ::devinfoRequest) == null) {
                // A silent camera is retried forever; only a network failure ends the run.
            }
            if (config.ledOnConnect) command(config.address.infoPort) { seq -> ledRequest(seq, true) }
            openVideo(picturePort)
            lastActivityAt = System.nanoTime()

            val tick = (minOf(config.resendAfter, config.reconnectAfter) / 4)
                .coerceIn(MIN_WATCHDOG_TICK, MAX_WATCHDOG_TICK)
            val resendNanos = config.resendAfter.inWholeNanoseconds
            val reconnectNanos = config.reconnectAfter.inWholeNanoseconds
            var lastResendAt = System.nanoTime()
            while (true) {
                delay(tick)
                publishRates()
                val now = System.nanoTime()
                val quietFor = now - lastActivityAt
                if (quietFor >= reconnectNanos) {
                    transition(
                        { it == SessionState.Streaming || it == SessionState.Connecting },
                        SessionState.Reconnecting,
                    )
                    reconnect(picturePort)
                    lastActivityAt = System.nanoTime()
                    lastResendAt = lastActivityAt
                } else if (minOf(quietFor, now - lastResendAt) >= resendNanos) {
                    openVideo(picturePort)
                    lastResendAt = System.nanoTime()
                }
            }
        }

        /** Re-runs device info and open video until the camera answers device info or a frame arrives. */
        private suspend fun reconnect(picturePort: Int) {
            val framesAtStart = framesReceived
            while (framesReceived == framesAtStart) {
                if (command(config.address.infoPort, ::devinfoRequest) != null) {
                    openVideo(picturePort)
                    return
                }
            }
        }

        /** Sends open video. A missing or error reply is ignored, as in the C client: frames may come anyway. */
        private suspend fun openVideo(picturePort: Int) {
            command(config.address.videoPort) { seq -> openVideoRequest(seq, picturePort) }
        }

        private fun publishRates() {
            val rate = fps.perSecond(System.nanoTime())
            val dropped = framesDropped
            ifCurrent { _stats.update { it.copy(framesPerSecond = rate, framesDropped = dropped) } }
        }

        /**
         * Sends a command to [port] on the camera and waits for the reply whose magic and seq match, as `sendudpmsg`
         * does: up to [SessionConfig.commandRetries] tries of [SessionConfig.commandTimeout] each, the same seq on
         * every try. Returns the reply header, or null when nothing matching arrived.
         *
         * Each command gets its own socket, so concurrent commands never read each other's replies.
         *
         * @throws IOException when the socket can't be made or the send fails: the network is gone.
         */
        suspend fun command(port: Int, request: (seq: Int) -> ByteArray): CommandHeader? {
            val seq = nextSeq.getAndIncrement() and 0xFFFF
            val bytes = request(seq)
            val socket = open(null)
            try {
                val out = DatagramPacket(bytes, bytes.size, InetSocketAddress(host, port))
                val buffer = ByteArray(MAX_DATAGRAM)
                val reply = DatagramPacket(buffer, buffer.size)
                val timeoutNanos = config.commandTimeout.inWholeNanoseconds
                repeat(config.commandRetries) {
                    currentCoroutineContext().ensureActive()
                    socket.send(out)
                    val deadline = System.nanoTime() + timeoutNanos
                    while (true) {
                        val remainingNanos = deadline - System.nanoTime()
                        if (remainingNanos <= 0) break
                        socket.soTimeout = ((remainingNanos + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                        reply.length = buffer.size
                        try {
                            socket.receive(reply)
                        } catch (_: SocketTimeoutException) {
                            break
                        } catch (_: PortUnreachableException) {
                            // An ICMP error from an earlier send; keep waiting for a reply until the deadline.
                            continue
                        }
                        val header = decodeHeader(buffer, reply.length)
                        if (header != null && header.seq == seq) return header
                    }
                }
                return null
            } finally {
                release(socket)
            }
        }
    }
}

/** Counts events in a sliding window of [windowNanos]. Thread-safe. */
internal class RateMeter(private val windowNanos: Long) {
    private val times = ArrayDeque<Long>()

    @Synchronized
    fun record(now: Long) {
        times.addLast(now)
        trim(now)
    }

    @Synchronized
    fun perSecond(now: Long): Double {
        trim(now)
        return times.size * 1e9 / windowNanos
    }

    private fun trim(now: Long) {
        while (times.isNotEmpty() && now - times.first() > windowNanos) times.removeFirst()
    }
}
