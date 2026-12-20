package dev.aldis.endope.protocol

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * [ScopeSession] against [FakeCamera] on loopback. Timings are short so the suite stays fast; the waits are bounded
 * polls with generous limits. Timing assertions check lower bounds the session must respect, and the watchdog's upper
 * bounds sit below the config defaults.
 */
internal class ScopeSessionTest {
    private val resendAfter = 200.milliseconds
    private val reconnectAfter = 800.milliseconds
    private val commandTimeout = 40.milliseconds
    private val commandRetries = 3

    /** Upper bound for anything that should happen promptly, generous for a loaded machine; reached only on failure. */
    private val patience = 15.seconds

    /**
     * Upper bounds for the watchdog, each below the [SessionConfig] default it stands in for (2 s and 10 s), so a
     * session that ignored the configured value would fail even though [patience] is longer.
     */
    private val resendWithin = 1.5.seconds
    private val reconnectWithin = 5.seconds

    private fun config(camera: FakeCamera, ledOnConnect: Boolean, timeout: Duration, reconnect: Duration) =
        SessionConfig(
            address = camera.address,
            ledOnConnect = ledOnConnect,
            resendAfter = resendAfter,
            reconnectAfter = reconnect,
            commandTimeout = timeout,
            commandRetries = commandRetries,
        )

    /** One session, its fake camera, sockets and scope, plus a log of every state the session went through. */
    private inner class Rig(
        ledOnConnect: Boolean = false,
        timeout: Duration = commandTimeout,
        reconnect: Duration = reconnectAfter,
        val sockets: LoopbackSockets = LoopbackSockets(),
    ) : AutoCloseable {
        val camera = FakeCamera()
        val errors = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> errors += e })
        val session = ScopeSession(config(camera, ledOnConnect, timeout, reconnect), sockets, scope)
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
            val leds = rig.camera.firstTriesOf(Cmd.LED)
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
    fun `re-sends open video every resendAfter while the camera is quiet, and the stream resumes`() = runBlocking {
        Rig(reconnect = 30.seconds).use { rig ->
            val frames = rig.recordFrames()
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            rig.camera.streamOnOpenVideo = false
            rig.camera.streaming = false
            val framesBefore = frames.size

            eventually("two re-sends") { rig.camera.firstTriesOf(Cmd.OPEN_VIDEO).size >= 3 }
            val (_, first, second) = rig.camera.firstTriesOf(Cmd.OPEN_VIDEO).map { it.atNanos }
            // Timed from the last frame the session completed: under load the camera's last frame may be lost.
            val lastSeen = frames.last { it.receivedAtNanos < first }.receivedAtNanos
            assertTrue(first - lastSeen >= resendAfter.inWholeNanoseconds, "re-sent too early")
            assertTrue(first - lastSeen < resendWithin.inWholeNanoseconds, "re-sent too late")
            assertTrue(second - first >= resendAfter.inWholeNanoseconds, "re-sent again too early")

            rig.camera.streamOnOpenVideo = true
            eventually("frames after a re-send") { frames.size > framesBefore + 2 }
            assertFalse(rig.stateSeen(SessionState.Reconnecting))
            assertEquals(SessionState.Streaming, rig.session.state.value)
        }
    }

    @Test
    fun `a camera that answers but sends no video gets open video again, then Reconnecting, then recovers`() =
        runBlocking {
            Rig().use { rig ->
                rig.camera.streamOnOpenVideo = false
                rig.session.start()
                rig.awaitState(SessionState.Reconnecting)
                val reconnectingAt = rig.states.last { it.first == SessionState.Reconnecting }.second
                val opens = rig.camera.firstTriesOf(Cmd.OPEN_VIDEO).map { it.atNanos }
                val firstOpen = opens.first()
                assertTrue(reconnectingAt - firstOpen >= reconnectAfter.inWholeNanoseconds, "reconnected too early")
                assertTrue(reconnectingAt - firstOpen < reconnectWithin.inWholeNanoseconds, "reconnected too late")
                val resent = opens.drop(1).firstOrNull { it < reconnectingAt }
                assertNotNull(resent, "no open video re-sent before Reconnecting")
                assertTrue(resent - firstOpen >= resendAfter.inWholeNanoseconds, "re-sent too early")
                assertTrue(resent - firstOpen < resendWithin.inWholeNanoseconds, "re-sent too late")
                eventually("devinfo re-run") {
                    rig.camera.commandsOf(Cmd.DEVINFO).any { it.atNanos > reconnectingAt }
                }

                rig.camera.streamOnOpenVideo = true
                rig.awaitState(SessionState.Streaming)
                assertEquals(
                    listOf(SessionState.Idle, SessionState.Connecting, SessionState.Reconnecting, SessionState.Streaming),
                    rig.states.map { it.first },
                )
            }
        }

    @Test
    fun `frames coming back during Reconnecting end the devinfo retries`() = runBlocking {
        Rig().use { rig ->
            val frames = rig.recordFrames()
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            rig.camera.devinfoReply = DevinfoReply.SILENT
            rig.camera.streamOnOpenVideo = false
            rig.camera.streaming = false
            rig.awaitState(SessionState.Reconnecting)
            val reconnectingAt = rig.states.last { it.first == SessionState.Reconnecting }.second
            val quietFor = reconnectingAt - frames.last().receivedAtNanos
            assertTrue(quietFor < reconnectWithin.inWholeNanoseconds, "reconnected too late")
            eventually("devinfo retried") { rig.camera.commandsOf(Cmd.DEVINFO).size >= 2 }

            rig.camera.streaming = true
            rig.awaitState(SessionState.Streaming)
            val devinfos = rig.camera.commandsOf(Cmd.DEVINFO).size
            delay(400)
            assertTrue(rig.camera.commandsOf(Cmd.DEVINFO).size - devinfos <= commandRetries, "devinfo kept going")
        }
    }

    @Test
    fun `a camera silent past reconnectAfter gives Reconnecting, then Streaming when it speaks again`() = runBlocking {
        Rig().use { rig ->
            val frames = rig.recordFrames()
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            rig.camera.devinfoReply = DevinfoReply.SILENT
            rig.camera.answerOpenVideo = false
            rig.camera.streamOnOpenVideo = false
            rig.camera.streaming = false

            rig.awaitState(SessionState.Reconnecting)
            val reconnectingAt = rig.states.last { it.first == SessionState.Reconnecting }.second
            val lastSeen = frames.last().receivedAtNanos
            assertTrue(reconnectingAt - lastSeen >= reconnectAfter.inWholeNanoseconds, "reconnected too early")
            assertTrue(reconnectingAt - lastSeen < reconnectWithin.inWholeNanoseconds, "reconnected too late")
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
                assertEquals("network unavailable: no Wi-Fi", failed.reason)
                eventually("sockets closed") { sockets.allClosed }
                assertTrue(rig.errors.isEmpty(), "a network failure is a state, not an error: ${rig.errors}")

                failing = false
                rig.session.start()
                rig.awaitState(SessionState.Streaming)
            }
        }

    @Test
    fun `a send that throws IOException gives Failed and closes every socket`() = runBlocking {
        // Sockets 0 and 1 are the picture and status sockets; the first command socket can't send.
        val sockets = LoopbackSockets(beforeSend = { index -> if (index >= 2) throw IOException("Network is unreachable") })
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
            assertTrue(start.elapsedNow() < 5.seconds, "stop took ${start.elapsedNow()}") // the command timeout is 30 s
            assertTrue(rig.sockets.allClosed)
            assertEquals(1, rig.camera.commandsOf(Cmd.DEVINFO).size)
        }
    }

    @Test
    fun `start while a run is going is a no-op`() = runBlocking {
        Rig().use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            rig.session.start()
            delay(100)
            assertEquals(SessionState.Streaming, rig.session.state.value)
            assertEquals(1, rig.camera.firstTriesOf(Cmd.DEVINFO).size)
        }
    }

    @Test
    fun `a run stopped while it makes a socket does not overwrite Idle when the factory then throws`() =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            // Sockets 0 and 1 are the picture and status sockets; block the first command socket until stop ran.
            val sockets = LoopbackSockets(beforeCreate = { made ->
                if (made == 2) {
                    entered.countDown()
                    release.await()
                    throw IOException("network went away")
                }
            })
            Rig(sockets = sockets).use { rig ->
                rig.session.start()
                assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
                val stopping = launch(Dispatchers.Default) { rig.session.stop() }
                rig.awaitState(SessionState.Idle)
                release.countDown()
                withTimeout(patience) { stopping.join() }
                assertEquals(SessionState.Idle, rig.session.state.value)
                assertTrue(sockets.allClosed)
            }
        }

    @Test
    fun `a stopped run does not write the battery of the run after it`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holdStatus = AtomicBoolean(false)
        // Socket 1 is the first run's status socket: hold the push it received until the next run has started.
        val sockets = LoopbackSockets(afterReceive = { index ->
            if (index == 1 && holdStatus.compareAndSet(true, false)) {
                entered.countDown()
                release.await()
            }
        })
        Rig(sockets = sockets).use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            holdStatus.set(true)
            rig.camera.pushStatus(statusPush(flag = 0))
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            val stopping = launch(Dispatchers.Default) { rig.session.stop() }
            rig.awaitState(SessionState.Idle)
            rig.session.start()
            release.countDown()
            withTimeout(patience) { stopping.join() }
            assertEquals(null, rig.session.battery.value)
            assertTrue(rig.session.stats.value.lastStatusAtNanos == null)
        }
    }

    @Test
    fun `a setLed caught by stop while it makes its socket sends nothing and returns false`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockNext = AtomicBoolean(false)
        val sockets = LoopbackSockets(beforeCreate = {
            if (blockNext.compareAndSet(true, false)) {
                entered.countDown()
                release.await()
            }
        })
        Rig(sockets = sockets).use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            blockNext.set(true)
            val led = async(Dispatchers.Default) { rig.session.setLed(true) }
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            rig.session.stop()
            release.countDown()
            assertFalse(withTimeout(patience) { led.await() })
            assertTrue(rig.camera.commandsOf(Cmd.LED).isEmpty())
            assertTrue(sockets.allClosed)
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
    fun `cancelling the scope while a command is being sent leaves Idle, not Failed`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Socket 2 is the first command socket: hold its devinfo send until the scope is cancelled and the socket
        // closed, so the send then throws "Socket is closed".
        val sockets = LoopbackSockets(beforeSend = { index ->
            if (index == 2 && entered.count > 0) {
                entered.countDown()
                release.await()
            }
        })
        Rig(sockets = sockets).use { rig ->
            rig.session.start()
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            rig.scope.cancel()
            eventually("the command socket closed") { sockets.created[2].isClosed }
            release.countDown()
            rig.awaitState(SessionState.Idle)
            assertTrue(rig.states.none { it.first is SessionState.Failed }, rig.states.toString())
            assertTrue(sockets.allClosed)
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
            // Which frame the slow collector takes first depends on when Default dispatches it; what the buffer of one
            // with DROP_OLDEST guarantees is that it ends on the newest frame and skips nearly all the others.
            eventually("the slow collector reached the newest frame") { slow.lastOrNull() == all.last().frameId }
            delay(50)
            assertTrue(slow.size <= 2, "the slow collector saw $slow")
            assertTrue(slow.first() in all.map { it.frameId })
        }
    }

    @Test
    fun `setLed returns true when the camera acks`() = runBlocking {
        Rig().use { rig ->
            rig.session.start()
            rig.awaitState(SessionState.Streaming)
            assertTrue(rig.session.setLed(false))
            val led = rig.camera.firstTriesOf(Cmd.LED).single()
            assertContentEquals(ledRequest(led.header.seq, on = false), led.bytes)
        }
    }

    @Test
    fun `setLed right after start, before the run has its sockets, reaches the camera`() = runBlocking {
        // A long timeout: this is about the race, not about a camera starved of CPU missing a 40 ms reply.
        Rig(timeout = 1.seconds).use { rig ->
            // The run resolves the camera address on Dispatchers.IO; a setLed that wins the race used to find it unset.
            repeat(100) { attempt ->
                rig.session.start()
                assertTrue(rig.session.setLed(true), "attempt $attempt")
                rig.session.stop()
            }
            assertEquals(100, rig.camera.firstTriesOf(Cmd.LED).size)
            assertTrue(rig.sockets.allClosed)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["silent", "error"])
    fun `setLed returns false when the camera does not ack`(how: String) = runBlocking {
        // An error reply must end the command at once, so that case uses a timeout no loaded test machine misses.
        Rig(timeout = if (how == "silent") commandTimeout else 1.seconds).use { rig ->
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
