package com.evolute.evodeck.core.fullscreen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Порядок шагов «Полного экрана»: видимое — сразу, полосы — до окон, метка — раньше всего. */
class EvoFullscreenOrderTest {

    private val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        .let { File(it, "com/evolute/evodeck/core/fullscreen/EvoFullscreen.kt").readText() }

    private fun body(from: String, to: String) = src.substringAfter(from).substringBefore(to)

    private fun inOrder(text: String, vararg steps: String) {
        var at = -1
        for (s in steps) {
            val i = text.indexOf(s)
            assertTrue("нет шага: $s", i >= 0)
            assertTrue("не на месте: $s", i > at)
            at = i
        }
    }

    @Test
    fun enableShowsEvoDeckBeforeSlowSteps() {
        val on = body("private fun enable(", "private fun bringToFront(")
        inOrder(on, "putBoolean(KEY_ACTIVE, true)", "refreshWindows()", "bringToFront(app)", "enablePolicy(", "setSystemBars(app, adb, hide = true)")
        assertTrue("отказ прошивки возвращает окна", on.substringAfter("catch").contains("remove(KEY_ACTIVE)"))
    }

    @Test
    fun disableReturnsBarsBeforeWindowsAndPolicy() {
        val off = body("private fun disable(", "return \"полный экран EvoDeck выключен\"")
        inOrder(
            off, "remove(KEY_ACTIVE)", "setSystemBars(app, adb, hide = false)", "refreshWindows()",
            "BarsRefreshActivity.launch(app)", "readPolicy(adb)", "writePolicy(adb, wanted)", "remove(KEY_POLICY)"
        )
    }

    @Test
    fun refreshOnlyWhenEvoDeckIsOnScreen() {
        assertTrue(BarsRefreshActivity.needed(evoVisible = true, mapsHold = false))
        assertFalse("полосы держит полный экран карт", BarsRefreshActivity.needed(evoVisible = true, mapsHold = true))
        assertFalse("открыто другое приложение", BarsRefreshActivity.needed(evoVisible = false, mapsHold = false))
    }

    private fun file(path: String) = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        .let { File(it, path).readText() }

    @Test
    fun refreshScreenIsPrivateAndLeavesNoTrace() {
        val decl = file("AndroidManifest.xml").substringAfter(".core.fullscreen.BarsRefreshActivity\"").substringBefore("/>")
        for (a in listOf("exported=\"false\"", "noHistory=\"true\"", "excludeFromRecents=\"true\"")) {
            assertTrue(a, decl.contains("android:$a"))
        }
        val code = file("java/com/evolute/evodeck/core/fullscreen/BarsRefreshActivity.kt")
        assertTrue("сам не рисует чёрных полос", code.contains("statusBarColor = Color.TRANSPARENT"))
        assertTrue(code.contains("navigationBarColor = Color.TRANSPARENT"))
        // Перед запуском — ещё раз: ушли из EvoDeck или включили снова.
        inOrder(code.substringAfter("fun launch("), "EvoFullscreen.barsWanted(app) || !EvoFullscreen.visible", "startActivity(")
    }

    @Test
    fun togglesDoNotInterleave() {
        assertTrue(src.substringBefore("fun set(adb: Adb").trimEnd().endsWith("@Synchronized"))
        val on = body("private fun enable(", "private fun bringToFront(")
        inOrder(on, "setSystemBars(app, adb, hide = true)", "BarHide.RENEW_MS", "if (bars && !barsWanted(app)) BarHide.request(app)")
        val tick = file("java/com/evolute/evodeck/core/fullscreen/BarHide.kt").substringAfter("private fun tick(")
        inOrder(tick, "synchronized(this)", "EvoFullscreen.barsWanted(app)", "ok = set(app, want)")
    }

    /** Загрузка: EvoDeck поверх автозапуска не выводим, метку при отказе не снимаем, выключенное не трогаем. */
    @Test
    fun bootRestoresWithoutOpeningEvoDeck() {
        val r = body("fun restore(adb: Adb", "private fun readPolicy(")
        inOrder(r, "if (!isEnabled(app)) return null", "putBoolean(KEY_ACTIVE, true)", "enablePolicy(")
        for (w in listOf("bringToFront", "remove(KEY_ACTIVE)", "startActivity", "setSystemBars")) assertFalse(w, r.contains(w))
        assertTrue(src.substringBefore("fun restore(adb: Adb").trimEnd().endsWith("@Synchronized"))
        val boot = file("java/com/evolute/evodeck/api/BootReceiver.kt")
        assertTrue(boot.contains("if (f.id == EvoFullscreen.FEATURE_ID) EvoFullscreen.restore("))
    }

    /** Экран погашен — полосами не занимаемся: ни продления, ни возврата, пока он не зажжётся. */
    @Test
    fun barsWaitForTheScreen() {
        val tick = file("java/com/evolute/evodeck/core/fullscreen/BarHide.kt").substringAfter("private fun tick(")
        inOrder(tick, "if (!PowerGate.screenOnFlow.value) return resumeWithScreen(app)", "EvoFullscreen.barsWanted(app)", "set(app, want)")
    }
}
