package dev.aldis.endope.viewer

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Stands in for a Bitmap: identity is what matters. */
private class Pic(val id: Int)

private val JPEG = byteArrayOf(1, 2, 3)

class RecyclingDecoderTest {
    private val failures = mutableListOf<Throwable?>()
    private val offered = mutableListOf<Pic?>()
    private var next = 0
    private var behavior: (ByteArray, Pic?) -> Pic? = { _, _ -> Pic(next++) }

    private val decoder = RecyclingDecoder<Pic>(
        poolSize = 4,
        decodeBytes = { jpeg, reusable ->
            offered += reusable
            behavior(jpeg, reusable)
        },
        onFailure = { failures += it },
    )

    @Test
    fun `the pictures offered for reuse are recycled oldest first and never one of the newest three`() {
        val results = (0 until 12).map { decoder.decode(JPEG)!! }
        results.forEachIndexed { n, _ ->
            val reuse = offered[n]
            if (n < 4) {
                assertNull(reuse, "frame $n has nothing to reuse yet")
            } else {
                assertSame(results[n - 4], reuse, "frame $n should reuse the oldest picture")
                results.subList(n - 3, n).forEach { assertFalse(it === reuse, "frame $n overwrote a recent picture") }
            }
        }
    }

    @Test
    fun `a picture that does not fit the reusable one is decoded into a fresh one and stays in the pool`() {
        val first = (0 until 4).map { decoder.decode(JPEG)!! }
        behavior = { _, reusable -> if (reusable != null) throw IllegalArgumentException("too small") else Pic(100) }
        val fresh = decoder.decode(JPEG)
        assertEquals(100, fresh!!.id)
        assertTrue(failures.isEmpty())
        // The fresh picture replaced the oldest slot: it is offered for reuse after three more frames.
        behavior = { _, reusable -> reusable ?: Pic(next++) }
        repeat(3) { decoder.decode(JPEG) }
        assertSame(fresh, decoder.decode(JPEG))
        assertFalse(first.any { it === fresh })
    }

    @Test
    fun `bytes that do not decode are skipped and counted once without a second attempt`() {
        decoder.decode(JPEG)
        val attemptsBefore = offered.size
        behavior = { _, _ -> null }
        assertNull(decoder.decode(JPEG))
        assertEquals(1, offered.size - attemptsBefore, "a null result must not be decoded again")
        assertEquals(listOf<Throwable?>(null), failures)
    }

    @Test
    fun `a failed frame leaves the pool as it was`() {
        val pool = (0 until 4).map { decoder.decode(JPEG)!! }
        behavior = { _, _ -> null }
        decoder.decode(JPEG)
        behavior = { _, reusable -> reusable }
        assertSame(pool[0], decoder.decode(JPEG), "the slot offered before the failure is offered again")
    }

    @Test
    fun `an exception from the decoder skips the frame instead of escaping`() {
        val boom = IllegalStateException("boom")
        behavior = { _, _ -> throw boom }
        assertNull(decoder.decode(JPEG))
        assertContentEquals(listOf<Throwable?>(boom), failures)
    }

    @Test
    fun `a picture that does not fit with nothing to reuse counts as a failure`() {
        val tooBig = IllegalArgumentException("too big")
        behavior = { _, _ -> throw tooBig }
        assertNull(decoder.decode(JPEG))
        assertContentEquals(listOf<Throwable?>(tooBig), failures)
        assertEquals(1, offered.size, "there is no fresh attempt when the first one already used a fresh picture")
    }

    @Test
    fun `a failed fresh attempt after a misfit is counted`() {
        (0 until 4).forEach { decoder.decode(JPEG) }
        val boom = IllegalStateException("boom")
        behavior = { _, reusable -> if (reusable != null) throw IllegalArgumentException("misfit") else throw boom }
        assertNull(decoder.decode(JPEG))
        assertContentEquals(listOf<Throwable?>(boom), failures)
    }
}
