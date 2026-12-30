package com.evolute.evodeck.core.fogbrake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FogBridgeParserTest {

    @Test
    fun parsesOwnFogSetOnly() {
        assertEquals(FogBridgeEvent.FogSet(true), FogBridgeParser.parse("EVOCAR_SET id=0x214002e1 area=0 value=1"))
        assertEquals(FogBridgeEvent.FogSet(false), FogBridgeParser.parse("EVOCAR_SET id=0x214002E1 area=0 value=2"))
        assertEquals(
            FogBridgeEvent.OtherSet,
            FogBridgeParser.parse("EVOCAR_SET id=0x2140035c area=0 value=1")
        )
    }

    @Test
    fun distinguishesFailsafeFromFailure() {
        assertEquals(FogBridgeEvent.Failsafe, FogBridgeParser.parse("EVOCAR_FAILSAFE"))
        assertEquals(FogBridgeEvent.Failsafe, FogBridgeParser.parse("EVOCAR_FAILSAFE pid=1"))
        assertEquals(FogBridgeEvent.FailsafeFail, FogBridgeParser.parse("EVOCAR_FAILSAFE_FAIL boom"))
        assertEquals(FogBridgeEvent.Fail, FogBridgeParser.parse("EVOCAR_FAIL usage"))
    }

    @Test
    fun ownLampAfterRestartRejectsClockRollback() {
        assertTrue(FogBridgeParser.ownLampAfterRestart(true, 1_000, 31_000))
        assertFalse(FogBridgeParser.ownLampAfterRestart(true, 100_000, 50_000)) // часы ушли назад
        assertFalse(FogBridgeParser.ownLampAfterRestart(true, 1_000, 61_000))
        assertFalse(FogBridgeParser.ownLampAfterRestart(false, 1_000, 2_000))
    }
}
