package com.evolute.evodeck.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `pkill` legacy-watchhz не должен задевать отдельный поток FogBrake с другим периодом. */
class VehicleWatchhzReapTest {

    private val pattern: String
        get() {
            val cmd = VehicleGateway.watchhzReapCommand()
            val m = Regex("pkill -f '([^']+)'").find(cmd)
            assertNotNull("в команде нет шаблона pkill: $cmd", m)
            return m!!.groupValues[1]
        }

    @Test
    fun evoDeckLegacyIsMatched() {
        val cmd = VehicleGateway.legacyWatchhzCommand("0x214028c2 0x21600101")
        assertTrue(pattern, Regex(pattern).containsMatchIn(cmd))
    }

    @Test
    fun fogBrakeIsNotMatched() {
        val cmd = "CLASSPATH=/data/local/tmp/fogbrake.dex app_process /system/bin EvoCar watchhz 86400 200 0x214028c2 0x21600101 0x21600123"
        assertFalse(pattern, Regex(pattern).containsMatchIn(cmd))
    }
}
