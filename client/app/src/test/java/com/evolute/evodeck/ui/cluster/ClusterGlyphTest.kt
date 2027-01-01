package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.RangeSignals
import com.evolute.evodeck.ui.cluster.ClusterWidget.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterGlyphTest {

    private val sample = ClusterData.SAMPLE

    private fun moves(k: Kind, d: ClusterData) = ClusterGlyph.moves(k, ClusterGlyph.state(k, d))

    @Test
    fun everyCardHasIcon() {
        assertEquals(setOf(Kind.DOORS, Kind.MEDIA, Kind.TACHO), Kind.values().filterNot { ClusterGlyph.has(it) }.toSet())
        for (k in Kind.values().filter { ClusterGlyph.has(it) && it != Kind.COOLANT }) {
            assertTrue("$k", ClusterGlyph.state(k, sample).known)
        }
    }

    @Test
    fun nothingMovesWithoutData() {
        for (d in listOf(ClusterData(fresh = true), sample.copy(fresh = false, navi = listOf("—"), brake = ClusterData().brake))) {
            for (k in Kind.values().toList() - setOf(Kind.CLOCK)) assertFalse("$k", moves(k, d))
        }
        assertFalse("--:--", moves(Kind.CLOCK, ClusterData()))
    }

    @Test
    fun staleDataIsNotShownAsLive() {
        val stale = sample.copy(fresh = false)
        for (k in Kind.values().toList() - setOf(Kind.CLOCK, Kind.CAMERA, Kind.BRAKE)) {
            assertEquals("$k", ClusterGlyph.NO_DATA, ClusterGlyph.state(k, stale))
        }
    }

    @Test
    fun energyDirectionFollowsPowerSign() {
        assertEquals(-1, ClusterGlyph.flow(-12.0))
        assertEquals(1, ClusterGlyph.flow(12.0))
        for (kw in listOf(null, 0.0, 0.4, -0.5, Double.NaN)) assertEquals("$kw", 0, ClusterGlyph.flow(kw))
        for (k in listOf(Kind.POWER, Kind.ENERGY)) {
            assertTrue("$k", moves(k, sample.copy(powerKw = 20.0)))
            assertFalse("$k: 0 кВт — покой", moves(k, sample.copy(powerKw = 0.2)))
        }
        // Мощность есть, заряд неизвестен — стрелок заряда нет.
        assertEquals(0, ClusterGlyph.state(Kind.BATTERY, sample.copy(soc = null)).flow)
    }

    @Test
    fun motionStopsWithTheProcess() {
        assertTrue(moves(Kind.RPM, sample))
        assertFalse("ДВС выключен", moves(Kind.RPM, sample.copy(engineRpm = 0.0)))
        assertFalse("не доказано", moves(Kind.RPM, sample.copy(engineRpm = 0.0, rpmProven = false)))
        val range = sample.copy(range = RangeSignals.Range(684, 72, 612))
        assertTrue(moves(Kind.RANGE, range.copy(moving = true)))
        assertFalse("стоим", moves(Kind.RANGE, range.copy(moving = false)))
        fun brake(s: BrakeLampState) = ClusterGlyph.moves(Kind.BRAKE, ClusterGlyph.State(known = true, brake = s))
        assertTrue(brake(BrakeLampState.REGEN))
        assertFalse("нажата педаль — ровный знак, как штатная лампа", brake(BrakeLampState.BRAKE))
        assertFalse(brake(BrakeLampState.IDLE))
    }

    @Test
    fun levelsMatchTheNumber() {
        assertEquals(0.64f, ClusterGlyph.state(Kind.BATTERY, sample).level!!, 1e-4f)
        assertEquals(0.58f, ClusterGlyph.state(Kind.FUEL, sample).level!!, 1e-4f)
        assertEquals(12 * 60 + 48, ClusterGlyph.state(Kind.CLOCK, sample).minutes)
        for (t in listOf("--:--", "", "25:00", "12:60", "12")) assertEquals(t, -1, ClusterGlyph.minutes(t))
        assertEquals(listOf(0, 1, 2, 3), listOf("P", "R", "N", "D").map { ClusterGlyph.state(Kind.GEAR, sample.copy(gear = it)).gear })
        assertEquals("неизвестная", ClusterGlyph.NO_DATA, ClusterGlyph.state(Kind.GEAR, sample.copy(gear = "7?", gearKnown = false)))
        assertEquals(0f, ClusterGlyph.powerLevel(0.0)!!, 0f)
        assertEquals("рекорд не выходит за дугу", 1f, ClusterGlyph.powerLevel(-400.0)!!, 0f)
        assertNull(ClusterGlyph.powerLevel(null))
    }

    @Test
    fun colorsKeepTheirMeaning() {
        val p = ClusterPalette.DEFAULT
        fun color(k: Kind, d: ClusterData) = ClusterGlyph.liveColor(k, ClusterGlyph.state(k, d), ClusterGauge.kindColor(k), p)
        assertEquals(p.ok, color(Kind.BATTERY, sample))
        assertEquals(p.warn, color(Kind.BATTERY, sample.copy(soc = 9.0)))
        assertEquals("возврат энергии — зелёный", p.ok, color(Kind.POWER, sample.copy(powerKw = -20.0)))
        assertEquals(ClusterGauge.COLOR_ACCENT2, color(Kind.POWER, sample.copy(powerKw = 20.0)))
        assertTrue("норма не похожа на «горячо»", color(Kind.TEMP, sample) != color(Kind.TEMP, sample.copy(cabinC = 50.0)))
        assertEquals(p.muted, color(Kind.RPM, sample.copy(engineRpm = 0.0)))
    }

    @Test
    fun framesAreRareAndPhaseLoops() {
        for (m in ClusterGlyph.Motion.values()) {
            assertTrue("$m: не чаще 25 кадров", m.frameMs >= 40L)
            assertTrue("$m: спокойно", m.periodMs >= 2_500L)
        }
        for (k in Kind.values()) for (t in listOf(-1L, 0L, 59_999L, 10_000_000L)) {
            assertTrue("$k", ClusterGlyph.phase(k, t, t) in 0f..1f)
        }
        assertEquals("секунды настоящие", 0.5f, ClusterGlyph.phase(Kind.CLOCK, 5L, 90_000L), 1e-4f)
        assertTrue(ClusterGlyph.phase(Kind.POWER, 0L, 0L) != ClusterGlyph.phase(Kind.ENERGY, 0L, 0L))
    }
}
