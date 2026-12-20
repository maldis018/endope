package dev.aldis.endope.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import dev.aldis.endope.protocol.Frame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Bitmaps kept for reuse: the one on screen, the ones still queued for drawing, and the one being decoded into. */
private const val POOL_SIZE = 4

private const val TAG = "FrameDecoder"

/**
 * Decodes JPEG frames off the main thread with BitmapFactory, reusing bitmaps via inBitmap (all frames are 480x480),
 * so there is no per-frame allocation churn at 17 fps.
 *
 * The bitmaps are recycled oldest first (see [RecyclingDecoder]): a decode never writes into the bitmap returned by
 * the previous few calls, which the UI may still be drawing. A frame that does not decode is skipped and counted in
 * [failures], and the first failure is logged; decoding never throws. Calls are serialized, so callers may share one
 * decoder.
 */
class FrameDecoder {
    private val lock = Mutex()
    private val _failures = MutableStateFlow(0L)
    private val decoder = RecyclingDecoder<Bitmap>(POOL_SIZE, ::decodeBitmap, ::onFailure)

    /** How many frames did not decode and were skipped. */
    val failures: StateFlow<Long> = _failures.asStateFlow()

    /** The decoded frame, or null when [frame] is not a decodable JPEG. */
    suspend fun decode(frame: Frame): Bitmap? = withContext(Dispatchers.Default) {
        lock.withLock { decoder.decode(frame.jpeg) }
    }

    private fun onFailure(cause: Throwable?) {
        if (_failures.getAndUpdate { it + 1 } == 0L) {
            Log.w(TAG, "A frame did not decode; later ones are only counted", cause)
        }
    }
}

private fun decodeBitmap(jpeg: ByteArray, reusable: Bitmap?): Bitmap? {
    val options = BitmapFactory.Options().apply {
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inBitmap = reusable
    }
    return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
}
