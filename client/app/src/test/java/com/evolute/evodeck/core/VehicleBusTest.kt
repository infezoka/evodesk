package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleBusTest {
    @Test
    fun frameRoundTrip() {
        val f = VehicleBus.Frame(7L, 42L, 123456L, "{\"ts\":1000,\"engineRpm\":900}")
        assertEquals(f, VehicleBus.decodeFrame(VehicleBus.encodeFrame(f)))
    }

    @Test
    fun multilineJsonDoesNotBreakFraming() {
        val f = VehicleBus.Frame(1L, 2L, 3L, "a\nb\rc")
        val encoded = VehicleBus.encodeFrame(f)
        assertFalse(encoded.contains('\n'))
        assertFalse(encoded.contains('\r'))
        assertEquals("a b c", VehicleBus.decodeFrame(encoded)?.json)
    }

    @Test
    fun malformedFramesAreIgnored() {
        assertNull(VehicleBus.decodeFrame(""))
        assertNull(VehicleBus.decodeFrame("1\t2"))
        assertNull(VehicleBus.decodeFrame("x\t2\t3\t{}"))
        assertNull(VehicleBus.decodeFrame("1\tx\t3\t{}"))
        assertNull(VehicleBus.decodeFrame("1\t2\t3\t"))
    }

    @Test
    fun newerUsesTimestampThenSeqWithinEpoch() {
        val a = VehicleBus.Frame(10L, 5L, 1000L, "a")
        assertTrue(VehicleBus.isNewer(a, null))
        assertFalse(VehicleBus.isNewer(a, a))
        assertFalse(VehicleBus.isNewer(a.copy(seq = 4L), a))
        assertTrue(VehicleBus.isNewer(a.copy(seq = 6L), a))
        assertFalse(VehicleBus.isNewer(a.copy(receivedAtMs = 999L), a))
        assertTrue(VehicleBus.isNewer(a.copy(receivedAtMs = 1001L), a))
        val newerEpoch = VehicleBus.Frame(11L, 1L, 1000L, "b")
        assertTrue(VehicleBus.isNewer(newerEpoch, a))
        assertFalse(VehicleBus.isNewer(VehicleBus.Frame(9L, 99L, 1000L, "c"), a))
    }
}
