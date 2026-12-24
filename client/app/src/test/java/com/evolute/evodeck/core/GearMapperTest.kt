package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GearMapperTest {

    @Test
    fun selectorCandidateTable() {
        assertEquals("P", GearMapper.label(15, 0))
        assertEquals("R", GearMapper.label(13, 1))
        assertEquals("N", GearMapper.label(0, 0))
        assertEquals("D", GearMapper.label(14, 0))
        // Признак R может не прийти — буква всё равно по селектору.
        assertEquals("R", GearMapper.label(13, null))
        assertEquals("D", GearMapper.label(14, null))
    }

    @Test
    fun reverseFlagHasPriority() {
        assertEquals(GearMapper.Gear.R, GearMapper.map(14, 1))
        assertEquals(GearMapper.Gear.R, GearMapper.map(15, 1))
        assertEquals(GearMapper.Gear.R, GearMapper.map(null, 1))
        assertEquals("R", GearMapper.label(99, 1))
        // 0 и прочие значения признака не переопределяют селектор.
        assertEquals(GearMapper.Gear.D, GearMapper.map(14, 0))
        assertEquals(GearMapper.Gear.D, GearMapper.map(14, 2))
    }

    @Test
    fun unknownCodeShownRawWithQuestionMark() {
        assertEquals("7?", GearMapper.label(7, 0))
        assertEquals("1?", GearMapper.label(1, null)) // код 0x21400434 «P» сюда не переносится
        assertEquals("3?", GearMapper.label(3, null))
        assertNull(GearMapper.map(7, 0))
        assertFalse(GearMapper.known(7, 0))
    }

    @Test
    fun noDataIsDash() {
        assertEquals("—", GearMapper.label(null, null))
        assertEquals("—", GearMapper.label(null, 0))
        assertFalse(GearMapper.known(null, null))
        assertTrue(GearMapper.known(15, null))
    }

    @Test
    fun verifiedOnCar() {
        assertTrue(GearMapper.VERIFIED)
    }

    @Test
    fun gatewayParsesGearCandidates() {
        val s = VehicleGateway.parseLine(
            "EVOCAR_T t=1 0x21400434=3 0x21400149=13 0x21400448=1 0x214028c2=2"
        )
        assertEquals(3, s.gear) // старый ключ для сценариев не меняется
        assertEquals(13, s.gearSelector)
        assertEquals(1, s.reverse)
        assertEquals("R", GearMapper.label(s.gearSelector, s.reverse))
        val none = VehicleGateway.parseLine("EVOCAR_T t=1 0x214028c2=0")
        assertNull(none.gearSelector)
        assertNull(none.reverse)
        assertEquals("—", GearMapper.label(none.gearSelector, none.reverse))
    }
}
