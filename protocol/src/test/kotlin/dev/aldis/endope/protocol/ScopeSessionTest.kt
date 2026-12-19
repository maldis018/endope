package dev.aldis.endope.protocol

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * [ScopeSession] against [FakeCamera] on loopback. Timings are short so the suite stays fast; the waits are bounded
 * polls with generous limits, and timing assertions only check lower bounds the session must respect.
 */
internal class ScopeSessionTest {
    private val resendAfter = 200.milliseconds
    private val reconnectAfter = 800.milliseconds
    private val commandTimeout = 40.milliseconds
    private val commandRetries = 3

    /** Upper bound for anything that should happen promptly; only reached when a test is failing. */
    private val patience = 5.seconds

    private fun config(camera: FakeCamera, ledOnConnect: Boolean = false, timeout: Duration = commandTimeout) =
        SessionConfig(
            address = camera.address,
            ledOnConnect = ledOnConnect,
            resendAfter = resendAfter,
            reconnectAfter = reconnectAfter,
            commandTimeout = timeout,
            commandRetries = commandRetries,
        )

    /** One session, its fake camera, sockets and scope, plus a log of every state the session went through. */
    private inner class Rig(
        ledOnConnect: Boolean = false,
        timeout: Duration = commandTimeout,
        val sockets: LoopbackSockets = LoopbackSockets(),
    ) : AutoCloseable {
        val camera = FakeCamera()
        val errors = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> errors += e })
        val session = ScopeSession(config(camera, ledOnConnect, timeout), sockets, scope)
        val states = CopyOnWriteArrayList<Pair<SessionState, Long>>()
        private val observers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        init {
            observers.launch { session.state.collect { states += it to System.nanoTime() } }
        }

        /** The frame ids the session emitted. Unconfined, so it runs in the emitting thread and sees every frame. */
        fun recordFrames(): MutableList<Frame> {
            val frames = CopyOnWriteArrayList<Frame>()
            observers.launch(start = CoroutineStart.UNDISPATCHED) { session.frames.collect { frames += it } }
            return frames
        }

        suspend fun awaitState(state: SessionState) {
            withTimeout(patience) { session.state.first { it == state } }
        }

        fun stateSeen(state: SessionState): Boolean = states.any { it.first == state }

        override fun close() {
            runBlocking { session.stop() }
            observers.cancel()
            scope.cancel()
            camera.close()
        }
    }

    /** Polls [condition] until it holds, failing after [patience]. */
    private suspend fun eventually(message: String, condition: () -> Boolean) {
        val start = TimeSource.Monotonic.markNow()
        while (!condition()) {
            if (start.elapsedNow() > patience) throw AssertionError("timed out waiting for: $message")
            delay(5)
        }
    }

    private fun statusPush(flag: Int, word: String = "16 01") =
        bytes("ee ff ee ff 86 00 09 00 0$flag 00 11 00 01 $word 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00")

    @Test
    fun `connects, streams frames and reports the battery from a status push`() = runBlocking {
        Rig().use { rig ->
            val frames = rig.recordFrames()
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            eventually("three frames") { frames.size >= 3 }
            assertTrue(frames.all { it.jpeg[0] == 0xFF.toByte() && it.jpeg[1] == 0xD8.toByte() })
            assertEquals(listOf(1, 1), frames.take(3).zipWithNext { a, b -> (b.frameId - a.frameId) and 0xFF })

            val open = rig.camera.commandsOf(Cmd.OPEN_VIDEO).first()
            assertEquals(rig.camera.picturePort, readU16(open.bytes, 12))
            assertTrue(rig.camera.commandsOf(Cmd.DEVINFO).first().atNanos < open.atNanos)

            rig.camera.pushStatus(statusPush(flag = 0))
            withTimeout(patience) { rig.session.battery.first { it != null } }
            assertEquals(Battery(percent = 11, charging = false, sensorOk = true), rig.session.battery.value)
            assertNotNull(rig.session.stats.value.lastStatusAtNanos)

            rig.camera.dropFragmentOfNextFrame = true
            eventually("the dropped frame counted") { rig.session.stats.value.framesDropped == 1L }
            assertTrue(rig.session.stats.value.framesPerSecond > 0)
        }
    }

    @Test
    fun `acks a status push only when its byte 8 is set`() = runBlocking {
        Rig().use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            rig.camera.pushStatus(statusPush(flag = 0))
            val flagged = statusPush(flag = 1)
            rig.camera.pushStatus(flagged)
            eventually("an ack") { rig.camera.acks.isNotEmpty() }
            delay(100)
            assertEquals(1, rig.camera.acks.size)
            assertContentEquals(statusAck(flagged), rig.camera.acks.single())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `sends LED on before open video only when ledOnConnect is set`(ledOnConnect: Boolean) = runBlocking {
        Rig(ledOnConnect = ledOnConnect).use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            val leds = rig.camera.commandsOf(Cmd.LED)
            if (ledOnConnect) {
                val led = leds.single()
                assertContentEquals(ledRequest(led.header.seq, on = true), led.bytes)
                assertTrue(led.atNanos < rig.camera.commandsOf(Cmd.OPEN_VIDEO).first().atNanos)
            } else {
                assertTrue(leds.isEmpty())
            }
        }
    }

    @Test
    fun `re-sends open video once the camera has been quiet for resendAfter, and the stream resumes`() = runBlocking {
        Rig().use { rig ->
            val frames = rig.recordFrames()
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            rig.camera.streaming = false
            Thread.sleep(20) // let a frame in progress finish
            val lastSent = rig.camera.lastFrameSentAt
            val framesBefore = rig.camera.framesSent

            eventually("a second open video") { rig.camera.commandsOf(Cmd.OPEN_VIDEO).size >= 2 }
            val resend = rig.camera.commandsOf(Cmd.OPEN_VIDEO)[1]
            assertTrue(resend.atNanos - lastSent >= resendAfter.inWholeNanoseconds, "re-sent too early")

            eventually("frames after the re-send") { frames.size > framesBefore + 2 }
            assertFalse(rig.stateSeen(SessionState.Reconnecting))
            assertEquals(SessionState.Streaming, rig.session.state.value)
        }
    }

    @Test
    fun `a camera silent past reconnectAfter gives Reconnecting, then Streaming when it speaks again`() = runBlocking {
        Rig().use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            rig.camera.devinfoReply = DevinfoReply.SILENT
            rig.camera.answerOpenVideo = false
            rig.camera.streamOnOpenVideo = false
            rig.camera.streaming = false
            Thread.sleep(20)
            val lastSent = rig.camera.lastFrameSentAt

            rig.awaitState(SessionState.Reconnecting)
            val reconnectingAt = rig.states.last { it.first == SessionState.Reconnecting }.second
            assertTrue(reconnectingAt - lastSent >= reconnectAfter.inWholeNanoseconds, "reconnected too early")
            val devinfosBefore = rig.camera.commandsOf(Cmd.DEVINFO).size
            eventually("devinfo re-sent while reconnecting") { rig.camera.commandsOf(Cmd.DEVINFO).size > devinfosBefore }
            assertEquals(SessionState.Reconnecting, rig.session.state.value)

            rig.camera.devinfoReply = DevinfoReply.NORMAL
            rig.camera.answerOpenVideo = true
            rig.camera.streamOnOpenVideo = true
            rig.awaitState(SessionState.Streaming)
            assertTrue(rig.states.none { it.first is SessionState.Failed })
        }
    }

    @ParameterizedTest
    @EnumSource(value = DevinfoReply::class, names = ["SILENT", "WRONG_SEQ", "WRONG_MAGIC"])
    fun `without a matching devinfo reply the session keeps retrying and never streams`(reply: DevinfoReply) =
        runBlocking {
            Rig().use { rig ->
                rig.camera.devinfoReply = reply
                rig.session.start()
                eventually("two rounds of devinfo") { rig.camera.commandsOf(Cmd.DEVINFO).size > commandRetries }

                val seqs = rig.camera.commandsOf(Cmd.DEVINFO).map { it.header.seq }
                assertEquals(1, seqs.take(commandRetries).distinct().size, "retries reuse the seq")
                assertTrue(seqs[commandRetries] != seqs[0], "a new round takes a new seq")
                assertTrue(rig.camera.commandsOf(Cmd.OPEN_VIDEO).isEmpty())
                assertEquals(listOf<SessionState>(SessionState.Idle, SessionState.Connecting), rig.states.map { it.first })
            }
        }

    @Test
    fun `a socket factory that throws IOException gives Failed, closes what it opened, and start recovers`() =
        runBlocking {
            var failing = true
            val sockets = LoopbackSockets(beforeCreate = { made -> if (failing && made == 1) throw IOException("no Wi-Fi") })
            Rig(sockets = sockets).use { rig ->
                rig.session.start()
                val failed = withTimeout(patience) { rig.session.state.first { it is SessionState.Failed } }
                assertIs<SessionState.Failed>(failed)
                assertTrue("no Wi-Fi" in failed.reason, failed.reason)
                eventually("sockets closed") { sockets.allClosed }

                failing = false
                rig.session.start()
                rig.awaitState(SessionState.Streaming)
            }
        }

    @Test
    fun `a send that throws IOException gives Failed and closes every socket`() = runBlocking {
        // Sockets 0 and 1 are the picture and status sockets; the first command socket can't send.
        val sockets = LoopbackSockets(sendFailsFrom = 2)
        Rig(sockets = sockets).use { rig ->
            rig.session.start()
            val failed = withTimeout(patience) { rig.session.state.first { it is SessionState.Failed } }
            assertIs<SessionState.Failed>(failed)
            eventually("sockets closed") { sockets.allClosed }
            assertTrue(rig.camera.commands.isEmpty())
        }
    }

    @Test
    fun `an unexpected error gives Failed, closes the sockets and reaches the scope`() = runBlocking {
        val sockets = LoopbackSockets(beforeCreate = { made -> check(made < 1) { "bug" } })
        Rig(sockets = sockets).use { rig ->
            rig.session.start()
            val failed = withTimeout(patience) { rig.session.state.first { it is SessionState.Failed } }
            assertIs<SessionState.Failed>(failed)
            assertTrue("bug" in failed.reason, failed.reason)
            assertTrue(sockets.allClosed)
            eventually("the error reaches the scope") { rig.errors.any { it is IllegalStateException } }
        }
    }

    @Test
    fun `stop closes every socket, leaves no coroutine running, returns to Idle and can start again`() = runBlocking {
        Rig().use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            rig.session.stop()
            assertEquals(SessionState.Idle, rig.session.state.value)
            assertTrue(rig.sockets.allClosed)
            assertTrue(rig.scope.coroutineContext.job.children.none { it.isActive })
            rig.session.stop()
            assertEquals(SessionState.Idle, rig.session.state.value)

            rig.session.start()
            rig.awaitState(SessionState.Streaming)
        }
    }

    @Test
    fun `stop returns promptly while a command is waiting for its reply`() = runBlocking {
        Rig(timeout = 30.seconds).use { rig ->
            rig.camera.devinfoReply = DevinfoReply.SILENT
            rig.session.start()
            eventually("devinfo sent") { rig.camera.commandsOf(Cmd.DEVINFO).isNotEmpty() }
            val start = TimeSource.Monotonic.markNow()
            withTimeout(patience) { rig.session.stop() }
            assertTrue(start.elapsedNow() < 2.seconds, "stop took ${start.elapsedNow()}")
            assertTrue(rig.sockets.allClosed)
            assertEquals(1, rig.camera.commandsOf(Cmd.DEVINFO).size)
        }
    }

    @Test
    fun `stop before start is safe`() = runBlocking {
        Rig().use { rig ->
            rig.session.stop()
            assertEquals(SessionState.Idle, rig.session.state.value)
            assertTrue(rig.sockets.created.isEmpty())
        }
    }

    @Test
    fun `cancelling the scope closes every socket and leaves Idle`() = runBlocking {
        Rig().use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            rig.scope.cancel()
            rig.awaitState(SessionState.Idle)
            eventually("sockets closed") { rig.sockets.allClosed }
        }
    }

    @Test
    fun `a slow frames collector skips to the newest frame`() = runBlocking {
        Rig().use { rig ->
            rig.camera.frameLimit = 20
            rig.camera.frameIntervalMillis = 5
            val all = rig.recordFrames()
            val slow = CopyOnWriteArrayList<Int>()
            val gate = CompletableDeferred<Unit>()
            rig.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                rig.session.frames.collect {
                    slow += it.frameId
                    gate.await()
                }
            }
            rig.session.start()
            eventually("all frames sent and emitted") {
                rig.camera.framesSent == 20 && all.lastOrNull()?.frameId == rig.camera.lastFrameId
            }
            assertEquals(20, all.size)
            gate.complete(Unit)
            eventually("the slow collector caught up") { slow.size == 2 }
            delay(50)
            assertEquals(listOf(all.first().frameId, all.last().frameId), slow.toList())
        }
    }

    @Test
    fun `setLed returns true when the camera acks`() = runBlocking {
        Rig().use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            assertTrue(rig.session.setLed(false))
            val led = rig.camera.commandsOf(Cmd.LED).single()
            assertContentEquals(ledRequest(led.header.seq, on = false), led.bytes)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["silent", "error"])
    fun `setLed returns false when the camera does not ack`(how: String) = runBlocking {
        Rig().use { rig ->
            rig.camera.ledReplyStatus = if (how == "silent") null else 2
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            assertFalse(rig.session.setLed(true))
            val expectedTries = if (how == "silent") commandRetries else 1
            assertEquals(expectedTries, rig.camera.commandsOf(Cmd.LED).size)
        }
    }

    @Test
    fun `setLed returns false without sending when no session is running`() = runBlocking {
        Rig().use { rig ->
            assertFalse(rig.session.setLed(true))
            assertTrue(rig.sockets.created.isEmpty())
            assertTrue(rig.camera.commands.isEmpty())
        }
    }

    @Test
    fun `replaying the fixture's picture datagrams emits its 188 complete frames`() = runBlocking {
        val pictures = loadFixtureDump()
            .filter { it.channel == DumpChannel.PICTURE && it.direction == DumpDirection.RECEIVED }
            .map { it.payload }
        Rig().use { rig ->
            rig.camera.streamOnOpenVideo = false
            val frames = rig.recordFrames()
            rig.session.start()
            eventually("open video") { rig.camera.picturePort != null }
            rig.camera.replayPictures(pictures)
            eventually("188 frames") { frames.size >= 188 }
            delay(100)
            assertEquals(188, frames.size)
            assertEquals(190, frames.first().frameId)
            assertEquals(125, frames.last().frameId)
            assertEquals(SessionState.Streaming, rig.session.state.value)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["resendAfter", "reconnectAfter", "commandTimeout", "commandRetries"])
    fun `SessionConfig rejects settings that would make the session spin`(field: String) {
        assertFailsWith<IllegalArgumentException> {
            when (field) {
                "resendAfter" -> SessionConfig(resendAfter = Duration.ZERO)
                "reconnectAfter" -> SessionConfig(reconnectAfter = Duration.ZERO)
                "commandTimeout" -> SessionConfig(commandTimeout = Duration.ZERO)
                else -> SessionConfig(commandRetries = 0)
            }
        }
    }
}
