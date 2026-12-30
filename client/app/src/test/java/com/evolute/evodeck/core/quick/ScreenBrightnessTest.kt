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

    /** В быстрых тумблерах два регулятора: приборка и затемнение экрана ГУ (0…90 %). */
    @Test
    fun quickTogglesHaveClusterAndCappedDimWithoutSecondDim() {
        val w = src("ui/home/QuickTogglesWidget.kt")
        assertEquals(2, Regex("(?m)^ +BrightnessPill\\($").findAll(w).count())
        assertTrue("затемнение использует ScreenDim", "ScreenDim.apply(" in w && "ScreenDim.off(" in w)
        assertTrue("потолок затемнения из ScreenDim", "ScreenDim.MAX_PERCENT" in w)
        assertTrue("иконка луны", "LineIcons.moon" in w)
        assertTrue("плашки яркости ГУ в тумблерах нет", "\"ГУ\"" !in w && "HuBrightness" !in w)
        for (gone in listOf("SliderRow", "sideBySide")) assertTrue(gone, gone !in w)
    }

    private fun panel(level: String?, direct: String?, on: String?) =
        ScreenBrightness.parsePanel(level, direct, on).let { it.percent to it.on }

    @Test
    fun panelIsReadFromAdapter() {
        assertEquals(45 to true, panel("45", "45", "1"))
        assertEquals(100 to true, panel("100", "100", "true"))
        assertEquals("ноль подтверждён службой питания", 0 to true, panel("0", "0", "1"))
        assertEquals("погашена при обычном уровне", 45 to false, panel("45", "45", "0"))
        assertEquals("штатные настройки молчат — уровень от службы питания", 30 to true, panel(null, "30", "1"))
        assertEquals("они её потеряли — их ноль не в счёт", 30 to true, panel("0", "30", "1"))
    }

    /** Без службы питания адаптер отдаёт 0, −1 и «выключена»; незнакомый ключ — `SeresError:…`. Это «не прочитано». */
    @Test
    fun stubAnswersAreNotReadings() {
        assertEquals(null to null, panel("0", "-1", "0"))
        assertEquals("уровень есть, выключателю верить нечем", 45 to null, panel("45", "-1", "0"))
        assertEquals(null to null, panel("0", "SeresError:adapter not support", "SeresError:adapter not support"))
        assertEquals(45 to null, panel("45", null, "SeresError:adapter not support"))
        assertEquals(null to null, panel(null, null, null))
        assertEquals(null to null, panel("", "", ""))
        assertEquals(
            "ID_SETTING_LIGHT_IVI=0, ID_DISPLAY_BRT=SeresError:server not connected, ID_DISPLAY_SWITCH=нет ответа",
            ScreenBrightness.parsePanel(" 0\n", "SeresError:server not connected", null).raw
        )
    }

    /** Ответ адаптера не ограничен по времени: пакет логов его не ждёт, а прочитанное до срока остаётся. */
    @Test
    fun silentAdapterDoesNotHoldBundle() {
        val stop = java.util.concurrent.CountDownLatch(1)
        try {
            val started = System.nanoTime()
            val p = ScreenBrightness.readPanel(1_000L) { if (it == "ID_SETTING_LIGHT_IVI") "45" else { stop.await(); "1" } }
            assertTrue((System.nanoTime() - started) / 1_000_000 < 20_000)
            assertEquals(45, p.percent)
            assertNull(p.on)
            assertEquals("ID_SETTING_LIGHT_IVI=45, ID_DISPLAY_BRT=нет ответа, ID_DISPLAY_SWITCH=нет ответа; срок 1 с вышел", p.raw)
        } finally {
            stop.countDown()
        }
        val broken = ScreenBrightness.readPanel(20_000L) { if (it == "ID_DISPLAY_SWITCH") error("binder") else "45" }
        assertEquals("ошибка одного ключа остальных не отменяет", 45 to null, broken.percent to broken.on)
    }

    /** Диагностика только читает: выключатель подсветки не пишет никто. */
    @Test
    fun panelIsNeverWritten() {
        val code = src("core/quick/ScreenBrightness.kt")
        assertEquals("запись одна — уровень", 1, Regex("PlatformAdapterClient\\.set\\(").findAll(code).count())
        assertTrue(code.contains("PlatformAdapterClient.set(ctx, KEY_IVI, target.toString())"))
        for (k in listOf("ID_DISPLAY_SWITCH", "ID_DISPLAY_BRT")) assertTrue(k, k !in src("core/compat/WriteGate.kt"))
    }
}
