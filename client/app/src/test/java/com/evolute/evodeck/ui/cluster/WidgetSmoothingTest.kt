package com.evolute.evodeck.ui.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetSmoothingTest {
    private fun input(value: Double?, at: Long, live: Boolean = true, seq: Long = 0L) =
        WidgetSmoothing.Input(value, fresh = true, ageMs = 0L, sourceTimeMs = at, live = live, seq = seq)

    @Test
    fun specsExistOnlyForAnalogWidgets() {
        for (k in listOf(
            ClusterWidget.Kind.SPEED, ClusterWidget.Kind.POWER, ClusterWidget.Kind.CONSUMPTION,
            ClusterWidget.Kind.ENERGY, ClusterWidget.Kind.VOLTAGE, ClusterWidget.Kind.BATTERY,
            ClusterWidget.Kind.COOLANT, ClusterWidget.Kind.TEMP, ClusterWidget.Kind.CLIMATE
        )) {
            assertNotNull(WidgetSmoothing.spec(k))
            assertNotNull(WidgetSmoothing.create(k))
        }
        for (k in listOf(
            ClusterWidget.Kind.GEAR, ClusterWidget.Kind.BRAKE, ClusterWidget.Kind.DOORS,
            ClusterWidget.Kind.RANGE, ClusterWidget.Kind.FUEL, ClusterWidget.Kind.CLOCK,
            ClusterWidget.Kind.CAMERA, ClusterWidget.Kind.RPM, ClusterWidget.Kind.TACHO
        )) {
            assertNull(WidgetSmoothing.spec(k))
            assertNull(WidgetSmoothing.create(k))
        }
    }

    @Test
    fun speedSmoothsAndTimesOut() {
        val s = WidgetSmoothing.create(ClusterWidget.Kind.SPEED)!!
        s.update(input(100.0, 1L), 0L)
        assertEquals(100.0, s.value(0L)!!, 0.001)
        s.update(input(110.0, 2L), 1_000L)
        val mid = s.value(1_000L)!!
        assertTrue(mid > 100.0 && mid < 110.0)
        assertEquals("дробные км/ч не показываются", 0.0, mid % 1.0, 0.001)
        s.update(input(110.0, 2L), 2_000L)
        val repeated = s.value(2_000L)!!
        assertTrue(repeated in 106.0..110.0)
        s.update(input(110.0, 3L), 2_500L)
        assertEquals(110.0, s.value(2_500L)!!, 1.0)
        assertNull(s.value(5_501L))
    }

    @Test
    fun voltageUsesQuantizationAndHysteresis() {
        val s = WidgetSmoothing.create(ClusterWidget.Kind.VOLTAGE)!!
        s.update(input(480.0, 1L), 0L)
        assertEquals(480.0, s.value(0L)!!, 0.001)
        s.update(input(480.4, 2L), 1_000L)
        assertEquals(480.0, s.value(1_000L)!!, 0.001)
        s.update(input(482.0, 3L), 2_000L)
        assertEquals(481.0, s.value(2_000L)!!, 0.001)
    }

    @Test
    fun liveFalsePreviewDoesNotExpire() {
        val s = WidgetSmoothing.create(ClusterWidget.Kind.TEMP)!!
        s.update(input(21.5, 1L, live = false), 0L)
        assertEquals(21.5, s.value(0L)!!, 0.001)
        assertEquals(21.5, s.value(60_000L)!!, 0.001)
    }

    @Test
    fun applyFormatsAndGlyphs() {
        val none = WidgetSmoothing.apply(ClusterWidget.Kind.SPEED, ClusterCardContent(ClusterWidget.Kind.SPEED), null)
        assertEquals("—", none.values.first())
        assertTrue(none.muted)
        assertFalse(none.glyph.known)

        val speed = WidgetSmoothing.apply(ClusterWidget.Kind.SPEED, ClusterCardContent(ClusterWidget.Kind.SPEED), 105.4)
        assertEquals("105", speed.values.first())
        assertFalse(speed.muted)
        assertTrue(speed.glyph.known)

        val power = WidgetSmoothing.apply(ClusterWidget.Kind.POWER, ClusterCardContent(ClusterWidget.Kind.POWER), 12.3)
        assertEquals("12 кВт", power.values.first())
        assertTrue(power.glyph.flow > 0)

        val battery = WidgetSmoothing.apply(ClusterWidget.Kind.BATTERY, ClusterCardContent(ClusterWidget.Kind.BATTERY), 50.4)
        assertEquals("50%", battery.values.first())
        assertTrue(battery.glyph.known)

        val coolant = WidgetSmoothing.apply(ClusterWidget.Kind.COOLANT, ClusterCardContent(ClusterWidget.Kind.COOLANT), 95.2)
        assertEquals("95°C", coolant.values.first())
        assertTrue(coolant.glyph.known)
    }

    @Test
    fun freshFalseAndNullResetOrTimeout() {
        val s = WidgetSmoothing.create(ClusterWidget.Kind.BATTERY)!!
        s.update(input(50.0, 1L), 0L)
        assertEquals(50.0, s.value(0L)!!, 0.001)
        s.update(WidgetSmoothing.Input(50.0, fresh = false, ageMs = 1000L, sourceTimeMs = 1L, live = true), 1000L)
        assertNull(s.value(1000L))

        val n = WidgetSmoothing.create(ClusterWidget.Kind.BATTERY)!!
        n.update(input(50.0, 1L), 0L)
        n.update(input(null, 2L), 1000L)
        assertEquals(50.0, n.value(1000L)!!, 0.001)
        assertEquals("null не продлевает таймаут", 50.0, n.value(4000L)!!, 0.001)
        assertNull(n.value(8001L))
    }

    @Test
    fun invalidValuesAndOutOfRangeAreIgnored() {
        val s = WidgetSmoothing.create(ClusterWidget.Kind.SPEED)!!
        s.update(input(100.0, 1L), 0L)
        s.update(input(Double.NaN, 2L), 500L)
        assertEquals(100.0, s.value(600L)!!, 0.001)
        assertNull(s.value(3001L))

        assertNull(WidgetSmoothing.input(ClusterWidget.Kind.SPEED, ClusterData.SAMPLE.copy(speed = 500))?.value)
        assertNull(WidgetSmoothing.input(ClusterWidget.Kind.COOLANT, ClusterData.SAMPLE.copy(coolant = 500.0))?.value)
        assertNull(WidgetSmoothing.input(ClusterWidget.Kind.BATTERY, ClusterData.SAMPLE.copy(soc = 120.0))?.value)
        assertNull(WidgetSmoothing.input(ClusterWidget.Kind.CLIMATE, ClusterData.SAMPLE.copy(climateC = -1.0))?.value)
    }

    @Test
    fun windowAverageAndExactEmaStep() {
        val s = WidgetSmoothing.create(ClusterWidget.Kind.SPEED)!!
        s.update(input(100.0, 1L), 0L)
        s.update(input(120.0, 2L), 100L)
        assertEquals("среднее по окну 0,25 с", 110.0, s.value(100L)!!, 0.001)

        val e = WidgetSmoothing.create(ClusterWidget.Kind.SPEED)!!
        e.update(input(100.0, 1L), 0L)
        assertEquals(100.0, e.value(0L)!!, 0.001)
        e.update(input(200.0, 2L), 1_000L)
        val expected = 100.0 + (200.0 - 100.0) * (1.0 - kotlin.math.exp(-1.0))
        assertEquals(expected, e.value(1_000L)!!, 0.51)
    }

    @Test
    fun seqDeduplicatesButWallClockRollbackIsAccepted() {
        val s = WidgetSmoothing.create(ClusterWidget.Kind.SPEED)!!
        s.update(input(100.0, 10L, seq = 2L), 1_000L)
        assertEquals(100.0, s.value(1_000L)!!, 0.001)
        s.update(input(200.0, 10L, seq = 1L), 1_500L)
        assertEquals("старый seq отброшен", 100.0, s.value(1_500L)!!, 0.001)
        s.update(input(200.0, 10L, seq = 3L), 1_500L)
        assertTrue("тот же ts с новым seq принят", s.value(1_600L)!! > 100.0)

        val w = WidgetSmoothing.create(ClusterWidget.Kind.SPEED)!!
        w.update(input(100.0, 1_000L), 1_000L)
        assertEquals(100.0, w.value(1_000L)!!, 0.001)
        w.update(input(200.0, 900L), 1_500L)
        assertTrue("перевод часов назад не блокирует кадры", w.value(1_500L)!! > 100.0)
    }

    @Test
    fun repeatedCachedFrameDoesNotGrowWindow() {
        val s = WidgetSmoothing.create(ClusterWidget.Kind.POWER)!!
        val same = WidgetSmoothing.Input(10.0, fresh = true, ageMs = 0L, sourceTimeMs = null, live = true)
        s.update(same, 0L)
        assertEquals(10.0, s.value(0L)!!, 0.001)
        s.update(same.copy(ageMs = 1000L), 1000L)
        assertEquals(10.0, s.value(1000L)!!, 0.001)
        assertNull(s.value(3001L))
    }

    @Test
    fun energyLabelsFollowSmoothedValue() {
        val base = ClusterCardContent(ClusterWidget.Kind.ENERGY)
        val zero = WidgetSmoothing.apply(ClusterWidget.Kind.ENERGY, base, 0.3)
        assertEquals("0.0 кВт", zero.values.first())
        assertEquals("В батарею", zero.labels.first())
        val out = WidgetSmoothing.apply(ClusterWidget.Kind.ENERGY, base, 5.0)
        assertEquals("Расход ВВБ", out.labels.first())
        assertTrue(out.glyph.flow > 0)
        val regen = WidgetSmoothing.apply(
            ClusterWidget.Kind.ENERGY, base.copy(energyRegen = true), -5.0
        )
        assertEquals("Рекуперация", regen.labels.first())
        assertTrue(regen.glyph.flow < 0)
        val negOnEngine = WidgetSmoothing.apply(ClusterWidget.Kind.ENERGY, base, -5.0)
        assertEquals("В батарею", negOnEngine.labels.first())
    }

    @Test
    fun applyIgnoresInputMetadataButFormatsOtherKinds() {
        val base = ClusterCardContent(ClusterWidget.Kind.TEMP)
        val a = WidgetSmoothing.apply(ClusterWidget.Kind.TEMP, base, 21.4)
        val b = WidgetSmoothing.apply(
            ClusterWidget.Kind.TEMP,
            base.copy(smooth = WidgetSmoothing.Input(21.4, true, 0L, 1L, true)),
            21.4
        )
        assertEquals(a, b)
        assertEquals("21°C", a.values.first())
        val v = WidgetSmoothing.apply(ClusterWidget.Kind.VOLTAGE, ClusterCardContent(ClusterWidget.Kind.VOLTAGE), 488.2)
        assertEquals("488 В", v.values.first())
        val c = WidgetSmoothing.apply(ClusterWidget.Kind.CLIMATE, ClusterCardContent(ClusterWidget.Kind.CLIMATE), 22.4)
        assertEquals("22°C", c.values.first())
    }

    @Test
    fun resetAndNextDeadline() {
        val s = WidgetSmoothing.create(ClusterWidget.Kind.SPEED)!!
        s.update(input(100.0, 1L), 0L)
        assertEquals(100.0, s.value(0L)!!, 0.001)
        assertEquals(3_001L, s.nextDeadline(1_000L))
        s.reset()
        assertNull(s.value(1_000L))
    }

    @Test
    fun discreteWidgetsHaveNoSmoothInput() {
        val d = ClusterData.SAMPLE
        assertNull(WidgetSmoothing.input(ClusterWidget.Kind.GEAR, d))
        assertNull(WidgetSmoothing.input(ClusterWidget.Kind.BRAKE, d))
        assertNotNull(WidgetSmoothing.input(ClusterWidget.Kind.SPEED, d))
    }
}
