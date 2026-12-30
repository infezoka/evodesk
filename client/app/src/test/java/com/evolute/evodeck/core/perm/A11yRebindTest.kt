package com.evolute.evodeck.core.perm

import com.evolute.evodeck.core.perm.A11yRebind.Action
import com.evolute.evodeck.core.perm.A11yRebind.History
import com.evolute.evodeck.core.perm.A11yRebind.Local
import com.evolute.evodeck.core.perm.A11yRebind.Sys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class A11yRebindTest {

    private val pkg = "com.evolute.evodeck"
    private val cls = "com.evolute.evodeck.core.navi.NaviAccessibilityService"
    private val us = "$pkg/$cls"
    private val stock = "com.core.system.service/com.ts.car.scene.WindowMonitorService"

    /** Формат AccessibilityUserState.dump() из AOSP 11; снимка с F515 пока нет. */
    private fun dump(bound: List<String>, enabled: List<String>, binding: List<String> = emptyList(), crashed: List<String> = emptyList(), user: Int = 0) =
        "ACCESSIBILITY MANAGER (dumpsys accessibility)\n\nUser state[\n     attributes:{id=$user, touchExplorationEnabled=false, installedServiceCount=3}\n" +
            "     shortcut key:{}\n     button:{}\n     button target:{null}\n     Bound services:{" +
            bound.joinToString(", \n                     ") { "Service[label=$it, feedbackType[FEEDBACK_GENERIC], capabilities=1, eventTypes=TYPE_WINDOW_STATE_CHANGED, notificationTimeout=200, requestA11yBtn=false]" } +
            "}\n     Enabled services:{${enabled.joinToString(", ") { "{$it}" }}}\n     Binding services:{${binding.joinToString(", ") { "{$it}" }}}\n" +
            "     Crashed services:{${crashed.joinToString(", ") { "{$it}" }}}]\n\n"

    private fun parse(d: String) = A11yRebind.parse(d, pkg, cls, "EvoDeck", 0)

    @Test
    fun readsStateFromDumpsys() {
        val both = listOf(stock, us)
        assertEquals(Sys.BOUND, parse(dump(listOf("Монитор окон", "EvoDeck"), both)))
        assertEquals("чужая привязана, наша нет", Sys.NOT_BOUND, parse(dump(listOf("Монитор окон"), both)))
        assertEquals(Sys.CRASHED, parse(dump(listOf("Монитор окон"), both, crashed = listOf(us))))
        assertEquals("упала, хотя ещё числится привязанной", Sys.CRASHED, parse(dump(listOf("EvoDeck"), both, crashed = listOf(us))))
        assertEquals(Sys.BINDING, parse(dump(listOf("Монитор окон"), both, binding = listOf(us))))
        assertEquals(Sys.NOT_ENABLED, parse(dump(listOf("Монитор окон"), listOf(stock))))
        assertEquals("упала чужая", Sys.BOUND, parse(dump(listOf("EvoDeck"), both, crashed = listOf(stock))))
        assertEquals("похожая подпись", Sys.NOT_BOUND, parse(dump(listOf("EvoDeck Lite"), both)))
        assertEquals("короткая форма", Sys.BOUND, parse(dump(listOf("EvoDeck"), listOf("$pkg/.core.navi.NaviAccessibilityService"))))
    }

    @Test
    fun foreignFormatIsUnknown() {
        assertEquals(Sys.UNKNOWN, parse(""))
        assertEquals(Sys.UNKNOWN, parse("Can't find service: accessibility"))
        assertEquals(Sys.UNKNOWN, parse("     attributes:{id=0, x}\n     Bound services:{"))
        // Чужой пользователь не смешивается с нашим.
        assertEquals(Sys.NOT_BOUND, parse(dump(emptyList(), listOf(us)) + dump(listOf("EvoDeck"), listOf(us), user = 10)))
        assertEquals(Sys.UNKNOWN, parse(dump(listOf("EvoDeck"), listOf(us), user = 10)))
    }

    @Test
    fun decision() {
        for (s in Sys.values()) assertEquals("здоровую не трогаем: $s", Action.NONE, A11yRebind.decide(Local.OK, s, true, 9))
        assertEquals("слепая переключается и при Bound", Action.REBIND, A11yRebind.decide(Local.BLIND, Sys.BOUND, false, 0))
        assertEquals(Action.REBIND, A11yRebind.decide(Local.OFF, Sys.CRASHED, false, 0))
        assertEquals(Action.REBIND, A11yRebind.decide(Local.OFF, Sys.NOT_BOUND, false, 0))
        assertEquals("формат не разобран, но службы в процессе нет", Action.REBIND, A11yRebind.decide(Local.OFF, Sys.UNKNOWN, false, 0))
        assertEquals("выключил пользователь", Action.HINT, A11yRebind.decide(Local.OFF, Sys.NOT_ENABLED, false, 9))
        assertEquals("убрали мы и не вернули", Action.RESTORE, A11yRebind.decide(Local.OFF, Sys.NOT_ENABLED, true, 0))
        assertEquals(Action.WAIT, A11yRebind.decide(Local.OFF, Sys.BINDING, false, A11yRebind.WAIT_BINDING - 1))
        assertEquals("вечная привязка", Action.REBIND, A11yRebind.decide(Local.OFF, Sys.BINDING, false, A11yRebind.WAIT_BINDING))
        assertEquals(Action.WAIT, A11yRebind.decide(Local.OFF, Sys.BOUND, false, 0))
        assertEquals(Action.REBIND, A11yRebind.decide(Local.OFF, Sys.BOUND, false, A11yRebind.WAIT_BOUND))
    }

    @Test
    fun rateLimit() {
        var h = History("", 0, 0)
        var now = 5_000L
        assertTrue("первый раз сразу после загрузки", h.allowed("7/149", now))
        repeat(History.MAX) {
            assertTrue(h.allowed("7/149", now))
            h = h.next("7/149", now)
            assertFalse(h.allowed("7/149", now + History.MIN_MS - 1))
            now += History.MIN_MS
        }
        assertFalse("за загрузку не больше ${History.MAX}", h.allowed("7/149", now + 100 * History.MIN_MS))
        assertTrue("обновление APK", h.allowed("7/150", now))
        assertTrue("перезагрузка", h.allowed("8/149", 1_000))
        assertEquals(1, h.next("8/149", 1_000).count)
    }

    /** Настройки машины: список в [live]; [hang] — `settings put` применяется, но убит по сроку. */
    private inner class Car(var live: String, val hang: Boolean = false, var enabled: String = "1") {
        val cmds = ArrayList<String>()
        val history = ArrayList<String>()
        val marks = ArrayList<Boolean>()
        var readable = true
        val run: (String) -> Pair<Int, String> = { c ->
            cmds += c
            when {
                c == "settings get secure ${A11yRebind.KEY}" -> if (readable) 0 to live.ifEmpty { "null" } else 137 to ""
                c == "settings get secure accessibility_enabled" -> 0 to enabled
                c == "settings put secure accessibility_enabled 1" -> { enabled = "1"; 0 to "" }
                c == "settings delete secure ${A11yRebind.KEY}" -> { live = ""; history += live; 0 to "" }
                c.startsWith("settings put secure ${A11yRebind.KEY} '") -> {
                    live = c.substringAfter('\'').substringBefore('\'')
                    history += live
                    if (hang) 137 to "" else 0 to ""
                }
                else -> error("лишняя команда: $c")
            }
        }
        fun rebind(pause: (Long) -> Unit = {}) = A11yRebind.rebind(pkg, cls, pause, { marks += it }, run)
    }

    @Test
    fun togglesOnlyOurEntry() {
        for (hang in listOf(false, true)) {
            val car = Car("$stock:$us:x.y/.Reader", hang)
            assertEquals(SelfGrant.Outcome.GRANTED, car.rebind().outcome)
            assertEquals(listOf("$stock:x.y/.Reader", "$stock:x.y/.Reader:$us"), car.history)
            assertEquals("метка вокруг переключения", listOf(true, false), car.marks)
        }
        val alone = Car(us, enabled = "0")
        assertEquals(SelfGrant.Outcome.GRANTED, alone.rebind().outcome)
        assertEquals(listOf("", us), alone.history)
        assertTrue("пустое значение не пишем", alone.cmds.none { it.endsWith("''") })
        assertEquals("1", alone.enabled)
        val short = Car("$pkg/.core.navi.NaviAccessibilityService:$stock")
        short.rebind()
        assertEquals("$stock:$us", short.live)
    }

    /** Кто-то включил свою службу, пока нашей не было в списке. */
    @Test
    fun concurrentChangeSurvives() {
        val car = Car("$stock:$us")
        car.rebind { if (it == A11yRebind.OFF_MS) car.live += ":new.app/new.app.Svc" }
        assertEquals("$stock:new.app/new.app.Svc:$us", car.live)
    }

    @Test
    fun unreadableOrStrangeListIsNotWritten() {
        val blind = Car("$stock:$us").apply { readable = false }
        assertEquals(SelfGrant.Outcome.UNCONFIRMED, blind.rebind().outcome)
        val noise = Car("Exception occurred while executing 'get'")
        assertEquals(SelfGrant.Outcome.UNCONFIRMED, noise.rebind().outcome)
        val off = Car(stock)
        assertEquals("выключенную не включаем", SelfGrant.Outcome.SKIPPED, off.rebind().outcome)
        for (c in listOf(blind, noise, off)) {
            assertTrue(c.history.isEmpty())
            assertTrue(c.marks.isEmpty())
        }
    }

    /** Команды A11yRebind голые: домен и срок им даёт только sh() → PermExec.wrap. */
    @Test
    fun commandsRunThroughSelfGrantShell() {
        val src = listOf("src/main/java", "app/src/main/java").map { java.io.File(it, "com/evolute/evodeck/core/perm/SelfGrant.kt") }.first { it.isFile }.readText()
        assertTrue("A11yRebind.restore(pkg, cls, null, pause, mark) { sh(adb, it) }" in src)
        assertTrue("A11yRebind.rebind(pkg, cls, pause, mark) { sh(adb, it) }" in src)
        assertTrue("adb.shell(PermExec.wrap(cmd, 8))" in src)
    }

    /** Связь пропала после «выкл»: пишем прежний список, а не подтвердилось — метка остаётся, следующий проход вернёт запись. */
    @Test
    fun brokenMiddleIsRecoverable() {
        val car = Car("$stock:$us")
        val step = car.rebind { car.readable = false }
        assertEquals(SelfGrant.Outcome.FAILED, step.outcome)
        assertEquals(listOf(true), car.marks)
        assertEquals("прежний список возвращён вслепую", "$stock:$us", car.live)

        val lost = Car(stock)
        val back = A11yRebind.restore(pkg, cls, null, {}, { lost.marks += it }, lost.run)
        assertEquals(SelfGrant.Outcome.GRANTED, back.outcome)
        assertEquals("$stock:$us", lost.live)
        assertEquals(listOf(false), lost.marks)
        val dark = Car(stock).apply { readable = false }
        assertEquals(SelfGrant.Outcome.UNCONFIRMED, A11yRebind.restore(pkg, cls, null, {}, {}, dark.run).outcome)
        assertTrue(dark.history.isEmpty())
    }
}
