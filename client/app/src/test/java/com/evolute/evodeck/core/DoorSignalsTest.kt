package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoorSignalsTest {

    private val closedLine = "EVOCAR_T t=1 0x214028c2=0 0x21400443=0 0x21400442=0 0x21400441=0 " +
        "0x21400444=0 0x21400445=0 0x2140044b=0 0x2140045a=1"

    @Test
    fun allClosedFromRealValues() {
        // Значения сняты с машины 06.12 11:29 (все двери закрыты, не заперто).
        val s = VehicleGateway.parseLine(closedLine).doors
        assertEquals(DoorState(false, false, false, false, false, false, false), s)
        assertTrue(s.hasData)
        assertTrue(s.allClosed)
        assertFalse(s.anyOpen)
    }

    @Test
    fun openValuesMapToParts() {
        val s = VehicleGateway.parseLine(
            "EVOCAR_T t=1 0x21400443=1 0x21400442=0 0x21400441=1 0x21400444=0 0x21400445=1 0x2140044b=0 0x2140045a=2"
        ).doors
        assertEquals(true, s.fl)
        assertEquals(false, s.fr)
        assertEquals(true, s.rl)
        assertEquals(true, s.trunk)
        assertEquals(true, s.locked)
        assertEquals(2, s.openDoors)
        assertTrue(s.anyOpen)
        assertFalse(s.allClosed)
    }

    @Test
    fun unknownStaysNullNeverClosed() {
        // Нет ключа, 65535, 2 у двери, ERR — всё «неизвестно».
        val s = VehicleGateway.parseLine("EVOCAR_T t=1 0x21400443=65535 0x21400442=2 0x21400441=ERR").doors
        assertNull(s.fl)
        assertNull(s.fr)
        assertNull(s.rl)
        assertNull(s.rr)
        assertNull(s.trunk)
        assertNull(s.locked)
        assertFalse(s.hasData)
        assertFalse(s.allClosed)
        assertEquals(DoorState.UNKNOWN, VehicleGateway.parseLine("EVOCAR_T t=1 0x214028c2=10").doors)
    }

    @Test
    fun partialDataIsNotAllClosed() {
        val s = DoorSignals.read(mapOf("0x21400443" to 0.0, "0x21400442" to 0.0))
        assertTrue(s.hasData)
        assertFalse(s.anyOpen)
        assertFalse(s.allClosed)
    }

    @Test
    fun lockDecoding() {
        assertEquals(true, DoorSignals.locked(2.0))
        assertEquals(false, DoorSignals.locked(1.0))
        assertNull(DoorSignals.locked(0.0))
        assertNull(DoorSignals.locked(null))
        assertEquals(true, DoorSignals.open(1.0))
        assertEquals(false, DoorSignals.open(0.0))
        assertNull(DoorSignals.open(3.0))
    }

    @Test
    fun remappedSelectionSwapsSides() {
        // Если лево/право перепутаны, выбор меняется без перезапуска EvoCar.
        val swapped = DoorSignals.DEFAULT_MAP.copy(fl = "0x21400442", fr = "0x21400443")
        val s = VehicleGateway.parseLine("EVOCAR_T t=1 0x21400443=1 0x21400442=0")
        assertEquals(true, s.doors.fl)
        val re = VehicleGateway.withSignals(s, EngineSignals.SignalMap(), swapped)
        assertEquals(false, re.doors.fl)
        assertEquals(true, re.doors.fr)
        assertEquals(swapped, re.doorMap)
        // OFF — часть не читается.
        val off = VehicleGateway.withSignals(s, EngineSignals.SignalMap(), swapped.copy(fl = DoorSignals.OFF))
        assertNull(off.doors.fl)
    }

    @Test
    fun withSignalsKeepsDoorMapByDefault() {
        val swapped = DoorSignals.DEFAULT_MAP.copy(rl = "0x21400444", rr = "0x21400441")
        val s = VehicleGateway.parseLine("EVOCAR_T t=1 0x21400441=1 0x21400444=0", doors = swapped)
        assertEquals(false, s.doors.rl)
        assertEquals(true, s.doors.rr)
        // Смена набора запаса не сбрасывает выбор дверей.
        val re = VehicleGateway.withSignals(s, EngineSignals.SignalMap(rangeSet = RangeSignals.SetId.C))
        assertEquals(swapped, re.doorMap)
        assertEquals(true, re.doors.rr)
    }

    @Test
    fun sanitizeAcceptsOnlyOwnCandidates() {
        assertEquals("0x21400445", DoorSignals.sanitize(DoorSignals.Part.TRUNK, "0x21400443"))
        assertEquals("0x21400441", DoorSignals.sanitize(DoorSignals.Part.FL, "0X21400441"))
        assertEquals(DoorSignals.OFF, DoorSignals.sanitize(DoorSignals.Part.FRUNK, ""))
        assertEquals("0x2140045a", DoorSignals.sanitize(DoorSignals.Part.LOCK, null))
        assertEquals("0x21400443", DoorSignals.sanitize(DoorSignals.Part.FL, "0x21400143"))
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val m = DoorSignals.DEFAULT_MAP.copy(fl = "0x21400442", fr = "0x21400443", frunk = DoorSignals.OFF)
        assertEquals(m, DoorSignals.decode(DoorSignals.encode(m)))
        assertEquals(DoorSignals.DEFAULT_MAP, DoorSignals.decode(null))
        assertEquals(DoorSignals.DEFAULT_MAP, DoorSignals.decode("garbage;fl=0x1"))
    }

    @Test
    fun keysRoundTripAndOmitUnknown() {
        val s = DoorState(fl = true, fr = false, rl = null, rr = false, trunk = true, frunk = null, locked = false)
        val k = DoorSignals.toKeys(s)
        assertFalse(k.containsKey("rl"))
        assertFalse(k.containsKey("frunk"))
        assertEquals(1, k["fl"])
        assertEquals(0, k["locked"])
        assertEquals(s, DoorSignals.fromKeys(k))
        assertEquals(DoorState.UNKNOWN, DoorSignals.fromKeys(emptyMap()))
    }

    @Test
    fun allCandidateIdsAreWatched() {
        for (id in listOf("0x21400441", "0x21400442", "0x21400443", "0x21400444", "0x21400445",
            "0x2140044b", "0x2140045a", "0x21402868", "0x214028ba", "0x214028bb", "0x2140042f")) {
            assertTrue(id, id in DoorSignals.ALL_IDS)
        }
        assertEquals(DoorSignals.ALL_IDS.size, DoorSignals.ALL_IDS.toSet().size)
    }

    @Test
    fun controlIsUnavailable() {
        assertFalse(DoorControl.AVAILABLE)
        assertTrue(DoorControl.STATUS.contains("недоступно"))
    }
}
