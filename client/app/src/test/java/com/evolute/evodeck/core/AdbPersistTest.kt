package com.evolute.evodeck.core

import com.evolute.evodeck.api.AdbEarly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Самовосстановление ADB: право берётся при первой живой сессии, отказ DoIP понятен по журналу. */
class AdbPersistTest {

    @Test
    fun worksOnlyWhenSomethingIsMissing() {
        assertTrue("чистая установка", AdbPersist.due(granted = false, portReady = false, lastTryAt = 0, now = 5))
        assertTrue("порт не закреплён", AdbPersist.due(granted = true, portReady = false, lastTryAt = 0, now = 5))
        assertFalse("всё есть", AdbPersist.due(granted = true, portReady = true, lastTryAt = 0, now = 5))
        val t = AdbPersist.RETRY_MS
        assertFalse("не чаще раза в минуту", AdbPersist.due(false, false, lastTryAt = 100, now = 100 + t - 1))
        assertTrue(AdbPersist.due(false, false, lastTryAt = 100, now = 100 + t))
    }

    @Test
    fun grantGoesThroughShellDomainWithTimeout() {
        val c = AdbPersist.grantCommand("com.evolute.evodeck", 0)
        assertTrue(c, c.contains("grant --user 0 com.evolute.evodeck android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue("под Enforcing из su команда зависает", c.contains("runcon u:r:shell:s0") && c.contains("timeout -s KILL"))
        assertFalse("SELinux не трогаем", c.contains("setenforce"))
    }

    @Test
    fun portIsConfirmedByReadback() {
        assertTrue(AdbPersist.portReady("port=5555\n"))
        assertFalse(AdbPersist.portReady("port=\n"))
        assertFalse(AdbPersist.portReady("port=55555\n"))
        assertFalse(AdbPersist.portReady(""))
    }

    /** Право берут все, у кого появилась живая сессия, а не только загрузка и «Настройки EvoDeck». */
    @Test
    fun everyLiveSessionPersistsAdb() {
        fun src(p: String) = listOf(File("src/main/java/com/evolute/evodeck/$p"), File("app/src/main/java/com/evolute/evodeck/$p"))
            .first { it.isFile }.readText()
        val ensure = src("core/AdbShell.kt").substringAfter("fun ensureAdb(").substringBefore("private fun persisted(")
        assertEquals("все три успешных выхода", 3, Regex("return persisted\\(").findAll(ensure).count())
        assertFalse(ensure.contains("return promoteRoot("))
        assertTrue(src("core/keep/FeatureKeeper.kt").contains("AdbPersist.ensure("))
        assertTrue(src("api/BootReceiver.kt").contains("AdbPersist.catchUp("))
        assertTrue(src("ui/home/HomeActivity.kt").substringAfter("override fun onResume(").contains("AdbPersist.catchUp("))
        assertTrue(src("DashboardActivity.kt").substringAfter("override fun onResume(").contains("AdbPersist.catchUp("))
        assertTrue(AdbEarly.persistNeeded(unlocked = true, canWrite = false))
        assertFalse(AdbEarly.persistNeeded(unlocked = false, canWrite = false))
        assertFalse(AdbEarly.persistNeeded(unlocked = true, canWrite = true))
    }

    @Test
    fun doipSummaryKeepsReasonsAndDropsVin() {
        val s = DoipTrace.summary(
            listOf(
                "=> 127.0.0.1:13400", "  failed to connect to /127.0.0.1 (port 13400)",
                "=> 192.168.69.4:13400", "  target 0x0300 (VIN LGLFA3CE0PA000001)", "  routing activation 0x10",
                "  session -> 50030032", "  security access FAILED (no seed)",
                "=> 172.16.1.3:13400"
            )
        )
        assertEquals(
            "127.0.0.1: failed to connect to /127.0.0.1 (port 13400); 192.168.69.4: security access FAILED (no seed); 172.16.1.3: нет ответа", s
        )
        assertFalse(s.contains("LGLFA") || s.contains("5003"))
        assertTrue(DoipTrace.summary(emptyList()).contains("не запускалась"))
    }

    @Test
    fun failTextTellsWhatToDo() {
        assertTrue(DoipTrace.failText(canWrite = false).contains("Отладка по USB"))
        assertFalse(DoipTrace.failText(canWrite = true).contains("Отладка по USB"))
        val open = DoipTrace.failText(canWrite = false, listening = true)
        assertTrue("порт открыт — отладка уже включена", open.contains("Разрешить отладку") && !open.contains("Отладка по USB"))
    }
}
