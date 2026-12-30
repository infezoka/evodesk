package com.evolute.evodeck.core.seat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Подогрев и вентиляция сиденья не работают одновременно (жалоба 2026-12-19). */
class SeatLevelsExclusiveTest {

    @Test
    fun ventOnTurnsHeatOff() {
        val p = SeatLevels.ventPlan(2, heat = 3, heatKnown = true, vent = 0, ventKnown = true)
        assertEquals(0, p.heat)
        assertEquals(2, p.vent)
    }

    @Test
    fun heatOnTurnsVentOff() {
        val p = SeatLevels.heatPlan(1, heat = 0, heatKnown = true, vent = 2, ventKnown = true)
        assertEquals(1, p.heat)
        assertEquals(0, p.vent)
    }

    @Test
    fun unknownOtherChannelIsZeroedToo() {
        val p = SeatLevels.heatPlan(2, heat = 0, heatKnown = false, vent = 0, ventKnown = false)
        assertEquals(2, p.heat)
        assertEquals("уровень вентиляции неизвестен — гасим наверняка", 0, p.vent)
    }

    @Test
    fun zeroDoesNotTouchOtherChannel() {
        val p = SeatLevels.ventPlan(0, heat = 2, heatKnown = true, vent = 1, ventKnown = true)
        assertNull(p.heat)
        assertEquals(0, p.vent)
    }

    @Test
    fun alreadyOffOtherChannelIsNotResent() {
        val p = SeatLevels.heatPlan(3, heat = 1, heatKnown = true, vent = 0, ventKnown = true)
        assertEquals(3, p.heat)
        assertNull(p.vent)
        assertTrue(SeatLevels.heatPlan(1, 1, true, 0, true).isEmpty)
    }

    @Test
    fun presetsNeverSetBoth() {
        assertEquals(2 to 0, SeatLevels.exclusive(2, 2))
        assertEquals(0 to 3, SeatLevels.exclusive(0, 3))
        assertEquals(0 to 0, SeatLevels.exclusive(0, 0))
        assertEquals(3 to 0, SeatLevels.exclusive(9, 1))
    }
}
