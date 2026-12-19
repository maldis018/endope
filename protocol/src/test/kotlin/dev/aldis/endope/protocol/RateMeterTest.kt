package dev.aldis.endope.protocol

import kotlin.test.Test
import kotlin.test.assertEquals

class RateMeterTest {
    @Test
    fun `counts only the events inside the window`() {
        val meter = RateMeter(windowNanos = 2_000_000_000L)
        listOf(0L, 500_000_000L, 1_000_000_000L, 1_500_000_000L).forEach(meter::record)
        assertEquals(2.0, meter.perSecond(1_500_000_000L))
        assertEquals(1.0, meter.perSecond(2_600_000_000L))
        assertEquals(0.0, meter.perSecond(10_000_000_000L))
    }
}
