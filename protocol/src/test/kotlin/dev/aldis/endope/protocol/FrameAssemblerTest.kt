package dev.aldis.endope.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrameAssemblerTest {
    private val jpegStart = byteArrayOf(0xFF.toByte(), 0xD8.toByte())

    /** One picture datagram: [headerSize] header bytes (type 1 is 16, type 6 is 28) then [payload]. */
    private fun fragment(
        seq: Int,
        frameId: Int,
        payload: ByteArray,
        last: Boolean = false,
        count: Int = 0,
        type: Int = 1,
        flags: Int = 1,
        word: Long = 0x00605e44L,
    ): ByteArray {
        val headerSize = if (type == 6) 28 else 16
        val header = ByteArray(headerSize)
        header[0] = type.toByte()
        header[1] = seq.toByte()
        header[2] = frameId.toByte()
        header[3] = if (last) 1 else 0
        header[4] = count.toByte()
        header[5] = flags.toByte()
        for (i in 0 until 4) header[6 + i] = (word shr (8 * i)).toByte()
        header[12] = 0x80.toByte() // width 640, height 480
        header[13] = 0x02
        header[14] = 0xE0.toByte()
        header[15] = 0x01
        return header + payload
    }

    /** A payload that starts a JPEG, filled with a byte that identifies [tag]. */
    private fun start(tag: Int, size: Int = 8): ByteArray = jpegStart + ByteArray(size - 2) { tag.toByte() }

    private fun body(tag: Int, size: Int = 8): ByteArray = ByteArray(size) { tag.toByte() }

    @Test
    fun `joins the fragments of a frame in order and returns the frame on the last one`() {
        var now = 0L
        val assembler = FrameAssembler { now }
        val first = start(1)
        val middle = body(2)
        val tail = body(3, 5)

        assertNull(assembler.accept(fragment(10, 7, first)))
        assertNull(assembler.accept(fragment(11, 7, middle)))
        now = 123_456L
        val frame = assembler.accept(fragment(12, 7, tail, last = true, count = 3))

        assertNotNull(frame)
        assertContentEquals(first + middle + tail, frame.jpeg)
        assertEquals(7, frame.frameId)
        assertEquals(123_456L, frame.receivedAtNanos)
        assertEquals(Accel(x = 6, y = 23, z = -68), frame.accel)
        assertEquals(AssemblerStats(completed = 1, dropped = 0, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `a single fragment frame is complete`() {
        val assembler = FrameAssembler()

        val frame = assembler.accept(fragment(0, 3, start(9), last = true, count = 1))

        assertNotNull(frame)
        assertContentEquals(start(9), frame.jpeg)
    }

    @Test
    fun `reads the payload after the 28 byte header of a type 6 fragment`() {
        val assembler = FrameAssembler()

        assertNull(assembler.accept(fragment(0, 3, start(1), type = 6)))
        val frame = assembler.accept(fragment(1, 3, body(2), last = true, count = 2, type = 6))

        assertNotNull(frame)
        assertContentEquals(start(1) + body(2), frame.jpeg)
    }

    @Test
    fun `the frame has no accel when the camera did not mark it valid`() {
        val assembler = FrameAssembler()

        val frame = assembler.accept(fragment(0, 3, start(1), last = true, count = 1, flags = 0))

        assertNotNull(frame)
        assertNull(frame.accel)
    }

    @Test
    fun `a gap in the packet sequence drops the frame without stitching its neighbors`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1)))
        assembler.accept(fragment(1, 1, body(2)))
        // seq 2 was lost
        assertNull(assembler.accept(fragment(3, 1, body(3), last = true, count = 4)))
        assertEquals(AssemblerStats(completed = 0, dropped = 1, countMismatches = 0), assembler.stats)

        assembler.accept(fragment(4, 2, start(7)))
        val next = assembler.accept(fragment(5, 2, body(8), last = true, count = 2))

        assertNotNull(next)
        assertContentEquals(start(7) + body(8), next.jpeg)
        assertEquals(AssemblerStats(completed = 1, dropped = 1, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `a frame whose last fragment never comes is dropped when the next frame id arrives`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1)))
        assembler.accept(fragment(1, 1, body(2)))
        // frame 1's last fragment (seq 2) was lost; frame 2 follows

        assertNull(assembler.accept(fragment(3, 2, start(7))))
        assertEquals(1, assembler.stats.dropped)
        val next = assembler.accept(fragment(4, 2, body(8), last = true, count = 2))

        assertNotNull(next)
        assertContentEquals(start(7) + body(8), next.jpeg)
        assertEquals(AssemblerStats(completed = 1, dropped = 1, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `a frame that lost a fragment and its last fragment is counted as dropped once`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1)))
        assembler.accept(fragment(2, 1, body(2))) // seq 1 lost: dropped here
        // the last fragment is lost too; frame 2 follows

        assembler.accept(fragment(4, 2, start(7)))

        assertEquals(AssemblerStats(completed = 0, dropped = 1, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `a frame that does not start with FF D8 is dropped even when every fragment arrives`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, body(1)))
        assembler.accept(fragment(1, 1, body(2)))

        assertNull(assembler.accept(fragment(2, 1, body(3), last = true, count = 3)))
        assertEquals(AssemblerStats(completed = 0, dropped = 1, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `a first fragment too short to hold a JPEG start is dropped`() {
        val assembler = FrameAssembler()
        // The array holds FF D8 after the single payload byte, but the datagram ends before it.
        val datagram = fragment(0, 1, byteArrayOf(0xFF.toByte(), 0xD8.toByte()))

        assertNull(assembler.accept(datagram, length = 17))
        assertEquals(1, assembler.stats.dropped)
    }

    @Test
    fun `a frame joined mid-frame is dropped and the next whole frame is not affected`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(5, 1, body(1)))
        assembler.accept(fragment(6, 1, body(2), last = true, count = 11))

        assembler.accept(fragment(7, 2, start(7)))
        val next = assembler.accept(fragment(8, 2, body(8), last = true, count = 2))

        assertNotNull(next)
        assertContentEquals(start(7) + body(8), next.jpeg)
        assertEquals(AssemblerStats(completed = 1, dropped = 1, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `a byte 4 that disagrees with the fragments received is counted and the frame is kept`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1)))

        val frame = assembler.accept(fragment(1, 1, body(2), last = true, count = 1))

        assertNotNull(frame)
        assertContentEquals(start(1) + body(2), frame.jpeg)
        assertEquals(AssemblerStats(completed = 1, dropped = 0, countMismatches = 1), assembler.stats)
    }

    @Test
    fun `datagrams that are not picture fragments are ignored and do not disturb a frame`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1)))

        assertNull(assembler.accept(fragment(1, 1, body(9), type = 5)))
        assertNull(assembler.accept(ByteArray(10)))
        assertNull(assembler.accept(ByteArray(0)))
        assertNull(assembler.accept(fragment(1, 1, body(9)), length = 500))
        val frame = assembler.accept(fragment(1, 1, body(2), last = true, count = 2))

        assertNotNull(frame)
        assertContentEquals(start(1) + body(2), frame.jpeg)
        assertEquals(AssemblerStats(completed = 1, dropped = 0, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `the packet sequence wraps from 255 to 0 inside a frame`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(254, 9, start(1)))
        assembler.accept(fragment(255, 9, body(2)))
        assembler.accept(fragment(0, 9, body(3)))

        val frame = assembler.accept(fragment(1, 9, body(4), last = true, count = 4))

        assertNotNull(frame)
        assertContentEquals(start(1) + body(2) + body(3) + body(4), frame.jpeg)
        assertEquals(AssemblerStats(completed = 1, dropped = 0, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `a frame over the size limit is dropped and the next frame still assembles`() {
        val assembler = FrameAssembler()
        val chunk = 1456
        val fragmentsToOverflow = MAX_FRAME_BYTES / chunk + 1
        assembler.accept(fragment(0, 1, start(1, chunk)))
        for (i in 1 until fragmentsToOverflow) assembler.accept(fragment(i and 0xFF, 1, body(2, chunk)))

        assertNull(assembler.accept(fragment(fragmentsToOverflow and 0xFF, 1, body(3), last = true)))
        assertEquals(1, assembler.stats.dropped)
        assembler.accept(fragment(0, 2, start(7)))
        val next = assembler.accept(fragment(1, 2, body(8), last = true, count = 2))

        assertNotNull(next)
        assertContentEquals(start(7) + body(8), next.jpeg)
    }

    @Test
    fun `reset forgets the frame in progress but keeps the totals`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1)))
        assembler.accept(fragment(1, 1, body(2), last = true, count = 2))
        assembler.accept(fragment(0, 2, start(1)))
        assembler.accept(fragment(1, 2, body(2)))

        assembler.reset()

        // Without the reset this would complete frame 2 with the old stream's fragments.
        assertNull(assembler.accept(fragment(2, 2, body(3), last = true, count = 3)))
        assertEquals(AssemblerStats(completed = 1, dropped = 1, countMismatches = 0), assembler.stats)
        assembler.accept(fragment(3, 3, start(5)))
        assertNotNull(assembler.accept(fragment(4, 3, body(6), last = true, count = 2)))
    }

    @Test
    fun `a late copy of a completed frame's last fragment changes nothing`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1)))
        assembler.accept(fragment(1, 1, body(2), last = true, count = 2))

        assertNull(assembler.accept(fragment(1, 1, body(2), last = true, count = 2)))

        assertEquals(AssemblerStats(completed = 1, dropped = 0, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `a late fragment of the previous frame does not disturb the frame in progress`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1)))
        assembler.accept(fragment(1, 1, body(2), last = true, count = 2))
        assembler.accept(fragment(2, 2, start(7)))

        assertNull(assembler.accept(fragment(1, 1, body(2), last = true, count = 2)))
        val frame = assembler.accept(fragment(3, 2, body(8), last = true, count = 2))

        assertNotNull(frame)
        assertContentEquals(start(7) + body(8), frame.jpeg)
        assertEquals(AssemblerStats(completed = 2, dropped = 0, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `a late fragment of an abandoned frame does not count it or the frame in progress again`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1)))
        // frame 1's last fragment (seq 1) is late; frame 2 starts first
        assembler.accept(fragment(2, 2, start(7)))
        assertEquals(1, assembler.stats.dropped)

        assertNull(assembler.accept(fragment(1, 1, body(2), last = true, count = 2)))
        val frame = assembler.accept(fragment(3, 2, body(8), last = true, count = 2))

        assertNotNull(frame)
        assertContentEquals(start(7) + body(8), frame.jpeg)
        assertEquals(AssemblerStats(completed = 1, dropped = 1, countMismatches = 0), assembler.stats)
    }

    @Test
    fun `after a reset the new stream may start with the frame id the old stream ended on`() {
        val assembler = FrameAssembler()
        assembler.accept(fragment(0, 1, start(1), last = true, count = 1))

        assembler.reset()

        val frame = assembler.accept(fragment(0, 1, start(2), last = true, count = 1))
        assertNotNull(frame)
        assertContentEquals(start(2), frame.jpeg)
    }

    @Test
    fun `the accel and its validity come from the last fragment`() {
        val assembler = FrameAssembler()
        val otherWord = 0x0050FC02L // x=5, y=63, z=2
        assembler.accept(fragment(0, 1, start(1), word = otherWord))
        val withAccel = assembler.accept(fragment(1, 1, body(2), last = true, count = 2))
        assembler.accept(fragment(2, 2, start(1), word = otherWord))
        val withoutAccel = assembler.accept(fragment(3, 2, body(2), last = true, count = 2, flags = 0))

        assertEquals(Accel(x = 6, y = 23, z = -68), withAccel?.accel)
        assertNull(withoutAccel?.accel)
        assertNotNull(withoutAccel)
    }

    @Test
    fun `assembles exactly the complete frames of the Phase 0 fixture`() {
        val assembler = FrameAssembler()
        val frames = ArrayList<Frame>()
        for (record in loadFixtureDump()) {
            if (record.channel != DumpChannel.PICTURE || record.direction != DumpDirection.RECEIVED) continue
            assembler.accept(record.payload)?.let { frames += it }
        }

        // The README lists frame ids 189 to 255 then 0 to 126 and the six that never completed.
        val notComplete = setOf(189, 194, 21, 48, 122, 126)
        val expectedIds = ((189..255) + (0..126)).filter { it !in notComplete }
        assertEquals(188, expectedIds.size)
        assertEquals(expectedIds, frames.map { it.frameId })
        assertEquals(190, frames.first().frameId)
        assertEquals(125, frames.last().frameId)
        for (frame in frames) {
            val jpeg = frame.jpeg
            assertEquals(0xFF.toByte(), jpeg[0])
            assertEquals(0xD8.toByte(), jpeg[1])
            // FF D9, then the 5 byte trailer: a zero byte and the little-endian JPEG length.
            assertEquals(0xFF.toByte(), jpeg[jpeg.size - 7])
            assertEquals(0xD9.toByte(), jpeg[jpeg.size - 6])
            assertEquals(0, jpeg[jpeg.size - 5].toInt())
            val trailerLength = (0 until 4).sumOf { (jpeg[jpeg.size - 4 + it].toInt() and 0xFF) shl (8 * it) }
            assertEquals(jpeg.size - 5, trailerLength, "frame ${frame.frameId} trailer length")
            assertTrue(jpeg.size in 15_260..15_548, "frame ${frame.frameId} has ${jpeg.size} bytes")
            assertEquals(Accel(x = 6, y = 23, z = -68), frame.accel)
        }
        // The sixth frame, 126, was cut off by the end of the capture, so nothing ever dropped it.
        assertEquals(AssemblerStats(completed = 188, dropped = 5, countMismatches = 0), assembler.stats)
    }
}
