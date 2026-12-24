package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `com.seres.hvac/VoiceControlService` на любую команду, кроме `reset_hvac`, отвечает `success` и ничего не делает. */
class HvacServiceClientTest {

    @Test
    fun stubServiceIsNotCandidate() {
        assertEquals(listOf("com.seres.publicadapter" to "com.seres.adapter.PublicAdapterService2"), HvacServiceClient.CANDIDATES)
        assertTrue(HvacServiceClient.CANDIDATES.none { it.first == "com.seres.hvac" || "VoiceControl" in it.second })
    }

    /** Ответ заглушки: set — `success`, get — пустая строка. */
    @Test
    fun successWordAloneIsNotSuccess() {
        for (back in listOf("", " ", null)) {
            val r = HvacServiceClient.verdict("23.0", "success", back)
            assertFalse(r.ok)
            assertTrue(r.note, r.note.startsWith("не подтверждено"))
        }
        assertFalse("прежнее значение", HvacServiceClient.verdict("23.0", "success", "21.5").ok)
    }

    @Test
    fun readbackDecides() {
        assertTrue(HvacServiceClient.verdict("23.00000", "success", "23.0").ok)
        assertTrue(HvacServiceClient.verdict("1", null, "1").ok)
        val err = HvacServiceClient.verdict("1", "SeresError:not_writeable", "1")
        assertFalse(err.ok)
        assertEquals("SeresError:not_writeable", err.note)
    }
}
