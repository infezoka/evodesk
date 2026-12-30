package com.evolute.evodeck.core.quick

import org.junit.Assert.assertEquals
import org.junit.Test

/** Шкала яркости ГУ 0…100: только подсветка; затемнение — отдельный регулятор [BrightnessSlot] 0…90. */
class HuBrightnessTest {

    @Test
    fun backlightScaleIsZeroToHundred() {
        assertEquals(0, HuBrightness.MIN)
        assertEquals(100, HuBrightness.MAX)
        assertEquals("0%", HuBrightness.label(0))
        assertEquals("37%", HuBrightness.label(37))
        assertEquals("100%", HuBrightness.label(100))
        assertEquals("100%", HuBrightness.label(150))
        assertEquals("0%", HuBrightness.label(-5))
    }

    @Test
    fun backlightPillCoversZeroToHundred() {
        val s = BrightnessSlot(min = HuBrightness.MIN)
        assertEquals(0, s.percentAt(0f, 100f))
        assertEquals(50, s.percentAt(50f, 100f))
        assertEquals(100, s.percentAt(100f, 100f))
        assertEquals(100, s.percentAt(500f, 100f))
        assertEquals(0, s.percentAt(-30f, 100f))
    }

    @Test
    fun dimPillIsCappedAtNinetyAndCanBeOff() {
        val s = BrightnessSlot(min = 0, max = 90)
        assertEquals(0, s.percentAt(0f, 100f))
        assertEquals(45, s.percentAt(50f, 100f))
        assertEquals("правый край — не больше 90 %", 90, s.percentAt(100f, 100f))
        assertEquals(90, s.percentAt(500f, 100f))
        assertEquals(90, s.fromProgress(150f))
        assertEquals(0, s.fromProgress(-5f))
    }

    @Test
    fun notANumberIsIgnored() {
        val s = BrightnessSlot(min = HuBrightness.MIN, actual = 40)
        assertEquals(40, s.percentAt(Float.NaN, 110f))
        assertEquals(0, s.percentAt(5f, 0f))
    }
}
