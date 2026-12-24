package com.evolute.evodeck.core

import com.evolute.evodeck.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Команды обрезки — настоящим POSIX shell: синтаксис и поведение отложенного скрипта
 * на заглушках вместо `pm` и `sm`. Логика перенесена из `client/sleepfix/ShellScriptTest.kt`.
 *
 * Shell берётся из `EVODECK_SH` либо из Git для Windows; если его нет, тест пропускается.
 * На машине команды исполняет mksh/toybox — это отличие проверяется только вручную.
 */
class FstrimGuardShellTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val pkg: String get() = BuildConfig.APPLICATION_ID

    private val shell: List<String>? by lazy {
        System.getenv("EVODECK_SH")?.takeIf { it.isNotBlank() }?.let { return@lazy listOf(it) }
        for (bash in listOf(
            "C:\\Program Files\\Git\\bin\\bash.exe",
            "C:\\Program Files (x86)\\Git\\bin\\bash.exe"
        )) {
            if (File(bash).isFile) return@lazy listOf(bash, "--posix")
        }
        null
    }

    private val dir: String by lazy {
        val d = File(tmp.root, "evodeck").absolutePath.replace('\\', '/')
        assumeTrue("путь без пробелов и не-ASCII нужен для подстановки в команды: $d", d.none { it == ' ' || it.code > 127 })
        d
    }

    private fun assumeShell() {
        assumeTrue("POSIX shell не найден (EVODECK_SH или Git для Windows)", shell != null)
    }

    private fun sh(script: String): String {
        val f = File(tmp.root, "cmd.sh")
        f.writeText(script)
        val proc = ProcessBuilder(shell!! + f.absolutePath.replace('\\', '/'))
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().use { it.readText() }
        assertTrue("shell не завершился", proc.waitFor(60, TimeUnit.SECONDS))
        return out
    }

    /** Служебный каталог подменяется временным, остальной текст не меняется. */
    private fun String.inTmpDir(): String = replace(FstrimGuard.BASE, dir)

    private fun file(name: String) = File(File(dir), name)

    @Test
    fun `every command is valid shell`() {
        assumeShell()
        val commands = listOf(
            FstrimGuard.cancelCommand(),
            FstrimGuard.jobStateCommand(),
            FstrimGuard.cancelAndCheckCommand(),
            FstrimGuard.probeCommand(),
            FstrimGuard.logTailCommand(),
            FstrimGuard.startCommand(1L, 1L, "boot-1", 585L, pkg),
            FstrimGuard.startCommand(1L, 1L, "boot-1", 0L, pkg, FstrimGuard.LockOwner("boot-0", 77L)),
            FstrimGuard.releaseCommand(FstrimGuard.LockOwner(null, null)),
            FstrimGuard.verifyCommand(),
            FstrimGuard.trimCommand(0L, pkg),
            FstrimGuard.trimCommand(585L, pkg)
        )
        // set -n: shell читает и разбирает команды, ничего не выполняя.
        val out = sh("set -n\n" + commands.joinToString("\n") { it.inTmpDir() } + "\n")
        assertTrue("ошибки синтаксиса: $out", out.isBlank())
    }

    @Test
    fun `lock is taken once and a stale one is released only with the matching owner`() {
        assumeShell()
        val start = FstrimGuard.startCommand(1515L, 615L, "boot-1", 585L, pkg).inTmpDir()
        val wrongOwner = FstrimGuard
            .startCommand(1515L, 615L, "boot-1", 585L, pkg, FstrimGuard.LockOwner("boot-1", 77L))
            .inTmpDir()
        val rightOwner = FstrimGuard
            .startCommand(1515L, 615L, "boot-1", 585L, pkg, FstrimGuard.LockOwner("boot-1", null))
            .inTmpDir()
        val out = sh("nohup() { :; }\n" + start + "\n" + start + "\n" + wrongOwner + "\n" + rightOwner + "\n")
        assertEquals(
            listOf("LOCK_OK", "LOCK_BUSY", "LOCK_BUSY", "LOCK_OK"),
            out.lineSequence().map { it.trim().substringBefore(' ') }.filter { it.startsWith("LOCK_") }.toList()
        )
        assertTrue(out, Regex("LOCK_OK pid=\\d+").containsMatchIn(out))
        assertEquals("boot-1", file("evo-fstrim.lock/boot").readText().trim())
        assertEquals("1515", file("evo-fstrim.lock/until").readText().trim())
        assertEquals("615", file("evo-fstrim.lock/start").readText().trim())
    }

    @Test
    fun `probe of a live owner follows the process`() {
        assumeShell()
        file("evo-fstrim.lock").mkdirs()
        val out = sh(
            """
            |sh -c 'sleep 20; : evo-fstrim' </dev/null >/dev/null 2>&1 &
            |ours=${'$'}!
            |sh -c 'sleep 20; : other' </dev/null >/dev/null 2>&1 &
            |other=${'$'}!
            |sleep 1
            |echo ${'$'}ours > $dir/evo-fstrim.lock/pid
            |${FstrimGuard.probeCommand().inTmpDir()}
            |echo "---"
            |echo ${'$'}other > $dir/evo-fstrim.lock/pid
            |${FstrimGuard.probeCommand().inTmpDir()}
            |kill ${'$'}ours ${'$'}other 2>/dev/null
            """.trimMargin()
        )
        val (ours, other) = out.split("---").map { FstrimGuard.parseProbe(it) }
        assertTrue(out, ours.lockPid != null)
        assertTrue("скрипт EvoDeck должен быть жив: $out", ours.lockOwnerAlive)
        assertFalse("чужой процесс с тем же PID не владелец: $out", other.lockOwnerAlive)
    }

    /** Скрипт обрезки без обёртки nohup: та же команда, которую получил бы `sh -c`. */
    private fun runTrim(
        delaySec: Long,
        trimRc: Int,
        installed: Boolean,
        otherPackage: Boolean = false,
        stolenLock: Boolean = false,
        sleepfix: Boolean = false
    ): String {
        val inner = FstrimGuard.trimCommand(delaySec, pkg)
            .removePrefix("nohup sh -c '")
            .substringBeforeLast("' </dev/null >/dev/null 2>&1 &")
            .inTmpDir()
        // cmd package list packages <фильтр> печатает все пакеты, где фильтр — подстрока.
        val pmOut = listOfNotNull(
            "package:$pkg".takeIf { installed },
            "package:$pkg.debug".takeIf { otherPackage },
            "package:${FstrimGuard.SLEEPFIX_PKG}".takeIf { sleepfix }
        ).joinToString("; ") { "echo \"$it\"" }.ifEmpty { ":" }
        val steal = if (stolenLock) "echo 999999 > \"$dir/evo-fstrim.lock/pid\"; " else ""
        return sh(
            """
            |sleep() { echo "sleep ${'$'}1" >> "$dir/events"; }
            |runcon() { return 1; }
            |timeout() { shift 3; "${'$'}@"; }
            |cmd() { echo "cmd ${'$'}*" >> "$dir/events"; $pmOut; }
            |sm() { echo "sm ${'$'}*" >> "$dir/events"; ${steal}echo "Trimmed on a stub"; return $trimRc; }
            |mkdir -p "$dir/evo-fstrim.lock"
            |$inner
            |echo "script-rc=${'$'}?"
            """.trimMargin()
        )
    }

    private fun events() = file("events").readLines()

    @Test
    fun `trim waits, runs and stamps success`() {
        assumeShell()
        runTrim(delaySec = 585L, trimRc = 0, installed = true)

        assertEquals(
            listOf(
                "sleep 585",
                "cmd package list packages $pkg",
                "cmd package list packages ${FstrimGuard.SLEEPFIX_PKG}",
                "sm fstrim"
            ),
            events()
        )
        val log = file("evo-fstrim.log").readLines()
        assertTrue(log.toString(), log.any { Regex("start \\d+").matches(it) })
        assertTrue(log.toString(), log.any { Regex("rc=0 \\d+").matches(it) })
        assertTrue(file("evo-fstrim.stamp").readText().trim(), Regex("\\d+").matches(file("evo-fstrim.stamp").readText().trim()))
        assertFalse("блокировка снята", file("evo-fstrim.lock").exists())
    }

    @Test
    fun `failed trim leaves no stamp but releases the lock`() {
        assumeShell()
        runTrim(delaySec = 0L, trimRc = 1, installed = true)

        assertFalse("штамп пишется только после успеха", file("evo-fstrim.stamp").exists())
        assertTrue(file("evo-fstrim.log").readLines().any { Regex("rc=1 \\d+").matches(it) })
        assertFalse("блокировка снята", file("evo-fstrim.lock").exists())
    }

    @Test
    fun `deferred trim exits without touching storage after uninstall`() {
        assumeShell()
        runTrim(delaySec = 0L, trimRc = 0, installed = false, otherPackage = true)

        assertTrue(events().toString(), events().none { it.startsWith("sm ") })
        assertTrue(file("evo-fstrim.log").readLines().any { it.contains("skip removed") })
        assertFalse(file("evo-fstrim.stamp").exists())
        assertFalse("блокировка снята", file("evo-fstrim.lock").exists())
    }

    @Test
    fun `deferred trim exits when standalone sleepfix is installed`() {
        assumeShell()
        runTrim(delaySec = 0L, trimRc = 0, installed = true, sleepfix = true)

        assertTrue("двойная обрезка: ${events()}", events().none { it.startsWith("sm ") })
        assertTrue(
            file("evo-fstrim.log").readLines().any { it.contains("skip sleepfix") }
        )
        assertFalse(file("evo-fstrim.stamp").exists())
        assertFalse("блокировка снята", file("evo-fstrim.lock").exists())
    }

    @Test
    fun `script keeps a lock that changed owner`() {
        assumeShell()
        runTrim(delaySec = 0L, trimRc = 0, installed = true, stolenLock = true)

        assertTrue("чужая блокировка не снимается", file("evo-fstrim.lock").exists())
        assertEquals("999999", file("evo-fstrim.lock/pid").readText().trim())
    }
}
