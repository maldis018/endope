package dev.aldis.endope.viewer.snapshot

import dev.aldis.endope.settings.ViewerSettings
import java.io.IOException
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val PICTURE = byteArrayOf(1, 2, 3)
private val ORIGINALS = ViewerSettings(snapshotAsSeen = false)

private class CountingWriter : SnapshotWriter {
    val names = mutableListOf<String>()
    var failure: Exception? = null

    override fun write(name: String, jpeg: ByteArray): String {
        failure?.let { throw it }
        names += name
        return "content://media/$name"
    }
}

class SnapshotCameraTest {
    private val writer = CountingWriter()

    /**
     * A camera whose saves wait on the test scheduler (the taker's dispatcher), so a save is "in progress" until
     * [runCurrent].
     */
    private fun TestScope.camera(): SnapshotCamera {
        val taker = SnapshotTaker(
            renderer = { jpeg, _, _ -> jpeg },
            writer = writer,
            log = { _, _ -> },
            now = { LocalDateTime.of(2026, 12, 19, 12, 0, 0) },
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        return SnapshotCamera(taker, backgroundScope)
    }

    @Test
    fun `a shot is accepted with a picture, shows as saving, then lands as the thumbnail`() = runTest {
        val camera = camera()
        assertNull(camera.state.value.lastUri)

        assertTrue(camera.shoot(PICTURE, ORIGINALS, 0f, live = true))
        assertTrue(camera.state.value.saving)
        assertEquals(1, camera.state.value.shots)
        assertNull(camera.state.value.lastUri, "not before the save is done")

        runCurrent()
        assertFalse(camera.state.value.saving)
        assertEquals("content://media/Endope_20261219_120000.jpg", camera.state.value.lastUri)
    }

    @Test
    fun `with no picture the shot is refused and changes nothing`() = runTest {
        val camera = camera()

        assertFalse(camera.shoot(null, ORIGINALS, 0f, live = true))
        runCurrent()

        assertEquals(SnapshotCamera.State(), camera.state.value)
        assertEquals(emptyList(), writer.names)
    }

    @Test
    fun `while the link is not live the shot is refused and changes nothing`() = runTest {
        val camera = camera()

        assertFalse(camera.shoot(PICTURE, ORIGINALS, 0f, live = false))
        assertFalse(camera.enabled(hasPicture = true, live = false))
        runCurrent()

        assertEquals(SnapshotCamera.State(), camera.state.value)
        assertEquals(emptyList(), writer.names, "a stale picture is not saved")
    }

    @Test
    fun `a second tap while the first is saving is refused and saves nothing more`() = runTest {
        val camera = camera()
        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)

        assertFalse(camera.shoot(PICTURE, ORIGINALS, 0f, live = true))
        assertEquals(1, camera.state.value.shots, "a refused tap does not flash")
        runCurrent()

        assertEquals(1, writer.names.size)
    }

    @Test
    fun `after a save the shutter works again and the newest picture is the thumbnail`() = runTest {
        val camera = camera()
        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)
        runCurrent()
        assertTrue(camera.enabled(hasPicture = true, live = true))

        assertTrue(camera.shoot(PICTURE, ORIGINALS, 0f, live = true))
        runCurrent()

        assertEquals(2, writer.names.size)
        assertEquals("content://media/Endope_20261219_120000_1.jpg", camera.state.value.lastUri)
    }

    @Test
    fun `a failed save counts one failure, keeps the old thumbnail and leaves the shutter working`() = runTest {
        val camera = camera()
        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)
        runCurrent()
        val first = camera.state.value.lastUri

        writer.failure = IOException("storage full")
        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)
        runCurrent()

        assertEquals(1, camera.state.value.failures)
        assertFalse(camera.state.value.saving)
        assertEquals(first, camera.state.value.lastUri, "a failure does not replace the thumbnail")
        assertTrue(camera.enabled(hasPicture = true, live = true))
    }

    @Test
    fun `a failure waits for a screen and is delivered to one that appears later`() = runTest {
        val camera = camera()
        writer.failure = IOException("storage full")
        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)
        runCurrent()

        var told = false
        backgroundScope.launch {
            camera.awaitFailure()
            told = true
        }
        runCurrent()

        assertTrue(told, "a screen rebuilt after the save still hears about it")
    }

    @Test
    fun `with no failure waiting a screen is not told anything`() = runTest {
        val camera = camera()
        var told = false
        backgroundScope.launch {
            camera.awaitFailure()
            told = true
        }
        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)
        runCurrent()

        assertFalse(told, "a successful save is not a failure")
    }

    @Test
    fun `a failure stays until its message was shown, so a screen that left mid message hands it on`() = runTest {
        val camera = camera()
        writer.failure = IOException("storage full")
        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)
        runCurrent()
        val firstScreen = backgroundScope.launch {
            camera.awaitFailure()
            awaitCancellation() // showing the message when the tablet turns
        }
        runCurrent()
        firstScreen.cancelAndJoin()

        var told = false
        backgroundScope.launch {
            camera.awaitFailure()
            told = true
        }
        runCurrent()

        assertTrue(told)
        camera.failureShown()
        assertEquals(0, camera.state.value.failures)
    }

    @Test
    fun `each failure needs its own acknowledgement and the count never goes below zero`() = runTest {
        val camera = camera()
        writer.failure = IOException("storage full")
        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)
        runCurrent()
        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)
        runCurrent()
        assertEquals(2, camera.state.value.failures)

        camera.failureShown()
        assertEquals(1, camera.state.value.failures)
        camera.failureShown()
        camera.failureShown()
        assertEquals(0, camera.state.value.failures)
    }

    @Test
    fun `a successful save raises no failure`() = runTest {
        val camera = camera()

        camera.shoot(PICTURE, ORIGINALS, 0f, live = true)
        runCurrent()

        assertEquals(0, camera.state.value.failures)
    }
}
