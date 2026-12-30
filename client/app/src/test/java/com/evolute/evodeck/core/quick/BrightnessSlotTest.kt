package com.evolute.evodeck.core.quick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Регуляторы яркости на карточке «Быстрые тумблеры»: приборка и ГУ. */
class BrightnessSlotTest {

    @Test
    fun percentFromTouchRespectsRange() {
        val gu = BrightnessSlot()
        assertEquals(0, gu.percentAt(0f, 120f))
        assertEquals(50, gu.percentAt(60f, 120f))
        assertEquals(100, gu.percentAt(120f, 120f))
        assertEquals("палец ушёл за край", 100, gu.percentAt(500f, 120f))
        assertEquals(0, gu.percentAt(-30f, 120f))
        val cluster = BrightnessSlot(min = 10)
        assertEquals("приборка не гаснет", 10, cluster.percentAt(-30f, 120f))
        assertEquals(55, cluster.percentAt(60f, 120f))
        assertEquals("ширина ещё не известна", 10, cluster.percentAt(5f, 0f))
    }

    @Test
    fun unknownUntilRead() {
        val s = BrightnessSlot()
        assertNull(s.shown)
        assertEquals(0f, s.fraction, 0.001f)
        assertEquals(70, s.read(70).shown)
        // Неудачное чтение не стирает известное.
        assertEquals(70, s.read(70).read(null).shown)
    }

    @Test
    fun dragShowsDraftAndCancelReturns() {
        val s = BrightnessSlot(actual = 40).drag(80)
        assertEquals(80, s.shown)
        assertFalse(s.busy)
        assertEquals("чтение под пальцем не дёргает плашку", 80, s.read(45).shown)
        assertEquals(40, s.cancel().shown)
    }

    @Test
    fun latestChoiceWinsOverLateAnswer() {
        var s = BrightnessSlot(actual = 100).commit(50)
        assertEquals(50, s.writing)
        s = s.commit(30).commit(20)
        assertEquals("пишется первое, в очереди последнее", 50 to 20, s.writing to s.queued)
        s = s.finished(BrightnessWrite(50, null))
        assertEquals(20, s.writing)
        assertEquals("ответ на 50 не возвращает плашку назад", 20, s.shown)
        s = s.finished(BrightnessWrite(20, null))
        assertFalse(s.busy)
        assertEquals(20, s.shown)
        assertNull(s.error)
    }

    @Test
    fun failureReturnsToActualAndKeepsMessage() {
        var s = BrightnessSlot(actual = 60).commit(10).finished(BrightnessWrite(null, "ГУ: нет ADB"))
        assertEquals(60, s.shown)
        assertEquals("ГУ: нет ADB", s.error)
        // Чтение ошибку не стирает, новая попытка — стирает.
        s = s.read(60)
        assertEquals("ГУ: нет ADB", s.error)
        assertNull(s.commit(20).error)
    }

    @Test
    fun confirmByReadback() {
        assertEquals(BrightnessWrite(50, null), BrightnessWrite.confirm("ГУ", 50, 50))
        assertEquals(BrightnessWrite(51, null), BrightnessWrite.confirm("ГУ", 50, 51, tolerance = 1))
        val refused = BrightnessWrite.confirm("Приборка", 50, 100)
        assertEquals(100, refused.percent)
        assertTrue(refused.error!!.contains("осталось 100%"))
        val silent = BrightnessWrite.confirm("Приборка", 50, null)
        assertEquals(50, silent.percent)
        assertTrue(silent.error!!.contains("не подтверждено"))
    }

    @Test
    fun systemScaleRoundTripWithinTolerance() {
        for (p in 0..100) {
            val back = QuickToggles.toPercent(QuickToggles.fromPercent(p))
            assertNull("$p -> $back", BrightnessWrite.confirm("ГУ", p, back, tolerance = 1).error)
        }
    }
}
