package dev.aldis.endope.viewer.snapshot

import dev.aldis.endope.settings.ViewerSettings
import java.io.IOException
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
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

        assertTrue(camera.shoot(PICTURE, ORIGINALS, 0f))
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

        assertFalse(camera.shoot(null, ORIGINALS, 0f))
        runCurrent()

        assertEquals(SnapshotCamera.State(), camera.state.value)
        assertEquals(emptyList(), writer.names)
    }

    @Test
    fun `a second tap while the first is saving is refused and saves nothing more`() = runTest {
        val camera = camera()
        camera.shoot(PICTURE, ORIGINALS, 0f)

        assertFalse(camera.shoot(PICTURE, ORIGINALS, 0f))
        assertEquals(1, camera.state.value.shots, "a refused tap does not flash")
        runCurrent()

        assertEquals(1, writer.names.size)
    }

    @Test
    fun `after a save the shutter works again and the newest picture is the thumbnail`() = runTest {
        val camera = camera()
        camera.shoot(PICTURE, ORIGINALS, 0f)
        runCurrent()
        assertTrue(camera.enabled(hasPicture = true))

        assertTrue(camera.shoot(PICTURE, ORIGINALS, 0f))
        runCurrent()

        assertEquals(2, writer.names.size)
        assertEquals("content://media/Endope_20261219_120000_1.jpg", camera.state.value.lastUri)
    }

    @Test
    fun `a failed save reports once, keeps the old thumbnail and leaves the shutter working`() = runTest {
        val camera = camera()
        val failures = mutableListOf<Unit>()
        backgroundScope.launch { camera.failures.collect { failures += it } }
        camera.shoot(PICTURE, ORIGINALS, 0f)
        runCurrent()
        val first = camera.state.value.lastUri

        writer.failure = IOException("storage full")
        camera.shoot(PICTURE, ORIGINALS, 0f)
        runCurrent()

        assertEquals(1, failures.size)
        assertFalse(camera.state.value.saving)
        assertEquals(first, camera.state.value.lastUri, "a failure does not replace the thumbnail")
        assertTrue(camera.enabled(hasPicture = true))
    }

    @Test
    fun `a failure with nobody collecting yet is delivered when a screen does collect`() = runTest {
        val camera = camera()
        writer.failure = IOException("storage full")
        camera.shoot(PICTURE, ORIGINALS, 0f)
        runCurrent()

        val failures = mutableListOf<Unit>()
        CoroutineScope(StandardTestDispatcher(testScheduler)).launch { camera.failures.collect { failures += it } }
        runCurrent()

        assertEquals(1, failures.size, "a screen rebuilt after the save still hears about it")
    }

    @Test
    fun `a successful save raises no failure`() = runTest {
        val camera = camera()
        val failures = mutableListOf<Unit>()
        backgroundScope.launch { camera.failures.collect { failures += it } }

        camera.shoot(PICTURE, ORIGINALS, 0f)
        runCurrent()

        assertEquals(0, failures.size)
    }
}
