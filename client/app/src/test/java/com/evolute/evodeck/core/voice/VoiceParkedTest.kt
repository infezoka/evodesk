package com.evolute.evodeck.core.voice

import com.evolute.evodeck.core.GearMapper
import com.evolute.evodeck.core.VehicleGateway
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Подтверждаемые голосовые команды (открыть окна/люк) — только по свежему «P, 0 км/ч». */
class VoiceParkedTest {

    private val now = 500_000L

    private fun parkedState(ts: Long = now - 100) = VehicleGateway.State(
        speedKmh = 0,
        gearSelector = 15, // P
        reverse = 0,
        ts = ts
    )

    @Test
    fun `fresh parked snapshot allows confirm commands`() {
        assertTrue(VoiceCommandRegistry.parked(parkedState(), now))
        assertTrue(VoiceCommandRegistry.parked(parkedState(ts = now - VoiceCommandRegistry.PARKED_FRESH_MS), now))
    }

    @Test
    fun `stale snapshot is not parked`() {
        assertFalse(
            VoiceCommandRegistry.parked(
                parkedState(ts = now - VoiceCommandRegistry.PARKED_FRESH_MS - 1), now
            )
        )
    }

    @Test
    fun `zero timestamp is not parked`() {
        assertFalse(VoiceCommandRegistry.parked(parkedState(ts = 0L), now))
    }

    @Test
    fun `moving or non-P gear is not parked`() {
        assertFalse(VoiceCommandRegistry.parked(parkedState().copy(speedKmh = 5), now))
        assertFalse(VoiceCommandRegistry.parked(parkedState().copy(gearSelector = 14), now)) // D
        assertFalse(VoiceCommandRegistry.parked(parkedState().copy(gearSelector = null), now))
        assertTrue(GearMapper.map(15, 0) == GearMapper.Gear.P)
    }
}
