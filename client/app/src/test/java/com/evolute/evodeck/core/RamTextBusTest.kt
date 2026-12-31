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
    }
}
