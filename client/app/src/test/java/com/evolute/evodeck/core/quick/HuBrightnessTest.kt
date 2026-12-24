package com.evolute.evodeck.core.quick

import com.evolute.evodeck.core.dim.ScreenDim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Шкала яркости ГУ −10…100: ниже нуля — чёрный слой при подсветке 0. */
class HuBrightnessTest {

    @Test
    fun belowZeroIsBlackLayerOverMinimalBacklight() {
        assertEquals(9, HuBrightness.layerFor(-1))
        assertEquals(45, HuBrightness.layerFor(-5))
        assertEquals("самое тёмное — предел затемнения", ScreenDim.MAX_PERCENT, HuBrightness.layerFor(HuBrightness.MIN))
        for (v in 0..100) assertEquals(0, HuBrightness.layerFor(v))
        for (v in HuBrightness.MIN..0) assertEquals(0, HuBrightness.backlightFor(v))
        assertEquals(37, HuBrightness.backlightFor(37))
    }

    @Test
    fun everyStepIsDarkerAndReadsBack() {
        for (v in HuBrightness.MIN..-1) {
            assertTrue(HuBrightness.layerFor(v) > HuBrightness.layerFor(v + 1))
            assertEquals(v, HuBrightness.shown(0, HuBrightness.layerFor(v)))
        }
    }

    @Test
    fun layerFromServiceMenuDoesNotMoveTheScaleWhileBacklightIsOn() {
        assertEquals(50, HuBrightness.shown(50, 40))
        assertEquals("подсветка 0 и пресет 40 %", -5, HuBrightness.shown(0, 40))
        assertEquals(0, HuBrightness.shown(0, 0))
        assertNull("яркость не прочитана", HuBrightness.shown(null, 40))
    }

    @Test
    fun layerIsDroppedOnlyWhenItContinuedTheScale() {
        assertTrue(HuBrightness.dropsLayer(20, shownBefore = -5))
        assertTrue(HuBrightness.dropsLayer(0, shownBefore = -1))
        assertFalse("слой включили отдельно", HuBrightness.dropsLayer(60, shownBefore = 50))
        assertFalse(HuBrightness.dropsLayer(-3, shownBefore = -5))
        assertFalse(HuBrightness.dropsLayer(20, shownBefore = null))
    }

    @Test
    fun darkestStepAlwaysHasExitButton() {
        assertTrue(ScreenDim.exitVisible(HuBrightness.layerFor(HuBrightness.MIN)))
        assertTrue(ScreenDim.exitVisible(HuBrightness.layerFor(-8)))
        assertFalse("−7 ещё читается", ScreenDim.exitVisible(HuBrightness.layerFor(-7)))
    }

    @Test
    fun labelsAndTouch() {
        assertEquals("−10", HuBrightness.label(-10))
        assertEquals("0%", HuBrightness.label(0))
        val s = BrightnessSlot(min = HuBrightness.MIN)
        assertEquals(-10, s.percentAt(-5f, 110f))
        assertEquals(0, s.percentAt(10f, 110f))
        assertEquals(100, s.percentAt(110f, 110f))
    }

    @Test
    fun notANumberIsIgnored() {
        val s = BrightnessSlot(min = HuBrightness.MIN, actual = 40)
        assertNull(s.fromProgress(Float.NaN))
        assertEquals(-10, s.fromProgress(Float.NEGATIVE_INFINITY))
        assertEquals(100, s.fromProgress(Float.POSITIVE_INFINITY))
        assertEquals(-3, s.fromProgress(-3.2f))
        assertEquals("остаётся как было", 40, s.percentAt(Float.NaN, 110f))
        assertEquals(-10, s.percentAt(5f, 0f))
    }
}
