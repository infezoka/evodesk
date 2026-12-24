package com.evolute.evodeck.core.autostart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutostartPlanTest {

    @Test
    fun factoryDumpsAreCleanedOncePerBootAndNotAtStart() {
        val due = com.evolute.evodeck.core.LogFixPlan::cleanDue
        assertEquals(false, due(false, 60_000L))
        assertEquals(true, due(false, 600_000L))
        assertEquals(false, due(true, 900_000L))
    }

    @Test
    fun ownPackageIsSkippedAndOrderKept() {
        assertEquals(listOf("b", "a"), Autostart.plan(listOf("b", "own", "a"), "own"))
        assertTrue(Autostart.plan(listOf("own"), "own").isEmpty())
        assertEquals(Autostart.MAX, Autostart.plan((1..20).map { "p$it" }, "own").size)
    }

    @Test
    fun journalTexts() {
        assertEquals("0 (список пуст)", Autostart.describe(emptyList()))
        assertEquals("2: a, b", Autostart.describe(listOf("a", "b")))
        val ok = Autostart.Result("a", true, "")
        val bad = Autostart.Result("c", false, "нет экрана запуска")
        assertEquals("Запущено 1 из 1", Autostart.summary(listOf(ok)))
        assertEquals("Запущено 1 из 2; не вышло: c", Autostart.summary(listOf(ok, bad)))
    }

    @Test
    fun startCommandWorksThroughBinderWrapper() {
        val cmd = "am start " + Autostart.startArgs("ru.app/ru.app.Main\$Inner")
        assertTrue(cmd, cmd.endsWith("-n 'ru.app/ru.app.Main\$Inner'"))
        val line = com.evolute.evodeck.core.BinderCmd.line(cmd)
        assertTrue(line, line.contains("runcon u:r:shell:s0"))
        assertTrue(line, line.contains("cmd activity start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER"))
        // Уже открытое приложение подняли — успех.
        assertTrue(SelfLaunch.amStartOk(0, "Starting: Intent { }\nWarning: Activity not started, its current task has been brought to the front"))
    }
}
