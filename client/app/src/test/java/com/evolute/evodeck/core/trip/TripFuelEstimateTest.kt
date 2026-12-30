package com.evolute.evodeck.core.trip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Расход топлива при «застывшем» датчике уровня: данные с машины 20.12.2026. */
class TripFuelEstimateTest {

    /** trip_20261220_172450.stats: 49.5 км, 44.7 на ДВС, уровень 87.5 → 87.5, запас 820 → 772. */
    private val real = TripStats(
        distanceKm = 49.489, distanceIceKm = 44.689, engineMs = 2_780_416L, engineKnownMs = 7_233_622L,
        fuelStartPct = 87.5, fuelEndPct = 87.5, fuelUsedPct = 0.0, refuels = 0,
        rangeFuelStartKm = 820, rangeFuelEndKm = 772
    )

    @Test
    fun realTripLevelStuckEstimatedByRange() {
        assertEquals(48, TripMetrics.fuelRangeDropKm(real))
        assertTrue(TripMetrics.fuelLevelStuck(real))
        val u = TripMetrics.fuelUse(real)
        assertNotNull(u)
        assertTrue(u!!.estimated)
        // 48 / (820 / 87.5) = 5.12 %
        assertEquals(5.12, u.pct, 0.01)
        assertEquals(48, u.rangeDropKm)
    }

    @Test
    fun realTripRoundTripsThroughCodec() {
        val back = TripStatsCodec.decode(TripStatsCodec.encode(real))
        assertNotNull(back)
        assertEquals(5.12, TripMetrics.fuelUse(back!!)!!.pct, 0.01)
    }

    /** Файл с машины как есть (`trips/trip_20261220_172450.stats`, 636 Б). */
    @Test
    fun realSidecarFromCar() {
        val text = """
            #Sun Dec 20 19:28:54 GMT+03:00 2026
            dur=7233622
            other=0.0
            regen_assumed=false
            dist_unk=0.0
            dist=49.4890211111106
            starts=3
            dist_ice=44.689143749999445
            regen=0.26166836217499995
            gap=208957
            fuel_used=0.0
            eng=2780416
            end=1797784134862
            fuel_s=87.5
            dist_ev=4.799877361111085
            refuels=0
            soc_s=22.6
            nopwr=0
            other_mov=0.0
            start=1797776692283
            fuel_e=87.5
            soc_e=21.1
            in=4.248969225016679
            interp=21618
            regen_mov=0.26166836217499995
            out=4.349262213439126
            eng_park=92161
            v=2
            eng_mov=2688255
            grid=0.0
            hz=5
            unit=AMP
            rng_s=820
            out_mov=2.956413356727757
            mov=3237616
            gen=3.987300862841671
            rng_e=772
            eng_known=7233622
            started=false
            in_mov=4.207128484572232
        """.trimIndent()
        val s = TripStatsCodec.decode(text)
        assertNotNull(s)
        assertEquals(820, s!!.rangeFuelStartKm)
        assertEquals(772, s.rangeFuelEndKm)
        assertEquals(87.5, s.fuelStartPct!!, 1e-9)
        assertTrue(TripMetrics.fuelLevelStuck(s))
        val u = TripMetrics.fuelUse(s)!!
        assertTrue(u.estimated)
        assertEquals(5.12, u.pct, 0.01)
    }

    @Test
    fun sensorValueWinsWhenItMoved() {
        val s = real.copy(fuelUsedPct = 12.5, fuelEndPct = 75.0)
        val u = TripMetrics.fuelUse(s)!!
        assertFalse(u.estimated)
        assertEquals(12.5, u.pct, 1e-9)
        assertFalse(TripMetrics.fuelLevelStuck(s))
    }

    @Test
    fun evOnlyTripIsZeroNotStuck() {
        val s = TripStats(
            distanceKm = 45.6, fuelStartPct = 87.5, fuelEndPct = 87.5,
            rangeFuelStartKm = 820, rangeFuelEndKm = 820
        )
        assertFalse(TripMetrics.fuelLevelStuck(s))
        val u = TripMetrics.fuelUse(s)!!
        assertFalse(u.estimated)
        assertEquals(0.0, u.pct, 1e-9)
    }

    @Test
    fun rangeGrowthIsNotNegativeConsumption() {
        val s = real.copy(rangeFuelStartKm = 700, rangeFuelEndKm = 820, distanceIceKm = 0.0)
        assertEquals(0, TripMetrics.fuelRangeDropKm(s))
        assertNull(TripMetrics.fuelPctByRange(s))
        assertEquals(0.0, TripMetrics.fuelUse(s)!!.pct, 1e-9)
    }

    @Test
    fun noFuelDataAtAll() {
        assertNull(TripMetrics.fuelUse(TripStats(distanceKm = 10.0)))
    }

    /** Инвариант: падение запаса до 0 даёт ровно начальный уровень, не больше. */
    @Test
    fun estimateNeverExceedsStartLevel() {
        val s = real.copy(fuelStartPct = 12.5, rangeFuelStartKm = 50, rangeFuelEndKm = 0)
        assertEquals(12.5, TripMetrics.fuelPctByRange(s)!!, 1e-9)
    }

    /** Машина без датчика уровня: процентов нет, но убыль запаса хода видна. */
    @Test
    fun carWithoutLevelSensorShowsRangeDrop() {
        val s = real.copy(fuelStartPct = null, fuelEndPct = null)
        assertNull(TripMetrics.fuelUse(s))
        assertEquals(48, TripMetrics.fuelRangeOnlyKm(s))
        assertEquals(0, TripMetrics.fuelRangeOnlyKm(s.copy(rangeFuelEndKm = 820)))
        assertNull("запаса тоже нет", TripMetrics.fuelRangeOnlyKm(s.copy(rangeFuelEndKm = null)))
        assertNull("уровень есть — считаем по нему", TripMetrics.fuelRangeOnlyKm(real))
    }

    @Test
    fun zeroEngineTimeIsDoubtedUntilRpmProven() {
        val idle = TripStats(engineKnownMs = 600_000L, rangeFuelStartKm = 443, rangeFuelEndKm = 443)
        assertTrue(TripMetrics.engineDoubt(idle, rpmProven = false)!!.contains("не проверен"))
        val burned = idle.copy(rangeFuelEndKm = 430)
        assertTrue(TripMetrics.engineDoubt(burned, rpmProven = false)!!.contains("на 13 км"))
        assertNull(TripMetrics.engineDoubt(burned, rpmProven = true))
        assertNull(TripMetrics.engineDoubt(burned.copy(engineMs = 1L), rpmProven = false))
        assertNull("сигнала нет — об этом отдельная строка", TripMetrics.engineDoubt(TripStats(), rpmProven = false))
    }

    @Test
    fun knownZeroIsNotNoData() {
        assertEquals("0 мин", TripStats.formatKnown(0L))
        assertEquals("0 мин", TripStats.formatKnown(30_000L))
        assertEquals(TripStats.formatDuration(7_380_000L), TripStats.formatKnown(7_380_000L))
    }
}
