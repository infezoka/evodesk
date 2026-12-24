package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Домен и срок binder-команд; выбор runcon — настоящим shell на заглушках (EVODECK_SH / Git для Windows). */
class BinderCmdTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Вывод строки [cmd] при заданном uid; [runcon] — тело заглушки runcon (null — команды нет). */
    private fun exec(cmd: String, uid: Int, runcon: String?): String {
        val sh = System.getenv("EVODECK_SH")?.takeIf { it.isNotBlank() }?.let { listOf(it) }
            ?: listOf("C:\\Program Files\\Git\\bin\\bash.exe", "C:\\Program Files (x86)\\Git\\bin\\bash.exe")
                .firstOrNull { File(it).isFile }?.let { listOf(it, "--posix") }
        assumeTrue("POSIX shell не найден (EVODECK_SH или Git для Windows)", sh != null)
        val bin = File(tmp.root, "bin").apply { mkdirs() }
        // Git Bash на Windows не понимает `C:/...` в PATH (двоеточие — разделитель):
        // превращаем в `/c/...`; Linux/macOS и WSL-пути оставляем как есть.
        val dir = bin.absolutePath.replace('\\', '/').let { p ->
            val gitBash = sh.orEmpty().any { it.endsWith("bash.exe", ignoreCase = true) }
            val m = Regex("^([A-Za-z]):/(.*)$").matchEntire(p)
            if (gitBash && m != null) "/${m.groupValues[1].lowercase()}/${m.groupValues[2]}" else p
        }
        fun stub(n: String, body: String) =
            File(bin, n).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        stub("id", "echo $uid")
        stub("cmd", "echo \"dom=\${DOM:-own} \$*\"")
        // runcon есть и в GNU coreutils: «нет команды» изображаем отказом.
        stub("runcon", runcon ?: "exit 127")
        val f = File(tmp.root, "x.sh").apply { writeText("PATH=$dir:\$PATH\n$cmd\n") }
        val p = ProcessBuilder(sh!! + f.absolutePath.replace('\\', '/')).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        return out
    }

    private val works = "echo \"\$1\" >> ${'$'}0.log; shift; DOM=shell exec \"\$@\""

    @Test
    fun rootGoesThroughShellDomain() {
        assertEquals("dom=shell package grant p x", exec(BinderCmd.line("pm grant p x"), 0, works))
    }

    /** M5: adbd от shell (uid 2000) — домен уже нужный, runcon не вызывается вовсе. */
    @Test
    fun noRunconForShellUid() {
        assertEquals("dom=own package grant p x", exec(BinderCmd.line("pm grant p x"), 2000, works))
        assertFalse("runcon не должен вызываться", File(tmp.root, "bin/runcon.log").exists())
    }

    /** runcon недоступен или отказал в домене — команда выполняется один раз без него. */
    @Test
    fun runconFailureFallsBackOnce() {
        for (broken in listOf(null, "echo 'runcon: Could not set context: Permission denied' >&2; exit 1")) {
            assertEquals("dom=own activity start -n a/b", exec(BinderCmd.line("am start -n a/b"), 0, broken))
        }
    }

    @Test
    fun wrappersAreCalledDirectlyAndBounded() {
        assertEquals("timeout -s KILL 5 \$_b cmd settings get global x", BinderCmd.part("settings get global x", 5))
        assertEquals("timeout -s KILL 8 \$_b svc wifi enable", BinderCmd.part("svc wifi enable"))
        assertEquals("timeout -s KILL 8 \$_b cmd wifi status", BinderCmd.part("cmd wifi status"))
        // Не binder: домен не меняем, проба не нужна.
        assertEquals("timeout -s KILL 8 cat /x 2>&1", BinderCmd.line("cat /x"))
        assertFalse("строка вставляется в sh -c '…'", BinderCmd.line("am x").contains('\''))
    }
}
