package com.evolute.evodeck.core.wheel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WheelAgentRetryTest {

    @Test
    fun threeFastRetriesThenKeeperPace() {
        assertEquals(listOf(3_000L, 5_000L, 10_000L), (1..3).map { WheelAgentSync.retryDelayMs(it) })
        assertNull(WheelAgentSync.retryDelayMs(4))
        assertNull(WheelAgentSync.retryDelayMs(0))
    }

    @Test
    fun shellNoiseDoesNotHideResult() {
        val noise = "apply/evo-keys-apply.sh[48]: /proc/13081/cmdline: No such file or directory"
        assertEquals("APPLY_OK evo-keys on pid=7", WheelAgentSync.resultLine("APPLY_OK evo-keys on pid=7\n$noise\n"))
        assertEquals(noise, WheelAgentSync.resultLine("$noise\n"))
        assertEquals("нет ответа скрипта", WheelAgentSync.resultLine(" \n"))
    }

    @Test
    fun runningScriptIsSeen() {
        val v = WheelAgentSync.AGENT_VERSION
        assertTrue(WheelAgentSync.parseResident("m= p= h= w=$v a=2").applying)
        assertFalse(WheelAgentSync.parseResident("m=13081 p= h=$v w=$v a=0").applying)
        // Протухший маркер — не живой агент.
        assertFalse(WheelAgentSync.parseResident("m=13081 p= h=$v w=$v a=0").current)
        assertTrue(WheelAgentSync.parseResident("m=77 p=77 h=$v w=$v a=0").current)
        assertFalse("старый ответ без поля", WheelAgentSync.parseResident("m=77 p=77 h=$v w=$v").applying)
    }

    @Test
    fun callerTagSurvivesScriptFilter() {
        assertEquals("guard-ensure", WheelAgentSync.callerTag("ensure"))
        assertEquals("guard-service", WheelAgentSync.callerTag("старт сервиса"))
    }
}
