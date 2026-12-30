package com.evolute.evodeck.core.climate

import com.evolute.evodeck.core.PosixShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Файлы прежнего демона после перезагрузки: 26.12.2026 `hvacd.version`=8 и `fan=…` лежали без процесса. */
class HvacLeftoversTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val root: File get() = tmp.root

    @Before
    fun setUp() {
        File(root, "proc/100").mkdirs()
        File(root, "proc/100/cmdline").writeText("/system/bin/sh\u0000-c\u0000grep EvoHvac[D]aemon [E]voHvacDaemon")
        File(root, "data").mkdirs()
    }

    /** Та же строка, что уходит в adb, но с подставными /proc и каталогом EvoDeck. */
    private fun run(cmd: String): String {
        val dir = HvacDaemon.VERSION.substringBeforeLast('/')
        val at = PosixShell.path(root)
        return PosixShell.eval(root, cmd.replace(dir, "$at/data").replace("/proc/", "$at/proc/")).out
    }

    private fun file(path: String) = File(root, "data/" + path.substringAfterLast('/'))
    private fun daemonUp() {
        File(root, "proc/200").mkdirs()
        File(root, "proc/200/cmdline").writeText("app_process\u0000/system/bin\u0000EvoHvacDaemon\u0000")
    }

    @Test
    fun verdicts() {
        fun v(version: String, alive: Boolean) = HvacLeftovers.verdict(HvacLeftovers.Found(version, alive))
        assertEquals("файл без процесса — не старый демон", HvacLeftovers.Verdict.DEAD, v("8", false))
        assertEquals("и своя версия без процесса — тоже", HvacLeftovers.Verdict.DEAD, v(HvacDaemon.DAEMON_VERSION, false))
        assertEquals(HvacLeftovers.Verdict.OLD, v("8", true))
        assertEquals(HvacLeftovers.Verdict.OLD, v("", true))
        assertEquals(HvacLeftovers.Verdict.OK, v(HvacDaemon.DAEMON_VERSION, true))
        assertNull("обрыв ADB — не решаем", HvacLeftovers.parse("8\n"))
        assertNull(HvacLeftovers.parse(""))
    }

    @Test
    fun deadDaemonFilesAreIgnoredAndRemoved() {
        PosixShell.require()
        file(HvacDaemon.VERSION).writeText("8\n")
        file(CarPropTransport.STATE).writeText("fan=5\n")
        file("hvacd.pid").writeText("123")
        file("hvac.token").writeText("t")
        assertEquals(HvacLeftovers.Found("8", false), HvacLeftovers.parse(run(HvacLeftovers.probeCommand())))
        assertNull("уровень от прошлой поездки не берём", HvacState.fan(run(HvacLeftovers.stateCommand())))
        run(HvacLeftovers.cleanCommand())
        assertFalse(file(HvacDaemon.VERSION).exists() || file(CarPropTransport.STATE).exists())
        assertTrue("замок и токен не трогаем", file("hvacd.pid").exists() && file("hvac.token").exists())
        assertEquals(HvacLeftovers.Found("", false), HvacLeftovers.parse(run(HvacLeftovers.probeCommand())))
    }

    @Test
    fun liveDaemonKeepsItsFiles() {
        PosixShell.require()
        daemonUp()
        file(HvacDaemon.VERSION).writeText("9\n")
        file(CarPropTransport.STATE).writeText("fan=5\n")
        assertEquals(HvacLeftovers.Found("9", true), HvacLeftovers.parse(run(HvacLeftovers.probeCommand())))
        assertEquals(5, HvacState.fan(run(HvacLeftovers.stateCommand())))
        run(HvacLeftovers.cleanCommand())
        assertTrue(file(HvacDaemon.VERSION).exists() && file(CarPropTransport.STATE).exists())
    }

    /** Уборка при закрытой записи ничего не запускает и окон SELinux не открывает; прогрев версию проверяет. */
    @Test
    fun sweepNeverStartsAnything() {
        val src = listOf(
            File("src/main/java/com/evolute/evodeck/core/climate/HvacDaemon.kt"),
            File("app/src/main/java/com/evolute/evodeck/core/climate/HvacDaemon.kt")
        ).first { it.exists() }.readText()
        val sweep = src.substringAfter("fun sweepOld() {").substringBefore("private fun probe(") +
            src.substringAfter("private fun stopOld(").substringBefore("/** Освободить TCP/ADB")
        for (bad in listOf("restart", "launchAndWait", "SelinuxWindow", "permissiveRetry", "stageOnce", "send(")) {
            assertFalse(bad, sweep.contains(bad))
        }
        val ensure = src.substringAfter("fun ensureRunning(): Boolean {").substringBefore("fun autoStatus")
        assertTrue("версия — до «демон жив»", ensure.indexOf("probe(a)") in 0 until ensure.indexOf("if (alive(a)) return true"))
        assertTrue(ensure.contains("if (versionChecked && tcp(\"g\") is Wire.Reply) return true"))
    }
}
