package dev.aldis.endope.viewer

/**
 * The reuse logic of [FrameDecoder], independent of Android: decodes into an item recycled from a [RecyclingRing] of
 * [poolSize] items, so the newest [poolSize] - 1 results are never overwritten.
 *
 * [decodeBytes] decodes [ByteArray] into [reusable] when it is not null and returns the decoded item (the same one or
 * a new one), or null when the bytes are not decodable. It throws [IllegalArgumentException] when [reusable] cannot
 * hold the picture. A failure is reported once to [onFailure] (with the exception, if there was one) and the frame
 * is skipped; nothing thrown by [decodeBytes] escapes. Not thread-safe.
 */
internal class RecyclingDecoder<B : Any>(
    poolSize: Int,
    private val decodeBytes: (jpeg: ByteArray, reusable: B?) -> B?,
    private val onFailure: (Throwable?) -> Unit,
) {
    private val ring = RecyclingRing<B>(poolSize)

    fun decode(jpeg: ByteArray): B? {
        val reusable = ring.peek()
        val decoded = try {
            decodeBytes(jpeg, reusable)
        } catch (e: IllegalArgumentException) {
            // The reusable item does not fit this frame, so decode into a new one. Without one it is a real failure.
            if (reusable == null) return fail(e)
            try {
                decodeBytes(jpeg, null)
            } catch (e: RuntimeException) {
                return fail(e)
            }
        } catch (e: RuntimeException) {
            return fail(e)
        }
        if (decoded == null) return fail(null)
        ring.put(decoded)
        return decoded
    }

    private fun fail(cause: Throwable?): B? {
        onFailure(cause)
        return null
    }
}
