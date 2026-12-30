package com.evolute.evodeck.core.fogbrake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FogBridgeRetryTest {

    @Test
    fun backoffGrowsAndCaps() {
        assertEquals(1_000L, FogBridgeRetry.delayMs(0))
        assertEquals(2_000L, FogBridgeRetry.delayMs(1))
        assertEquals(120_000L, FogBridgeRetry.delayMs(7))
        assertEquals(120_000L, FogBridgeRetry.delayMs(1_000))
        assertEquals(1_000L, FogBridgeRetry.delayMs(-5))
        for (i in 0 until 20) assertTrue(FogBridgeRetry.delayMs(i + 1) >= FogBridgeRetry.delayMs(i))
    }

    @Test
    fun binderFailOfServeNeedsSelinuxWindow() {
        // Строка с машины 20.12.2026 (Enforcing, serve из u:r:su:s0).
        assertTrue(FogBridgeRetry.needsWindow(
            "EVOCAR_FAIL DeadObjectException: Transaction failed on small parcel; remote process probably died"
        ))
        assertTrue(FogBridgeRetry.needsWindow("EVOCAR_FAILSAFE_FAIL DeadObjectException"))
        assertFalse(FogBridgeRetry.needsWindow("EVOCAR_FAIL usage"))
        assertFalse(FogBridgeRetry.needsWindow("EVOCAR_FAIL NumberFormatException: For input string"))
        assertFalse(FogBridgeRetry.needsWindow("EVOCAR_SET id=0x214002e1 area=0 value=1"))
        assertFalse(FogBridgeRetry.needsWindow("EVOCAR_READY"))
    }

    @Test
    fun logsFirstAndEveryTenthFailure() {
        assertTrue(FogBridgeRetry.shouldLog(0))
        assertFalse(FogBridgeRetry.shouldLog(1))
        assertFalse(FogBridgeRetry.shouldLog(9))
        assertTrue(FogBridgeRetry.shouldLog(10))
    }
}
