package dev.aldis.endope.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class RecyclingRingTest {
    @Test
    fun `an empty slot is offered until it has been filled once`() {
        val ring = RecyclingRing<Int>(size = 3)
        repeat(3) {
            assertNull(ring.peek())
            ring.put(it)
        }
        assertEquals(0, ring.peek())
    }

    @Test
    fun `the item offered for overwriting is the oldest and never one of the newest size minus one`() {
        val ring = RecyclingRing<Int>(size = 4)
        val stored = mutableListOf<Int>()
        repeat(12) { n ->
            val offered = ring.peek()
            if (n >= 4) {
                assertEquals(n - 4, offered, "frame $n should overwrite the oldest bitmap")
                assertFalse(offered in stored.takeLast(3), "frame $n would overwrite a bitmap still on screen")
            }
            ring.put(n)
            stored += n
        }
    }

    @Test
    fun `a ring of one slot is refused because it would overwrite the picture on screen`() {
        assertFailsWith<IllegalArgumentException> { RecyclingRing<Int>(size = 1) }
    }
}
