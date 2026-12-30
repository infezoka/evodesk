package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClimateCalibrationTest {

    @Test
    fun offsetIsAppliedAndClamped() {
        assertEquals(27.0, ClimateCalibration(2.0).apply(25.0)!!, 1e-9)
        assertEquals(23.0, ClimateCalibration(-2.0).apply(25.0)!!, 1e-9)
        assertNull(ClimateCalibration(2.0).apply(null))
        assertEquals(85.0, ClimateCalibration(10.0).apply(80.0)!!, 1e-9)
        assertEquals(-40.0, ClimateCalibration(-10.0).apply(-35.0)!!, 1e-9)
    }

    @Test
    fun validatedSnapsAndClamps() {
        assertEquals(2.5, ClimateCalibration(2.26).validated().offsetC, 1e-9)
        assertEquals(2.0, ClimateCalibration(2.24).validated().offsetC, 1e-9)
        assertEquals(10.0, ClimateCalibration(99.0).validated().offsetC, 1e-9)
        assertEquals(-10.0, ClimateCalibration(-99.0).validated().offsetC, 1e-9)
    }

    @Test
    fun decodeHandlesMissingAndGarbage() {
        assertEquals(0.0, ClimateCalibration.decode(null).offsetC, 1e-9)
        assertEquals(0.0, ClimateCalibration.decode("offset=abc").offsetC, 1e-9)
        assertEquals(3.0, ClimateCalibration.decode("offset=3.0").offsetC, 1e-9)
        assertEquals(3.0, ClimateCalibration.decode("offset=3.0;x=1").offsetC, 1e-9)
    }

    @Test
    fun hysteresisIgnoresSmallChanges() {
        val h = TempHysteresis(0.2)
        assertEquals(25.0, h.update(25.0))
        assertEquals(25.0, h.update(25.1))
        assertEquals(25.0, h.update(24.9))
        assertEquals(25.3, h.update(25.3))
        assertNull(h.update(null))
        assertEquals(22.0, h.update(22.0))
    }
}
