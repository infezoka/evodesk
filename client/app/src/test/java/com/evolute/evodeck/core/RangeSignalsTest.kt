package com.evolute.evodeck.core

import com.evolute.evodeck.core.trip.TripCsv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeSignalsTest {

    /** dump1 из docs/RANGE-SIGNALS.md: все три набора и топливо 87.5. */
    private val dump1 = "EVOCAR_T t=1 " +
        "0x2140281e=898 0x2140281f=19 0x21402820=879 " +
        "0x21402821=932 0x21402822=20 0x21402823=912 " +
        "0x214028be=1080 0x214028bf=21 0x214028c0=1059 " +
        "0x214028c3=87"

    @Test
    fun kmValidation() {
        assertEquals(0, RangeSignals.km(0.0))           // 0 км EV — валидно
        assertEquals(932, RangeSignals.km(932.0))
        assertNull(RangeSignals.km(null))
        assertNull(RangeSignals.km(Double.NaN))
        assertNull(RangeSignals.km(-1.0))
        assertNull(RangeSignals.km(65535.0))
        assertNull(RangeSignals.km(2501.0))
    }

    @Test
    fun fuelValidationAndFormat() {
        assertEquals(87.5, RangeSignals.fuelPct(87.5)!!, 1e-9)
        assertNull(RangeSignals.fuelPct(-1.0))
        assertNull(RangeSignals.fuelPct(101.0))
        assertNull(RangeSignals.fuelPct(65535.0))
        assertEquals("87%", RangeSignals.formatFuel(87.5)) // вниз, не завышаем
        assertEquals("0%", RangeSignals.formatFuel(0.0))
        assertEquals("—", RangeSignals.formatFuel(null))
        assertEquals(0.875f, RangeSignals.fuelFraction(87.5)!!, 1e-6f)
        assertNull(RangeSignals.fuelFraction(null))
    }

    @Test
    fun rangeFormatting() {
        val r = RangeSignals.Range(932, 20, 912)
        assertEquals("932 км", RangeSignals.formatTotal(r))
        assertEquals("EV 20 · топливо 912", RangeSignals.formatParts(r))
        assertEquals(0, RangeSignals.mismatch(r))
    }

    @Test
    fun zeroEvIsShownAsZero() {
        val r = RangeSignals.Range(912, 0, 912)
        assertEquals("912 км", RangeSignals.formatTotal(r))
        assertEquals("EV 0 · топливо 912", RangeSignals.formatParts(r))
        val s = VehicleGateway.parseLine("EVOCAR_T t=1 0x21402821=912 0x21402822=0 0x21402823=912")
        assertEquals(0, s.rangeEv)
        assertEquals("EV 0 · топливо 912", RangeSignals.formatParts(s.range))
    }

    @Test
    fun noDataIsDash() {
        val empty = RangeSignals.Range(null, null, null)
        assertTrue(empty.isEmpty)
        assertEquals("—", RangeSignals.formatTotal(empty))
        assertEquals("—", RangeSignals.formatParts(empty))
        assertNull(RangeSignals.mismatch(empty))
        // Часть есть, итога нет: сумма с «≈»; одна часть — «—».
        assertEquals("≈932 км", RangeSignals.formatTotal(RangeSignals.Range(null, 20, 912)))
        assertEquals("—", RangeSignals.formatTotal(RangeSignals.Range(null, 20, null)))
        assertEquals("EV 20 · топливо —", RangeSignals.formatParts(RangeSignals.Range(null, 20, null)))
        // Заглушка 65535 в сыром потоке — не запас.
        val s = VehicleGateway.parseLine("EVOCAR_T t=1 0x21402821=65535 0x214028c3=-1")
        assertNull(s.rangeTotal)
        assertNull(s.fuel)
        assertEquals("—", RangeSignals.formatTotal(s.range))
    }

    /** 0x21600473 — температура стекла (87.5 = «нет данных»): топливом больше не считается нигде. */
    @Test
    fun windshieldTemperatureIsNotFuel() {
        assertNull(VehicleGateway.parseLine("EVOCAR_T t=1 0x21600473=87.5").fuel)
        assertFalse(RangeSignals.NOT_FUEL_ID in VehicleGateway.watchIds(emptyList()))
        val h = TripCsv.header("uptime_ts,fuel,raw")
        assertNull(TripCsv.sample(TripCsv.split("5,87.5,\"0x21600473=87.5\""), h)!!.fuelPct)
        assertEquals(64.0, TripCsv.sample(TripCsv.split("5,64,\"0x214028c3=64\""), h)!!.fuelPct!!, 0.0)
        assertEquals(64.0, TripCsv.sample(TripCsv.split("5,64,"), h)!!.fuelPct!!, 0.0)
    }

    @Test
    fun setSelectionAbc() {
        val b = VehicleGateway.parseLine(dump1)
        assertEquals(RangeSignals.SetId.B, b.rangeSet)
        assertEquals(RangeSignals.Range(932, 20, 912), b.range)
        assertEquals(87.0, b.fuel!!, 1e-9)

        val a = VehicleGateway.parseLine(dump1, EngineSignals.SignalMap(rangeSet = RangeSignals.SetId.A))
        assertEquals(RangeSignals.Range(898, 19, 879), a.range)
        val c = VehicleGateway.parseLine(dump1, EngineSignals.SignalMap(rangeSet = RangeSignals.SetId.C))
        assertEquals(RangeSignals.Range(1080, 21, 1059), c.range)

        // Смена набора без нового кадра — пересчёт по сырым значениям.
        val re = VehicleGateway.withSignals(b, EngineSignals.SignalMap(rangeSet = RangeSignals.SetId.C))
        assertEquals(1080, re.rangeTotal)
        for (s in RangeSignals.SETS) assertEquals(0, RangeSignals.mismatch(RangeSignals.read(b.raw, s.id)))
    }

    @Test
    fun setParsingAndPersistence() {
        assertEquals(RangeSignals.SetId.B, RangeSignals.DEFAULT)
        assertEquals(RangeSignals.SetId.A, RangeSignals.parseSet("a"))
        assertEquals(RangeSignals.SetId.C, RangeSignals.parseSet(" C "))
        assertEquals(RangeSignals.SetId.B, RangeSignals.parseSet("Z"))
        assertEquals(RangeSignals.SetId.B, RangeSignals.parseSet(null))

        val m = EngineSignals.SignalMap("0x214001a4", "0x21400174", RangeSignals.SetId.C)
        assertEquals(m, EngineSignals.decode(EngineSignals.encode(m)))
        // Строка от старой версии без range= → набор по умолчанию.
        assertEquals(RangeSignals.SetId.B, EngineSignals.decode("rpm=0x2140019c;coolant=0x214003b9").rangeSet)
    }

    @Test
    fun allIdsWatched() {
        assertEquals(10, RangeSignals.ALL_IDS.size)
        assertTrue(RangeSignals.ALL_IDS.contains("0x214028c3"))
        assertTrue(RangeSignals.ALL_IDS.containsAll(listOf("0x21402821", "0x21402822", "0x21402823")))
        assertTrue(RangeSignals.RANGE_VERIFIED)
        assertFalse(RangeSignals.FUEL_VERIFIED)
    }
}
