package com.evolute.evodeck.core.voice

import org.junit.Assert.assertEquals
import org.junit.Test

/** Шторка люка: команды ключа адаптера (значения проверены на машине) — 1 открыть, 2 закрыть ("0" шторку не двигал). */
class VoiceSunshadeTest {

    @Test
    fun `sunshade commands use reference values`() {
        assertEquals(
            listOf("ID_VCH_ROOF_SUNSHADER_OPEN" to "2"),
            VoiceCommandRegistry.byId("car.sunshade.close")!!.writes
        )
        assertEquals(
            listOf("ID_VCH_ROOF_SUNSHADER_OPEN" to "1"),
            VoiceCommandRegistry.byId("car.sunshade.open")!!.writes
        )
    }
}
