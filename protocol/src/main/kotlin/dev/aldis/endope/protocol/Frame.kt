package dev.aldis.endope.protocol

/**
 * One complete JPEG picture from the scope.
 *
 * [jpeg] is exactly the bytes the camera sent for the frame, which includes the 5-byte trailer after
 * the JPEG's own end marker (decoders ignore it). [accel] is the accelerometer sample from the frame's
 * last fragment, or null when the camera did not mark it valid. [frameId] is the camera's 8-bit frame
 * counter, so it wraps. [receivedAtNanos] is the assembler clock reading when the last fragment arrived.
 */
public class Frame(
    public val jpeg: ByteArray,
    public val accel: Accel?,
    public val frameId: Int,
    public val receivedAtNanos: Long,
)

/**
 * Counters kept by a [FrameAssembler].
 *
 * [dropped] counts frames the assembler gave up on after seeing at least one fragment, once each. A
 * frame still being collected when the stream stops is not counted. [countMismatches] counts completed
 * frames whose last fragment's byte 4 did not equal the number of fragments received; those frames are
 * still emitted.
 */
public data class AssemblerStats(val completed: Long, val dropped: Long, val countMismatches: Long)
