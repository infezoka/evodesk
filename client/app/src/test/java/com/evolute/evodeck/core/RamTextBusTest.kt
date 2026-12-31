package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RamTextBusTest {
    private val bus = RamTextBus("test-bus")

    @Test
    fun frameRoundTripAndOrdering() {
        val f = RamTextBus.Frame(2L, 5L, 1000L, "a\nb")
        assertEquals(f, bus.decode(bus.encode(f)))
        assertTrue(bus.isNewer(f, null))
        assertFalse(bus.isNewer(f, f))
        assertTrue(bus.isNewer(f.copy(seq = 6L), f))
        assertFalse(bus.isNewer(f.copy(at = 999L), f))
        assertNull(bus.decode("x"))
        assertNull(bus.decode("1\t2\t3"))
        val cleared = RamTextBus.Frame(2L, 7L, 1001L, "")
        assertEquals(cleared, bus.decode(bus.encode(cleared)))
        val otherEpoch = RamTextBus.Frame(3L, 1L, 1000L, "b")
        assertTrue(bus.isNewer(otherEpoch, f))
        assertFalse(bus.isNewer(otherEpoch.copy(epoch = 1L), f))
    }

    @Test
    fun backoffGrowsAndCaps() {
        assertEquals(300L, bus.nextBackoff(0L))
        assertEquals(600L, bus.nextBackoff(300L))
        assertEquals(1_200L, bus.nextBackoff(600L))
        assertEquals(2_000L, bus.nextBackoff(1_200L))
        assertEquals(2_000L, bus.nextBackoff(2_000L))
    }
}
