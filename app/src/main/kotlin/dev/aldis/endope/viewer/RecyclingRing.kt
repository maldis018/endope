package dev.aldis.endope.viewer

/**
 * A fixed set of [size] slots that are handed out for overwriting oldest first, so an item is never reused until
 * [size] - 1 other items were stored after it.
 *
 * [FrameDecoder] keeps its bitmaps here: the frame being drawn and the ones still queued behind it are always among
 * the newest [size] - 1, so the bitmap that [peek] returns is safe to decode into. Not thread-safe.
 */
internal class RecyclingRing<T : Any>(val size: Int) {
    private val items = arrayOfNulls<Any>(size)
    private var cursor = 0

    init {
        require(size >= 2) { "size must be at least 2, was $size" }
    }

    /** The item to overwrite next, or null while that slot has never been filled. */
    @Suppress("UNCHECKED_CAST")
    fun peek(): T? = items[cursor] as T?

    /** Stores [item] in the slot [peek] pointed at and moves on to the next slot. */
    fun put(item: T) {
        items[cursor] = item
        cursor = (cursor + 1) % size
    }
}
