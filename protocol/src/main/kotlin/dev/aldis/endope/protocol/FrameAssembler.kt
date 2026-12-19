package dev.aldis.endope.protocol

/** The largest frame the assembler collects. A real frame is 10 to 50 KB; this only bounds runaway input. */
internal const val MAX_FRAME_BYTES: Int = 2 * 1024 * 1024

private const val INITIAL_BUFFER_BYTES = 32 * 1024
private const val NO_FRAME = -1

/**
 * Turns picture datagrams into whole JPEG frames.
 *
 * A frame is complete when its fragments share one frame id, have contiguous packet sequence numbers
 * (mod 256), the first fragment's data starts `FF D8`, and the last carries the last flag. A gap, a
 * frame id change before the last flag, a missing JPEG start or a frame over [MAX_FRAME_BYTES] drops the
 * frame, and its remaining fragments are discarded, so a frame is never stitched to its neighbor. The
 * fragment count in byte 4 is only compared: a disagreement is counted in [AssemblerStats.countMismatches]
 * and the frame is kept (see "Phase 0 results" in docs/protocol.md).
 *
 * Not thread-safe: one receiver coroutine owns it.
 */
public class FrameAssembler(private val clock: () -> Long = System::nanoTime) {
    private var buffer = ByteArray(INITIAL_BUFFER_BYTES)
    private var size = 0
    private var fragments = 0

    /** Frame id being collected, or [NO_FRAME] between frames. */
    private var currentFrameId = NO_FRAME
    private var nextPacketSeq = 0

    /**
     * Id of the frame that ended most recently, completed or abandoned, or [NO_FRAME]. A fragment that
     * carries it is a late, reordered or duplicate datagram of a frame already settled, and is ignored.
     */
    private var lastEndedFrameId = NO_FRAME

    /** True once the current frame has been counted as dropped; its remaining fragments are ignored. */
    private var discarding = false

    private var completed = 0L
    private var dropped = 0L
    private var countMismatches = 0L

    /** Counters since this assembler was created; [reset] does not clear them. */
    public val stats: AssemblerStats
        get() = AssemblerStats(completed, dropped, countMismatches)

    /**
     * Feeds one picture datagram. Returns the frame this datagram completes, else null.
     *
     * Datagrams that are not picture fragments, a [length] that does not fit [data], and stray fragments
     * of the frame that ended just before the current one are ignored. Only the one most recent ended
     * frame is remembered, so a fragment delayed by more than a frame is not recognized.
     */
    public fun accept(data: ByteArray, length: Int = data.size): Frame? {
        // decodeFragment clamps an oversized length to the array, but the copy below uses it as is.
        if (length > data.size) return null
        val header = decodeFragment(data, length) ?: return null

        if (header.frameId == lastEndedFrameId) return null

        if (currentFrameId != NO_FRAME && header.frameId != currentFrameId) {
            // The previous frame never got its last fragment.
            if (!discarding) dropped++
            clearFrame()
        }

        val payloadSize = length - header.headerSize
        if (currentFrameId == NO_FRAME) {
            currentFrameId = header.frameId
            if (!startsWithJpeg(data, header.headerSize, payloadSize)) drop()
        } else if (!discarding && header.packetSeq != nextPacketSeq) {
            drop()
        }
        nextPacketSeq = (header.packetSeq + 1) and 0xFF

        if (!discarding) {
            if (size + payloadSize > MAX_FRAME_BYTES) {
                drop()
            } else {
                append(data, header.headerSize, payloadSize)
                fragments++
            }
        }

        if (!header.last) return null

        val frame = if (discarding) {
            null
        } else {
            if (header.count != fragments) countMismatches++
            completed++
            Frame(buffer.copyOf(size), header.accel, header.frameId, clock())
        }
        clearFrame()
        return frame
    }

    /**
     * Forgets the frame being collected, without counting it. Call it when the stream restarts, so the
     * new stream's first fragments are not joined to the old stream's. [stats] keeps its totals.
     */
    public fun reset() {
        clearFrame()
        lastEndedFrameId = NO_FRAME
    }

    private fun drop() {
        dropped++
        discarding = true
        size = 0
        fragments = 0
    }

    private fun clearFrame() {
        if (currentFrameId != NO_FRAME) lastEndedFrameId = currentFrameId
        currentFrameId = NO_FRAME
        discarding = false
        size = 0
        fragments = 0
    }

    private fun startsWithJpeg(data: ByteArray, offset: Int, payloadSize: Int): Boolean =
        payloadSize >= 2 && data[offset] == 0xFF.toByte() && data[offset + 1] == 0xD8.toByte()

    private fun append(data: ByteArray, offset: Int, count: Int) {
        if (size + count > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + count))
        data.copyInto(buffer, size, offset, offset + count)
        size += count
    }
}
