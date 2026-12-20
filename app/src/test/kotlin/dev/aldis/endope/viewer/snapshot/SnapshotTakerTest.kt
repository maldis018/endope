package dev.aldis.endope.viewer.snapshot

import dev.aldis.endope.settings.ViewerSettings
import java.io.IOException
import java.time.LocalDateTime
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest

private val ORIGINAL = byteArrayOf(1, 2, 3)
private val RENDERED = byteArrayOf(9, 8)
private val NOON = LocalDateTime.of(2026, 12, 19, 12, 0, 0)

private class FakeRenderer : SnapshotRenderer {
    val calls = mutableListOf<Triple<ByteArray, Float, Boolean>>()
    val threads = mutableListOf<Thread>()
    var failure: Exception? = null

    override fun render(jpeg: ByteArray, rotationDegrees: Float, masked: Boolean): ByteArray {
        calls += Triple(jpeg, rotationDegrees, masked)
        threads += Thread.currentThread()
        failure?.let { throw it }
        return RENDERED
    }
}

private class FakeWriter : SnapshotWriter {
    val written = mutableListOf<Pair<String, ByteArray>>()
    val threads = mutableListOf<Thread>()
    var failure: Throwable? = null

    override fun write(name: String, jpeg: ByteArray): String {
        threads += Thread.currentThread()
        failure?.let { throw it }
        written += name to jpeg
        return "content://media/$name"
    }
}

class SnapshotTakerTest {
    private val renderer = FakeRenderer()
    private val writer = FakeWriter()
    private val logged = mutableListOf<String>()

    private fun taker(now: () -> LocalDateTime = { NOON }) =
        SnapshotTaker(renderer, writer, { message, _ -> logged += message }, now, Dispatchers.Unconfined)

    @Test
    fun `as seen saves the rendered picture, turned and masked as asked`() = runTest {
        val result = taker().take(ORIGINAL, ViewerSettings(snapshotAsSeen = true, circularMask = true), 37.5f)

        assertEquals(SnapshotResult.Saved("content://media/Endope_20261219_120000.jpg"), result)
        assertContentEquals(RENDERED, writer.written.single().second)
        val (jpeg, angle, masked) = renderer.calls.single()
        assertContentEquals(ORIGINAL, jpeg)
        assertEquals(37.5f, angle)
        assertEquals(true, masked)
    }

    @Test
    fun `the mask setting reaches the renderer both ways`() = runTest {
        taker().take(ORIGINAL, ViewerSettings(snapshotAsSeen = true, circularMask = false), 0f)

        assertEquals(false, renderer.calls.single().third)
    }

    @Test
    fun `original saves the received bytes unchanged and draws nothing`() = runTest {
        val result = taker().take(ORIGINAL, ViewerSettings(snapshotAsSeen = false, circularMask = true), 37.5f)

        assertTrue(result is SnapshotResult.Saved)
        assertContentEquals(ORIGINAL, writer.written.single().second)
        assertEquals(emptyList(), renderer.calls)
    }

    @Test
    fun `with no picture nothing is saved`() = runTest {
        assertEquals(SnapshotResult.NoPicture, taker().take(null, ViewerSettings(), 0f))

        assertEquals(emptyList(), writer.written)
        assertEquals(emptyList(), renderer.calls)
    }

    @Test
    fun `two pictures in one second are saved under different names`() = runTest {
        val taker = taker()

        taker.take(ORIGINAL, ViewerSettings(snapshotAsSeen = false), 0f)
        taker.take(ORIGINAL, ViewerSettings(snapshotAsSeen = false), 0f)

        val names = writer.written.map { it.first }
        assertEquals(listOf("Endope_20261219_120000.jpg", "Endope_20261219_120000_1.jpg"), names)
    }

    @Test
    fun `a save that fails is logged and returned, never thrown`() = runTest {
        writer.failure = IOException("storage full")

        val result = taker().take(ORIGINAL, ViewerSettings(snapshotAsSeen = false), 0f)

        assertEquals(SnapshotResult.Failed, result)
        assertEquals(1, logged.size, "$logged")
    }

    @Test
    fun `a picture that cannot be drawn fails without saving anything`() = runTest {
        renderer.failure = IOException("does not decode")

        val result = taker().take(ORIGINAL, ViewerSettings(snapshotAsSeen = true), 0f)

        assertEquals(SnapshotResult.Failed, result)
        assertEquals(emptyList(), writer.written)
        assertEquals(1, logged.size, "$logged")
    }

    @Test
    fun `the caller being cancelled is not reported as a failed save`() = runTest {
        writer.failure = CancellationException("screen left")

        assertFailsWith<CancellationException> { taker().take(ORIGINAL, ViewerSettings(snapshotAsSeen = false), 0f) }
        assertEquals(emptyList(), logged)
    }

    @Test
    fun `drawing and writing both run on the given dispatcher, not on the caller's thread`() = runTest {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "snapshot-io") }
        try {
            val taker = SnapshotTaker(renderer, writer, { _, _ -> }, { NOON }, executor.asCoroutineDispatcher())

            taker.take(ORIGINAL, ViewerSettings(snapshotAsSeen = true), 0f)

            val drawn = renderer.threads.single()
            val written = writer.threads.single()
            assertEquals("snapshot-io", drawn.name)
            assertEquals("snapshot-io", written.name)
            assertNotEquals(Thread.currentThread(), drawn)
        } finally {
            executor.shutdown()
        }
    }
}
