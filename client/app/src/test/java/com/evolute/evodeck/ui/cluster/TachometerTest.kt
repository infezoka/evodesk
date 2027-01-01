package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.layout.Zone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TachometerTest {

    @Test
    fun staticFrameFormatsEngineCoolantBrake() {
        val on = Tachometer.staticFrame(TachometerSnapshot(true, 1450.0, true, 84.0, true))
        assertEquals(1450.0, on.rpm!!, 0.0)
        assertEquals("1450", on.rpmText)
        assertEquals(TachometerFrame.EngineState.ON, on.engine)
        assertEquals(84, on.coolant)
        assertEquals(true, on.brake)

        val unproven = Tachometer.staticFrame(TachometerSnapshot(true, 0.0, false, 90.0, false))
        assertEquals(TachometerFrame.EngineState.UNKNOWN, unproven.engine)
        assertEquals("0", unproven.rpmText)

        val off = Tachometer.staticFrame(TachometerSnapshot(true, 0.0, true, null, null))
        assertEquals(TachometerFrame.EngineState.OFF, off.engine)
        assertNull(off.coolant)
        assertNull(off.brake)

        val stale = Tachometer.staticFrame(TachometerSnapshot(false, 1450.0, true, 84.0, true))
        assertEquals("—", stale.rpmText)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, stale.engine)
        assertNull(stale.rpm)
        assertNull(stale.coolant)
        assertNull(stale.brake)
    }

    @Test
    fun angleAndRedlineLimits() {
        assertEquals(150f, Tachometer.angleFor(0.0), 0.001f)
        assertEquals(270f, Tachometer.angleFor(3000.0), 0.001f)
        assertEquals(390f, Tachometer.angleFor(6000.0), 0.001f)
        assertEquals(390f, Tachometer.angleFor(9000.0), 0.001f)
        assertEquals(150f, Tachometer.angleFor(Double.NaN), 0.001f)
        assertTrue(Tachometer.isRedline(5000.0))
        assertFalse(Tachometer.isRedline(4999.0))
        assertFalse(Tachometer.isRedline(null))
    }

    @Test
    fun filterSmoothsPointerAndQuantizesDigits() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false), 0L)
        val first = f.step(0L)
        assertEquals(1000.0, first.rpm!!, 0.001)
        assertEquals("1000", first.rpmText)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, first.engine)

        val settled = f.step(400L)
        assertEquals(TachometerFrame.EngineState.ON, settled.engine)
        assertEquals(1000.0, settled.rpm!!, 0.001)

        f.update(TachometerSnapshot(true, 3000.0, true, 80.0, false), 400L)
        val afterUpdate = f.step(400L)
        assertEquals(1000.0, afterUpdate.rpm!!, 0.001)
        val moving = f.step(500L)
        val movingRpm = moving.rpm!!
        assertTrue("указатель не перескакивает", movingRpm > 1000.0 && movingRpm < 1500.0)
        assertEquals("шаг квантования 50", "1200", moving.rpmText)

        val later = f.step(1_500L)
        val laterRpm = later.rpm!!
        assertTrue(laterRpm > movingRpm)
        assertTrue(laterRpm <= 3000.0)
    }

    @Test
    fun engineHysteresisAndTimeout() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 600.0, true, 80.0, false), 0L)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, f.step(0L).engine)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, f.step(299L).engine)
        assertEquals(TachometerFrame.EngineState.ON, f.step(301L).engine)

        f.update(TachometerSnapshot(true, 200.0, true, 80.0, false), 301L)
        assertEquals(TachometerFrame.EngineState.ON, f.step(301L).engine)
        assertEquals(TachometerFrame.EngineState.ON, f.step(1_300L).engine)
        assertEquals(TachometerFrame.EngineState.OFF, f.step(1_301L).engine)

        f.step(3_000L)
        val timeout = f.step(3_001L)
        assertNull(timeout.rpm)
        assertEquals("—", timeout.rpmText)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, timeout.engine)
    }

    @Test
    fun unprovenOffIsUnknown() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 0.0, false, 80.0, false), 0L)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, f.step(0L).engine)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, f.step(1_001L).engine)

        val proven = TachometerFilter()
        proven.update(TachometerSnapshot(true, 0.0, true, 80.0, false), 0L)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, proven.step(0L).engine)
        assertEquals(TachometerFrame.EngineState.OFF, proven.step(1_001L).engine)
    }

    @Test
    fun deadbandKeepsConfirmedEngineState() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 600.0, true, 80.0, false), 0L)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, f.step(0L).engine)
        assertEquals(TachometerFrame.EngineState.ON, f.step(301L).engine)
        f.update(TachometerSnapshot(true, 250.0, true, 80.0, false), 301L)
        f.step(701L)
        f.update(TachometerSnapshot(true, 400.0, true, 80.0, false), 701L)
        assertEquals(TachometerFrame.EngineState.ON, f.step(1_400L).engine)
    }

    @Test
    fun coolantAverageHysteresisAndTimeout() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 900.0, true, 80.0, false), 0L)
        assertEquals(80, f.step(0L).coolant)
        f.update(TachometerSnapshot(true, 900.0, true, 80.6, false), 6_000L)
        assertEquals("80.6 -> округление 81, но гистерезис 1°C держит 80", 80, f.step(6_000L).coolant)
        f.update(TachometerSnapshot(true, 900.0, true, 81.6, false), 7_000L)
        assertEquals(81, f.step(7_000L).coolant)
        assertNull(f.step(15_001L).coolant)
    }

    @Test
    fun rpmDigitHysteresisAtQuantizationBoundary() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false), 0L)
        assertEquals("1000", f.step(0L).rpmText)
        var t = 251L
        f.update(TachometerSnapshot(true, 1029.0, true, 80.0, false), t)
        var frame = f.step(t)
        repeat(300) { i ->
            t += 33L
            if (i % 30 == 0) f.update(TachometerSnapshot(true, 1029.0, true, 80.0, false), t)
            frame = f.step(t)
        }
        assertEquals("1029 при показанном 1000 — разница <30, цифры не меняются", "1000", frame.rpmText)
        var switched = false
        for (i in 0 until 120) {
            t += 33L
            if (i % 30 == 0) f.update(TachometerSnapshot(true, 1060.0, true, 80.0, false), t)
            frame = f.step(t)
            if (frame.rpmText == "1050") {
                switched = true
                break
            }
        }
        assertTrue("переход на 1050 при разнице ≥30", switched)
    }

    @Test
    fun gapWithoutStepsResetsEngineTimer() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 1200.0, true, 80.0, false), 0L)
        f.step(0L)
        f.update(TachometerSnapshot(true, 1200.0, true, 80.0, false), 2_000L)
        val first = f.step(2_000L)
        assertEquals("после разрыва таймер 300 мс стартует заново", TachometerFrame.EngineState.UNKNOWN, first.engine)
        assertEquals(TachometerFrame.EngineState.ON, f.step(2_301L).engine)
    }

    @Test
    fun repeatedCachedFramesStillTimeOutBySourceAge() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false, ageMs = 0L), 0L)
        assertEquals(1000.0, f.step(0L).rpm!!, 0.001)
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false, ageMs = 1_000L), 1_000L)
        assertEquals(1000.0, f.step(1_000L).rpm!!, 0.001)
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false, ageMs = 2_000L), 2_000L)
        val staleRpm = f.step(2_000L)
        assertNull(staleRpm.rpm)
        assertEquals("—", staleRpm.rpmText)
        assertEquals(80, staleRpm.coolant)
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false, ageMs = 8_001L), 8_001L)
        assertNull(f.step(8_001L).coolant)
    }

    @Test
    fun filterIgnoresInvalidValuesAndResets() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, Double.NaN, true, Double.POSITIVE_INFINITY, false), 0L)
        val empty = f.step(0L)
        assertNull(empty.rpm)
        assertNull(empty.coolant)
        assertEquals("—", empty.rpmText)

        f.update(TachometerSnapshot(true, 20_000.0, true, -100.0, false), 100L)
        val outOfRange = f.step(100L)
        assertNull(outOfRange.rpm)
        assertNull(outOfRange.coolant)

        f.update(TachometerSnapshot(true, 1200.0, true, 85.0, true), 200L)
        assertNotNull(f.step(200L).rpm)
        f.reset()
        val reset = f.step(300L)
        assertNull(reset.rpm)
        assertNull(reset.coolant)
        assertEquals(TachometerFrame.EngineState.UNKNOWN, reset.engine)
    }

    @Test
    fun parsesBrakeFlags() {
        assertEquals(true, Tachometer.flag(true))
        assertEquals(false, Tachometer.flag(false))
        assertEquals(true, Tachometer.flag(1))
        assertEquals(false, Tachometer.flag(0))
        assertEquals(true, Tachometer.flag(1.5))
        assertNull(Tachometer.flag(null))
        assertNull(Tachometer.flag(Double.NaN))
        assertNull(Tachometer.flag(Double.POSITIVE_INFINITY))
        assertNull(Tachometer.flag("x"))
    }

    @Test
    fun emaAndPointerUseFullDtWhileAnimating() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false), 0L)
        assertEquals(1000.0, f.step(0L).rpm!!, 0.001)
        f.update(TachometerSnapshot(true, 3000.0, true, 80.0, false), 251L)
        val first = f.step(251L).rpm!!
        val second = f.step(751L).rpm!!
        assertTrue("полный dt 500 мс двигает стрелку до 900 об/мин", second - first > 500.0)
        assertTrue(second - first <= 900.5)
    }

    @Test
    fun cachedSameSourceDoesNotRefreshTimeoutButNewTimestampDoes() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false, ageMs = 1000L, sourceTimeMs = 1L), 1000L)
        assertEquals(1000.0, f.step(1000L).rpm!!, 0.001)
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false, ageMs = 2000L, sourceTimeMs = 1L), 2000L)
        assertNull(f.step(2000L).rpm)

        val g = TachometerFilter()
        g.update(TachometerSnapshot(true, 1200.0, true, 80.0, false, ageMs = 1000L, sourceTimeMs = 1L), 1000L)
        assertEquals(1200.0, g.step(1000L).rpm!!, 0.001)
        g.update(TachometerSnapshot(true, 1200.0, true, 80.0, false, ageMs = 900L, sourceTimeMs = 2L), 2200L)
        assertEquals(1200.0, g.step(2200L).rpm!!, 0.001)
        assertEquals(1200.0, g.step(2800L).rpm!!, 0.001)
        assertNull(g.step(2801L).rpm)
    }

    @Test
    fun nextDeadlineFiresAfterTimeoutBoundary() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false, ageMs = 0L), 0L)
        assertEquals(1000.0, f.step(0L).rpm!!, 0.001)
        assertEquals(1_501L, f.nextDeadline(1_500L))
        assertEquals(1000.0, f.step(1_500L).rpm!!, 0.001)
        assertNull(f.step(1_501L).rpm)
    }

    @Test
    fun liveFalseSampleDoesNotExpire() {
        val f = TachometerFilter()
        f.update(TachometerSnapshot(true, 1000.0, true, 80.0, false, live = false), 0L)
        assertEquals(1000.0, f.step(0L).rpm!!, 0.001)
        val later = f.step(10_000L)
        assertEquals(1000.0, later.rpm!!, 0.001)
        assertEquals(80, later.coolant)
        assertNull(f.nextDeadline(10_000L))
    }

    @Test
    fun staticFrameRespectsAgeCutoffs() {
        val rpmOld = Tachometer.staticFrame(TachometerSnapshot(true, 1000.0, true, 80.0, true, ageMs = 1_501L))
        assertNull(rpmOld.rpm)
        val coolantGone = Tachometer.staticFrame(TachometerSnapshot(true, 1000.0, true, 80.0, true, ageMs = 8_001L))
        assertNull(coolantGone.coolant)
        assertNull(coolantGone.brake)
    }

    @Test
    fun rpmContentUsesSmoothedFrameAndHysteresis() {
        val base = ClusterCardContent(ClusterWidget.Kind.RPM)
        val snap = TachometerSnapshot(true, 1450.0, true, 80.0, false, live = false)
        val on = Tachometer.rpmContent(
            base,
            TachometerFrame(1450.0, "1450", TachometerFrame.EngineState.ON),
            snap
        )
        assertEquals("1450", on.values.first())
        assertFalse(on.muted)
        assertTrue(on.glyph.known && on.glyph.active)

        val off = Tachometer.rpmContent(
            base,
            TachometerFrame(0.0, "0", TachometerFrame.EngineState.OFF),
            snap.copy(rpm = 0.0)
        )
        assertEquals("выкл", off.values.first())
        assertTrue(off.muted)

        val unproven = Tachometer.rpmContent(
            base,
            TachometerFrame(0.0, "0", TachometerFrame.EngineState.UNKNOWN),
            snap.copy(rpm = 0.0, rpmProven = false)
        )
        assertEquals("0?", unproven.values.first())
        assertTrue(unproven.muted)
        assertFalse(unproven.glyph.known)

        val transitionalOff = Tachometer.rpmContent(
            base,
            TachometerFrame(400.0, "400", TachometerFrame.EngineState.OFF),
            snap.copy(rpm = 400.0, rpmProven = true)
        )
        assertEquals("выкл", transitionalOff.values.first())
        assertEquals(0f, transitionalOff.glyph.level!!, 0.001f)
        assertFalse(transitionalOff.glyph.active)

        val unknownDeadband = Tachometer.rpmContent(
            base,
            TachometerFrame(400.0, "400", TachometerFrame.EngineState.UNKNOWN),
            snap.copy(rpm = 400.0, rpmProven = true)
        )
        assertEquals("400?", unknownDeadband.values.first())
        assertTrue(unknownDeadband.muted)
        assertFalse(unknownDeadband.glyph.known)

        val unknownStart = Tachometer.rpmContent(
            base,
            TachometerFrame(1450.0, "1450", TachometerFrame.EngineState.UNKNOWN),
            snap.copy(rpm = 1450.0, rpmProven = true)
        )
        assertEquals("1450?", unknownStart.values.first())
        assertFalse(unknownStart.glyph.active)
    }

    @Test
    fun sameFrameIgnoresSubRpmJitter() {
        val base = TachometerFrame(rpm = 1000.0, rpmText = "1000", engine = TachometerFrame.EngineState.ON)
        assertTrue(Tachometer.sameFrame(base, base.copy(rpm = 1000.3)))
        assertFalse(Tachometer.sameFrame(base, base.copy(rpm = 1001.0)))
        assertFalse(Tachometer.sameFrame(base, base.copy(rpmText = "1050")))
    }

    @Test
    fun defaultRectFitsTheClusterScreen() {
        val r = ClusterLayoutStore.TACHO_RECT
        assertEquals(Zone(880, 70, 1232, 410), r)
        assertTrue(r.width == 352 && r.height == 340)
    }
}
