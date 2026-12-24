package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Реестр SELinux-hold настоящим shell: копия `evo-common.sh` и команды [SelinuxHoldPolicy] с
 * подменёнными каталогами; `setenforce`/`getenforce` — заглушки над файлом `enf`.
 * Shell — `EVODECK_SH` или Git для Windows (как в FstrimGuardShellTest); нет — тест пропускается.
 * mksh/toybox на машине проверяются по docs/DEVICE-CHECKLIST.md.
 */
class EvoCommonShellTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val shell: List<String>? by lazy {
        System.getenv("EVODECK_SH")?.takeIf { it.isNotBlank() }?.let { return@lazy listOf(it) }
        listOf("C:\\Program Files\\Git\\bin\\bash.exe", "C:\\Program Files (x86)\\Git\\bin\\bash.exe")
            .firstOrNull { File(it).isFile }?.let { listOf(it, "--posix") }
    }

    private val root: String
        get() {
            val p = tmp.root.absolutePath.replace('\\', '/')
            val gitBash = shell.orEmpty().any { it.endsWith("bash.exe", ignoreCase = true) }
            val m = Regex("^([A-Za-z]):/(.*)$").matchEntire(p)
            return if (gitBash && m != null) "/${m.groupValues[1].lowercase()}/${m.groupValues[2]}" else p
        }
    private fun file(name: String) = File(tmp.root, name)

    /** Каталоги машины → временные. */
    private fun String.sandboxed(): String = replace("/dev/evodeck", "$root/dev").replace("/data/local/tmp/evodeck", "$root/base")

    /** Владелец-скрипт: окно evo_se_open/evo_se_close или лок инжекта evo_lock. */
    private fun script(name: String, body: String) = file("$name.sh").writeText(
        "set -u\nPATH=$root/bin:\$PATH\nDIR=$root\nTAG=$name\n. $root/common.sh\n$body\n"
    )

    private val injector get() = "evo_lock host || exit 1\nOLD=\$(getenforce)\n[ \"\$OLD\" = Enforcing ] && evo_se_owe\n" +
        "setenforce 0\n: > $root/ready\n"

    @Before
    fun setUp() {
        assumeTrue("POSIX shell не найден (EVODECK_SH или Git для Windows)", shell != null)
        assumeTrue("путь без пробелов и не-ASCII: $root", root.none { it == ' ' || it.code > 127 })
        val src = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck"))
            .map { File(it, "evo-common.sh") }.first { it.isFile }
        file("common.sh").writeText(src.readText().sandboxed())
        file("bin").mkdirs()
        for ((n, b) in mapOf(
            // Запасной путь команд EvoDeck: настоящий su на Linux ждал бы пароль без конца.
            "su" to "exit 1",
            "setenforce" to "[ -f $root/broken ] && exit 1; echo \$1 > $root/enf",
            "getenforce" to "read -r e < $root/enf; [ \"\$e\" = 1 ] && echo Enforcing || echo Permissive"
        )) file("bin/$n").apply { writeText("#!/bin/sh\n$b\n"); setExecutable(true) }
        file("enf").writeText("1\n")
    }

    /** Сценарий-драйвер; `sh X` запускает владельца тем же shell. */
    private fun run(body: String): String {
        val sh = shell!!.joinToString(" ") { "'$it'" }
        file("drive.sh").writeText(
            "PATH=$root/bin:\$PATH\nrun() { $sh $root/\$1.sh; }\n" +
                "ready() { n=0; while [ ! -f $root/ready ] && [ \$n -lt 100 ]; do sleep 0.1; n=\$((n+1)); done; rm -f $root/ready; }\n" +
                body.sandboxed()
        )
        val p = ProcessBuilder(shell!! + "$root/drive.sh").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        assertTrue("shell не завершился", p.waitFor(60, TimeUnit.SECONDS))
        return out
    }

    private fun mode() = file("enf").readText().trim()
    private val debt get() = file("dev-hold/evo-enforce-deferred").exists()
    private fun holds() = file("dev-hold").list().orEmpty().filter { it.endsWith(".lock") }

    @Test
    fun lastOwnerRestores() {
        script("a", "evo_se_open\n: > $root/ready\nsleep 1\nevo_se_close")
        script("b", "evo_se_open\nsleep 3\nevo_se_close")
        val out = run("run a & A=\$!\nready\nrun b & \nwait \$A\necho mid=\$(cat $root/enf)\nwait\n")
        assertTrue(out, out.contains("mid=0"))
        assertEquals(out, "1", mode())
        assertFalse(out, debt)
        assertEquals(out, emptyList<String>(), holds())
    }

    /** H1: долг передан держателю лока, который сам Enforcing не снимал, и его прервали. */
    @Test
    fun killedHolderPaysDeferredDebt() {
        script("a", "evo_se_open\n: > $root/ready\nsleep 1\nevo_se_close")
        // wait прерывается сигналом сразу, sleep на переднем плане — нет.
        script("b", injector + "sleep 20 >/dev/null 2>&1 & S=\$!\necho \$\$ > $root/b.pid\nwait \$S\nevo_enforce_restore")
        val out = run(
            "run a & A=\$!\nready\nrun b & B=\$!\nready\nwait \$A\n" +
                "echo mid=\$(cat $root/enf) debt=\$(ls /dev/evodeck-hold | grep -c deferred)\n" +
                "kill -TERM \$(cat $root/b.pid)\nwait \$B\n"
        )
        assertTrue(out, out.contains("mid=0 debt=1"))
        assertEquals(out, "1", mode())
        assertFalse(out, debt)
        assertEquals(out, emptyList<String>(), holds())
    }

    /** M1: настенные часы прыгнули (mtime «10 минут назад») — живой владелец остаётся живым. */
    @Test
    fun wallClockJumpKeepsLiveHold() {
        script("a", "evo_se_open\nevo_se_close")
        script("b", injector + "sleep 3\nevo_enforce_restore")
        val lock = "/dev/evodeck-hold/evo-inject-host.lock"
        val out = run(
            "run b & B=\$!\nready\ntouch -t 200001010000 $lock/pid $lock/meta $lock\nrun a\n" +
                "echo mid=\$(cat $root/enf)\n" +
                "${SelinuxHoldPolicy.releaseScanCmd(null, owed = false)}\nwait\n"
        )
        assertTrue(out, out.contains("mid=0"))
        val hold = SelinuxHoldPolicy.parseScan(out).holds.single()
        assertTrue(out, SelinuxHoldPolicy.isLive(hold))
        assertTrue(out, hold.ageS in 0..30)
        assertEquals(out, "1", mode())
    }

    /** M1: тот же pid, но другой процесс (starttime не совпал) — hold протух, долг переходит. */
    @Test
    fun reusedPidIsStale() {
        script("a", "evo_se_open\nevo_se_close")
        val dead = "/dev/evodeck-hold/evo-inject-se-x-1.lock"
        val out = run(
            "mkdir -p $dead\necho '1 1' > $dead/meta\necho \$\$ > $dead/pid\n: > $dead/owed\necho 0 > $root/enf\n" +
                "${SelinuxHoldPolicy.releaseScanCmd(null, owed = false)}\nrun a\n"
        )
        assertFalse(out, SelinuxHoldPolicy.isLive(SelinuxHoldPolicy.parseScan(out).holds.single()))
        assertEquals(out, "1", mode())
        assertEquals(out, emptyList<String>(), holds())
    }

    /** M2: setenforce не сработал — долг остаётся и гасится следующим владельцем. */
    @Test
    fun failedSetenforceKeepsDebt() {
        script("a", "evo_se_open\n: > $root/broken\nevo_se_close")
        script("b", "evo_se_open\nevo_se_close")
        val out = run("run a\necho mid=\$(cat $root/enf) debt=\$(ls /dev/evodeck-hold | grep -c deferred)\nrm -f $root/broken\nrun b\n")
        assertTrue(out, out.contains("mid=0 debt=1"))
        assertEquals(out, "1", mode())
        assertFalse(out, debt)
    }

    /** Те же гарантии у команд EvoDeck (SelinuxWindow): захват без owed, чужое окно, сбой, долг. */
    @Test
    fun kotlinCommandsFollowSameProtocol() {
        script("b", injector + "sleep 2\nevo_enforce_restore")
        val own = SelinuxHoldPolicy.lockPath("evodeck", 1)
        val restore = SelinuxHoldPolicy.restoreCmd(SelinuxHoldPolicy.decide(true, false, emptyList()))
        // PID настоящего shell вместо 1: в Git Bash на Windows /proc/1 нет, и hold
        // выглядел бы мёртвым; на Linux/macOS $$ тоже живой владелец.
        val acquire = SelinuxHoldPolicy.acquireCmd("evodeck", 1)
            .replace("p=1;", "p=\$\$;")
            .replace("echo 1 >", "echo \$\$ >")
        val out = run(
            "run b &\nready\n$acquire\nls $own | sed 's/^/own=/'\nwait\n" +
                "echo joined=\$(cat $root/enf)\nrm -rf $own\n" +
                ": > $root/broken\n$restore\necho kept=\$(ls /dev/evodeck-hold | grep -c deferred)\n" +
                "rm -f $root/broken\n$restore\n"
        )
        // Permissive чужой: hold взят, owed нет — и чужой владелец не вернул Enforcing под нами.
        assertTrue(out, out.contains("EVO_HOLD_OK\nPermissive"))
        assertTrue(out, out.contains("own=meta") && out.contains("own=pid") && !out.contains("own=owed"))
        assertTrue(out, out.contains("joined=0"))
        assertTrue(out, out.contains("kept=1"))
        assertEquals(out, "Enforcing", out.trim().lines().last())
        assertEquals("1", mode())
        assertFalse(debt)
    }
}
