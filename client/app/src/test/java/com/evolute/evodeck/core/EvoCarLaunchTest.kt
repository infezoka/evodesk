package com.evolute.evodeck.core

import com.evolute.evodeck.core.EvoCarLaunch.End
import com.evolute.evodeck.core.EvoCarLaunch.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Запуск потока EvoCar: shell-домен без окна SELinux, окно — только запасной путь. */
class EvoCarLaunchTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val good = "EVOCAR_T t=1 0x214028c2=ERR 0x21600101=1.5"

    @Test
    fun startsFromShellDomainWithoutWindow() {
        val l = EvoCarLaunch()
        assertEquals(Path.SHELL, l.path)
        l.onStart()
        assertFalse(l.onLine(good, 1_000L))
        assertTrue("доказан через ${EvoCarLaunch.PROVEN_MS} мс", l.onLine(good, 1_000L + EvoCarLaunch.PROVEN_MS))
        assertFalse("сообщаем один раз", l.onLine(good, 9_000L))
        // Обрывы доказанного пути — перезапуск CarService или ADB: окно их не лечит.
        repeat(10) { assertFalse(l.onEnd(End.FAILED)) }
        assertEquals(Path.SHELL, l.path)
    }

    @Test
    fun windowOnlyAfterRepeatedShellFailure() {
        val l = EvoCarLaunch()
        repeat(EvoCarLaunch.SHELL_TRIES - 1) { assertFalse(l.onEnd(End.FAILED)) }
        assertEquals(Path.SHELL, l.path)
        assertTrue(l.onEnd(End.FAILED))
        assertEquals(Path.WINDOW, l.path)
        assertFalse("о переходе — один раз", l.onEnd(End.FAILED))
    }

    @Test
    fun missingRunconSwitchesAtOnceAndAdbTroubleNever() {
        val adb = EvoCarLaunch()
        repeat(20) { assertFalse(adb.onEnd(End.UNRELATED)) }
        assertEquals(Path.SHELL, adb.path)
        assertTrue(EvoCarLaunch().onEnd(End.NO_DOMAIN))
    }

    /** Без права читать stdin поток печатает строку и выходит; одни ERR — CarService ничего не дал. */
    @Test
    fun oneLineOrOnlyErrorsProveNothing() {
        val l = EvoCarLaunch()
        l.onStart()
        l.onLine(good, 0L)
        l.onEnd(End.FAILED)
        l.onStart()
        assertFalse("отсчёт — с начала сессии", l.onLine(good, 60_000L))
        assertTrue(l.onEnd(End.FAILED))

        val err = EvoCarLaunch()
        err.onStart()
        for (t in 0L..20_000L step 200L) assertFalse(err.onLine("EVOCAR_T t=1 0x214028c2=ERR 0x21600101=null", t))
        assertFalse(err.shellProven)
        assertFalse(EvoCarLaunch.hasValue("EVOCAR_STREAM pid=1 ms=200 n=3"))
    }

    @Test
    fun windowNeedIsRememberedForThisFirmwareOnly() {
        val f = File(tmp.root, "launch")
        val m = EvoCarLaunch.Memory(f, "fw1|149")
        assertFalse(m.needsWindow(1_000L))
        m.remember(1_000L)
        assertTrue(m.needsWindow(2_000L))
        m.remember(5_000L)
        assertFalse("повтор срок не продлевает", m.needsWindow(1_000L + EvoCarLaunch.KEEP_MS))
        assertFalse("другая прошивка или версия", EvoCarLaunch.Memory(f, "fw2|149").needsWindow(2_000L))
        assertFalse("срок вышел", m.needsWindow(1_000L + EvoCarLaunch.KEEP_MS))
        assertFalse("часы ушли назад", m.needsWindow(0L))
        f.writeText("мусор")
        assertFalse(m.needsWindow(2_000L))
        assertEquals(Path.WINDOW, EvoCarLaunch(startWithWindow = true).path)
    }

    /** Команда потока сама режим SELinux не меняет и в машину не пишет. */
    @Test
    fun commandNeitherTouchesSelinuxNorWrites() {
        for (w in listOf(true, false)) {
            val c = EvoCarLaunch.command("stream 200 0x21600101", inWindow = w)
            assertFalse(c, c.contains("setenforce"))
            assertFalse(c, Regex("EvoCar (set|serve)\\b").containsMatchIn(c))
        }
    }

    private fun exec(cmd: String, uid: Int, runconWorks: Boolean): String {
        PosixShell.require()
        val bin = File(tmp.root, "bin").apply { mkdirs() }
        fun stub(n: String, body: String) = File(bin, n).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        stub("id", "echo $uid")
        stub("app_process", "echo \"dom=\${DOM:-su} dex=\$CLASSPATH \$*\"; cat")
        stub("runcon", if (runconWorks) "[ \"\$1\" = ${BinderCmd.DOMAIN} ] || exit 1; shift; DOM=shell exec \"\$@\"" else "exit 1")
        val f = File(tmp.root, "x.sh").apply { writeText("PATH=${PosixShell.path(bin)}:\$PATH\necho ping | { $cmd\n}\n") }
        return PosixShell.run(f, timeoutS = 30).out.trim()
    }

    /** uid 0: домен shell, stdin доходит до EvoCar (по его концу поток завершается сам). */
    @Test
    fun rootRunsInShellDomainAndKeepsStdin() {
        val out = exec(EvoCarLaunch.command("stream 200 0x1", inWindow = false), 0, true)
        assertEquals("dom=shell dex=${EvoDex.DEX} /system/bin EvoCar stream 200 0x1\nping", out)
    }

    /** runcon не работает — EvoCar из su в Enforcing не запускаем вовсе. */
    @Test
    fun brokenRuncon() {
        assertEquals(EvoCarLaunch.NO_DOMAIN, exec(EvoCarLaunch.command("stream 200 0x1", inWindow = false), 0, false))
        assertTrue(exec(EvoCarLaunch.command("stream 200 0x1", inWindow = false), 2000, false).startsWith("dom=su dex="))
        assertTrue(exec(EvoCarLaunch.command("stream 200 0x1", inWindow = true), 0, false).startsWith("dom=su dex="))
    }

    @Test
    fun oneShotReadKeepsItsDeadline() {
        assertTrue(EvoCarLaunch.command("dump", inWindow = true, timeoutS = 25).endsWith("exec timeout -s KILL 25 app_process /system/bin EvoCar dump"))
    }

    /** Выбор пути запуска — не разрешение писать: предохранитель о нём не знает. */
    @Test
    fun launchPathDoesNotOpenWriteGate() {
        val before = com.evolute.evodeck.core.compat.WriteGate.refusal()
        val l = EvoCarLaunch()
        l.onStart()
        l.onLine(good, 0L)
        l.onLine(good, 10_000L)
        EvoCarLaunch().onEnd(End.NO_DOMAIN)
        assertEquals(before, com.evolute.evodeck.core.compat.WriteGate.refusal())
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        assertFalse(File(src, "com/evolute/evodeck/core/EvoCarLaunch.kt").readText().contains("WriteGate"))
    }
}
