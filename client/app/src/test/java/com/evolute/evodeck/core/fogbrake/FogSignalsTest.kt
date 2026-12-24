package com.evolute.evodeck.core.fogbrake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FogSignalsTest {

    @Test
    fun pedalValidZeroMeansValid() {
        assertEquals(true, FogSignals.pedalValid(0.0))
        assertEquals(false, FogSignals.pedalValid(1.0))
        assertNull(FogSignals.pedalValid(null))
    }

    @Test
    fun onAnyNonZero() {
        assertEquals(true, FogSignals.on(1.0))
        assertEquals(true, FogSignals.on(17.0))
        assertEquals(false, FogSignals.on(0.0))
        assertNull(FogSignals.on(null))
    }
}
