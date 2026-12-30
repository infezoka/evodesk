package com.evolute.sleepfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Команды для машины — настоящим POSIX shell: синтаксис всего набора и поведение скрипта
 * обрезки на заглушках вместо `pm` и `sm`. Shell берётся из SLEEPFIX_SH либо из Git для
 * Windows; если его нет, тест пропускается.
 *
 * На машине команды выполняет mksh/toybox. Это единственное отличие, которое здесь
 * проверить нельзя, поэтому оно записано в docs/SLEEP-FIX.md как непроверенное.
 */
class ShellScriptTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Команда запуска shell или null, если он не найден. */
    private val shell: List<String>? by lazy {
        System.getenv("SLEEPFIX_SH")?.takeIf { it.isNotBlank() }?.let { return@lazy listOf(it) }
        for (bash in listOf(
            "C:\\Program Files\\Git\\bin\\bash.exe",
            "C:\\Program Files (x86)\\Git\\bin\\bash.exe"
        )) {
            if (File(bash).isFile) return@lazy listOf(bash, "--posix")
        }
        null
    }

    /** Каталог вместо /data/local/tmp/sleepfix, чтобы ничего не писать вне временной папки. */
    private val dir: String by lazy {
        val d = File(tmp.root, "sleepfix").absolutePath.replace('\\', '/')
        assumeTrue("путь без пробелов и не-ASCII нужен для подстановки в команды: $d", d.none { it == ' ' || it.code > 127 })
        d
    }

    private fun assumeShell() {
        assumeTrue("POSIX shell не найден (SLEEPFIX_SH или Git для Windows)", shell != null)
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

    /** Служебный каталог команды подменяется временным, остальной текст не меняется. */
    private fun String.inTmpDir(): String = replace(FstrimFix.DIR, dir)

    private fun file(name: String) = File(File(dir), name)

    @Test
    fun `every command is valid shell`() {
        assumeShell()
        val commands = listOf(
            FstrimFix.cancelCommand(),
            FstrimFix.jobStateCommand(),
            FstrimFix.probeCommand(),
            FstrimFix.logTailCommand(),
            FstrimFix.startCommand(1L, 1L, "boot-1", 585L),
            FstrimFix.startCommand(1L, 1L, "boot-1", 0L, FstrimFix.LockOwner("boot-0", 77L)),
            FstrimFix.releaseCommand(FstrimFix.LockOwner(null, null)),
            FstrimFix.verifyCommand(),
            FstrimFix.trimCommand(0L),
            FstrimFix.trimCommand(585L)
        )
        // set -n: shell читает и разбирает команды, ничего не выполняя.
        val out = sh("set -n\n" + commands.joinToString("\n") { it.inTmpDir() } + "\n")
        assertTrue("ошибки синтаксиса: $out", out.isBlank())
    }

    @Test
    fun `probe prints key-value lines that the app can parse`() {
        assumeShell()
        val out = sh(FstrimFix.probeCommand().inTmpDir() + "\n")
        val probe = FstrimFix.parseProbe(out)
        assertTrue(out, probe.uptimeSec != null)
        assertTrue(out, probe.nowSec != null)
        // boot_id и файлы SleepFix в этом shell отсутствуют — пустые ответы становятся null.
        assertNull(out, probe.bootId)
        assertNull(out, probe.ownStampSec)
        assertNull(out, probe.sysStampSec)
        assertNull(out, probe.lockUntilSec)
        assertFalse(out, probe.lockPresent)
        assertFalse(out, probe.trimPending)
        assertEquals(FstrimFix.LockState.FREE, probe.lockState)
    }

    @Test
    fun `probe sees whether the lock owner is a live sleepfix script`() {
        assumeShell()
        file("trim.lock").mkdirs()
        // Процесс с «sleepfix» в командной строке — как настоящий скрипт обрезки; и чужой процесс.
        val out = sh(
            """
            |sh -c 'sleep 20; : sleepfix' </dev/null >/dev/null 2>&1 &
            |ours=${'$'}!
            |sleep 20 </dev/null >/dev/null 2>&1 &
            |other=${'$'}!
            |sleep 1
            |echo ${'$'}ours > $dir/trim.lock/pid
            |${FstrimFix.probeCommand().inTmpDir()}
            |echo ${'$'}other > $dir/trim.lock/pid
            |echo "---"
            |${FstrimFix.probeCommand().inTmpDir()}
            |echo 999999 > $dir/trim.lock/pid
            |echo "---"
            |${FstrimFix.probeCommand().inTmpDir()}
            |kill ${'$'}ours ${'$'}other 2>/dev/null
            """.trimMargin()
        )
        val (ours, other, dead) = out.split("---").map { FstrimFix.parseProbe(it) }
        assertTrue(out, ours.lockPresent)
        assertTrue(out, ours.lockPid != null)
        assertTrue(out, ours.lockOwnerAlive)
        assertFalse("чужой процесс с тем же PID не владелец: $out", other.lockOwnerAlive)
        assertFalse(out, dead.lockOwnerAlive)
    }

    /** `nohup` заменён заглушкой: проверяется блокировка, а не скрипт обрезки. */
    private val nohupStub = "nohup() { :; }\n"

    @Test
    fun `lock is taken once and a stale one is released only with the matching owner`() {
        assumeShell()
        val start = FstrimFix.startCommand(1515L, 615L, "boot-1", 585L).inTmpDir()
        val wrongOwner = FstrimFix.startCommand(1515L, 615L, "boot-1", 585L, FstrimFix.LockOwner("boot-1", 77L)).inTmpDir()
        val rightOwner = FstrimFix.startCommand(1515L, 615L, "boot-1", 585L, FstrimFix.LockOwner("boot-1", null)).inTmpDir()
        val out = sh(nohupStub + start + "\n" + start + "\n" + wrongOwner + "\n" + rightOwner + "\n")
        assertEquals(
            listOf("LOCK_OK", "LOCK_BUSY", "LOCK_BUSY", "LOCK_OK"),
            out.lineSequence().map { it.trim().substringBefore(' ') }.filter { it.startsWith("LOCK_") }.toList()
        )
        assertTrue(out, Regex("LOCK_OK pid=\\d+").containsMatchIn(out))
        assertEquals("boot-1", file("trim.lock/boot").readText().trim())
        assertEquals("1515", file("trim.lock/until").readText().trim())
        assertEquals("615", file("trim.lock/start").readText().trim())
    }

    @Test
    fun `verify reports a dead owner`() {
        assumeShell()
        file("trim.lock").mkdirs()
        file("trim.lock/pid").writeText("999999\n")
        assertEquals(false to 999999L, FstrimFix.parseVerify(sh(FstrimFix.verifyCommand().inTmpDir() + "\n")))
    }

    /**
     * Скрипт обрезки без обёртки nohup: та же команда, которую root-скрипт получил бы через `sh -c`.
     *
     * @param trimRc код возврата заглушки `sm fstrim`
     * @param installed стоит ли ещё пакет (проверка после удаления приложения)
     */
    private fun runTrim(
        delaySec: Long,
        trimRc: Int,
        installed: Boolean,
        otherPackage: Boolean = false,
        stolenLock: Boolean = false
    ): String {
        val inner = FstrimFix.trimCommand(delaySec)
            .removePrefix("nohup sh -c '")
            .substringBeforeLast("' </dev/null >/dev/null 2>&1 &")
            .inTmpDir()
        // pm list packages <фильтр> печатает все пакеты, где фильтр — подстрока.
        val pmOut = listOfNotNull(
            "package:${FstrimFix.PKG}".takeIf { installed },
            "package:${FstrimFix.PKG}.debug".takeIf { otherPackage }
        ).joinToString("; ") { "echo \"$it\"" }.ifEmpty { ":" }
        // Пока шла обрезка, блокировку занял другой владелец — скрипт не должен её снимать.
        val steal = if (stolenLock) "echo 999999 > \"$dir/trim.lock/pid\"; " else ""
        return sh(
            """
            |sleep() { echo "sleep ${'$'}1" >> "$dir/events"; }
            |pm() { echo "pm ${'$'}*" >> "$dir/events"; $pmOut; }
            |sm() { echo "sm ${'$'}*" >> "$dir/events"; ${steal}echo "Trimmed on a stub"; return $trimRc; }
            |mkdir -p "$dir/trim.lock"
            |$inner
            |echo "script-rc=${'$'}?"
            """.trimMargin()
        )
    }

    @Test
    fun `similar package name does not count as installed`() {
        assumeShell()
        runTrim(delaySec = 0L, trimRc = 0, installed = false, otherPackage = true)

        assertTrue(events().toString(), events().none { it.startsWith("sm ") })
        assertTrue(file("fstrim.log").readLines().any { it.contains("skip removed") })
    }

    @Test
    fun `script keeps a lock that changed owner`() {
        assumeShell()
        runTrim(delaySec = 0L, trimRc = 0, installed = true, stolenLock = true)

        assertTrue("чужая блокировка не снимается", file("trim.lock").exists())
        assertEquals("999999", file("trim.lock/pid").readText().trim())
    }

    private fun events() = file("events").readLines()

    @Test
    fun `trim waits, runs and stamps success`() {
        assumeShell()
        val out = runTrim(delaySec = 585L, trimRc = 0, installed = true)

        assertEquals(listOf("sleep 585", "pm list packages ${FstrimFix.PKG}", "sm fstrim"), events())
        val log = file("fstrim.log").readLines()
        assertTrue(log.toString(), log.any { Regex("start \\d+").matches(it) })
        assertTrue(log.toString(), log.any { Regex("rc=0 \\d+").matches(it) })
        assertTrue(log.contains("Trimmed on a stub"))
        assertTrue(file("trim.stamp").readText().trim(), Regex("\\d+").matches(file("trim.stamp").readText().trim()))
        assertFalse("блокировка снята", file("trim.lock").exists())
        assertTrue(out, out.contains("script-rc=0"))
    }

    @Test
    fun `failed trim leaves no stamp but releases the lock`() {
        assumeShell()
        runTrim(delaySec = 0L, trimRc = 1, installed = true)

        assertFalse("штамп пишется только после успеха", file("trim.stamp").exists())
        assertTrue(file("fstrim.log").readLines().any { Regex("rc=1 \\d+").matches(it) })
        assertFalse("блокировка снята", file("trim.lock").exists())
    }

    @Test
    fun `deferred trim exits without touching storage after uninstall`() {
        assumeShell()
        runTrim(delaySec = 0L, trimRc = 0, installed = false)

        assertTrue(events().toString(), events().none { it.startsWith("sm ") })
        assertTrue(file("fstrim.log").readLines().any { it.contains("skip removed") })
        assertFalse(file("trim.stamp").exists())
        assertFalse("блокировка снята", file("trim.lock").exists())
    }

    @Test
    fun `oversized trim log is reset before the next run`() {
        assumeShell()
        file("").mkdirs()
        file("fstrim.log").writeText("STALE-ENTRY\n" + "x".repeat(FstrimFix.LOG_MAX_BYTES) + "\n")

        runTrim(delaySec = 0L, trimRc = 0, installed = true)

        val log = file("fstrim.log").readText()
        assertFalse("старый журнал должен быть сброшен", log.contains("STALE-ENTRY"))
        assertTrue(log, log.contains("rc=0 "))
    }
}
