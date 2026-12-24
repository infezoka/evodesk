package com.evolute.evodeck.core.quick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Разбор ответа адаптера `ID_SETTING_LIGHT_IVI` (яркость ГУ, 0..100). */
class ScreenBrightnessTest {

    @Test
    fun parsesAdapterPercentWithinRange() {
        assertEquals(0, ScreenBrightness.parsePercent("0"))
        assertEquals(55, ScreenBrightness.parsePercent(" 55 "))
        assertEquals(100, ScreenBrightness.parsePercent("100"))
    }

    @Test
    fun rejectsInvalidOrOutOfRange() {
        assertNull(ScreenBrightness.parsePercent(null))
        assertNull(ScreenBrightness.parsePercent(""))
        assertNull(ScreenBrightness.parsePercent("-1"))
        assertNull(ScreenBrightness.parsePercent("101"))
        assertNull(ScreenBrightness.parsePercent("abc"))
    }

    /** Адаптер отдаёт старое значение сразу после записи: ждём новое, но не бесконечно. */
    @Test
    fun settleWaitsForNewValueAndGivesUp() {
        val answers = ArrayDeque(listOf<Int?>(100, null, 27, 27))
        var waited = 0L
        assertEquals(27, ScreenBrightness.settle(27, { waited += it }) { answers.removeFirst() })
        assertEquals("после совпадения не ждём", 300L, waited)
        var reads = 0
        assertEquals("не принято — отдаём фактическое", 100, ScreenBrightness.settle(27, {}) { reads++; 100 })
        assertEquals(4, reads)
        assertNull(ScreenBrightness.settle(27, {}) { null })
    }

    /** Значения с машины 25.12.2026 00:28: каждая запись подтверждена чтением. */
    @Test
    fun valuesConfirmedOnTheCarStayConfirmed() {
        for (p in listOf(27, 59, 71, 30, 25, 70, 19, 58, 90, 25)) {
            val back = ScreenBrightness.settle(p, {}) { ScreenBrightness.parsePercent("$p") }
            assertEquals(BrightnessWrite(p, null), BrightnessWrite.confirm("ГУ", p, back, tolerance = 1))
        }
    }

    private fun src(path: String) = listOf(File("src/main/java/com/evolute/evodeck/$path"),
        File("app/src/main/java/com/evolute/evodeck/$path")).first { it.exists() }.readText()

    /** Основной путь — ключ адаптера: удалась запись — ни ADB, ни `Settings.System` не трогаем. */
    @Test
    fun adapterGoesFirstWithoutAdb() {
        assertEquals("ID_SETTING_LIGHT_IVI", ScreenBrightness.KEY_IVI)
        val apply = src("core/quick/ScreenBrightness.kt").substringAfter("fun apply(").substringBefore("private fun isAuto(")
        val early = apply.substringBefore("return viaAdapter")
        assertTrue(early.contains("writeAdapter(app, target)") && early.contains("disableAutoDirect(app)"))
        assertTrue("ADB до адаптера", "writeAdb(" !in early && "ensureAdb" !in early && "writeDirect(" !in early)
    }

    /** Один экран — один регулятор: чёрного слоя в быстрых тумблерах нет, плашек яркости две. */
    @Test
    fun quickTogglesHaveTwoBrightnessPillsAndNoOverlayDim() {
        val w = src("ui/home/QuickTogglesWidget.kt")
        assertEquals(2, Regex("(?m)^ +BrightnessPill\\($").findAll(w).count())
        for (gone in listOf("ScreenDim", "moonIcon", "SliderRow", "sideBySide")) assertTrue(gone, gone !in w)
    }
}
