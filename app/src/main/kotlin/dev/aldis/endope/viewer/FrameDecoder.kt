package dev.aldis.endope.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.aldis.endope.protocol.Frame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Bitmaps kept for reuse: the one on screen, the ones still queued for drawing, and the one being decoded into. */
private const val POOL_SIZE = 4

/**
 * Decodes JPEG frames off the main thread with BitmapFactory, reusing bitmaps via inBitmap (all frames are 480x480),
 * so there is no per-frame allocation churn at 17 fps.
 *
 * The bitmaps are recycled oldest first from a small ring (see [RecyclingRing]): a decode never writes into the bitmap
 * returned by the previous few calls, which the UI may still be drawing. A frame that does not decode is skipped and
 * counted in [failures]; decoding never throws. Calls are serialized, so callers may share one decoder.
 */
class FrameDecoder {
    private val ring = RecyclingRing<Bitmap>(POOL_SIZE)
    private val lock = Mutex()
    private val _failures = MutableStateFlow(0L)

    /** How many frames did not decode and were skipped. */
    val failures: StateFlow<Long> = _failures.asStateFlow()

    /** The decoded frame, or null when [frame] is not a decodable JPEG. */
    suspend fun decode(frame: Frame): Bitmap? = withContext(Dispatchers.Default) {
        lock.withLock {
            val bitmap = decodeInto(ring.peek(), frame.jpeg)
            if (bitmap == null) {
                _failures.update { it + 1 }
            } else {
                ring.put(bitmap)
            }
            bitmap
        }
    }

    /** Decodes into [reusable] when there is one and it fits, otherwise into a fresh mutable bitmap. */
    private fun decodeInto(reusable: Bitmap?, jpeg: ByteArray): Bitmap? {
        if (reusable != null) {
            val decoded = try {
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options(reusable))
            } catch (_: IllegalArgumentException) {
                // The frame no longer fits the pooled bitmap, so decode it into a new one below.
                null
            }
            if (decoded != null) return decoded
        }
        return try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options(null))
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun options(reusable: Bitmap?) = BitmapFactory.Options().apply {
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inBitmap = reusable
    }
}
