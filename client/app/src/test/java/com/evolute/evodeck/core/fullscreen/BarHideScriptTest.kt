package com.evolute.evodeck.core.fullscreen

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
 * `evo-barhide-apply.sh` настоящим shell. Хук изображает заглушка `sleep`: на каждом ожидании читает
 * `bar.hide` и пишет `barhide.state`, как это делает `EvoBarDimHook.c`.
 */
class BarHideScriptTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val shell: List<String>? by lazy {
        System.getenv("EVODECK_SH")?.takeIf { it.isNotBlank() }?.let { return@lazy listOf(it) }
        listOf("C:\\Program Files\\Git\\bin\\bash.exe", "C:\\Program Files (x86)\\Git\\bin\\bash.exe")
            .firstOrNull { File(it).isFile }?.let { listOf(it, "--posix") }
    }

    private fun f(n: String) = File(tmp.root, n)
    private val pid = "4242"
    private fun file() = f("base/bar.hide").readText().trim()
    private fun state(hide: Int, done: Int, hidden: Int, p: String = pid) =
        f("pids/barhide.state").writeText("pid=$p hide=$hide done=$done hidden=$hidden   \n")

    @Before
    fun setUp() {
        assumeTrue("POSIX shell не найден (EVODECK_SH или Git для Windows)", shell != null)
        val assets = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck")).first { it.isDirectory }
        listOf("apply", "bin", "base", "pids", "holds", "proc/$pid").forEach { f(it).mkdirs() }
        fun put(name: String, text: String) = f("apply/$name").writeText(text.replace("\r\n", "\n"))
        put("evo-common.sh", File(assets, "evo-common.sh").readText()
            .replace("BASE=/data/local/tmp/evodeck", "BASE=./base")
            .replace("PIDS=/dev/evodeck\n", "PIDS=./pids\n").replace("HOLDS=/dev/evodeck-hold", "HOLDS=./holds")
            .replace("< /proc/uptime", "< ./uptime"))
        put("evo-barhide-apply.sh", File(assets, "evo-barhide-apply.sh").readText().replace("\"/proc/\$1/maps\"", "\"./proc/\$1/maps\""))
        // Подъём хука: подменный скрипт отмечает вызов и «загружает» хук.
        put("evo-bardim-apply.sh", "echo \$1 >> bardim.log\n[ -f noinject ] && { echo 'APPLY_FAIL evo-bardim inject rc=1'; exit 1; }\n" +
            "echo x evo-bardimhook64.so > proc/$pid/maps; echo 1000 > pids/bardim.alive\n" +
            "printf 'pid=$pid hide=0 done=0 hidden=0\\n' > pids/barhide.state\necho 'APPLY_OK evo-bardim on pid=$pid'\n")
        for ((n, b) in mapOf(
            "pidof" to "cat pid 2>/dev/null",
            "sleep" to "[ -f deaf ] && exit 0; h=0; read -r a b < base/bar.hide; [ \"\$a\" = 1 ] && [ \"\$b\" -gt 1000 ] && h=1\n" +
                "n=2; [ -f partial ] && n=1; [ \$h = 0 ] && n=0; printf 'pid=$pid hide=%s done=2 hidden=%s   \\n' \$h \$n > pids/barhide.state"
        )) f("bin/$n").apply { writeText("#!/bin/sh\n$b\n"); setExecutable(true) }
        f("pid").writeText("$pid\n")
        f("uptime").writeText("1000.50 900.0\n")
    }

    private fun hook() {
        f("proc/$pid/maps").writeText("7f00 r-xp /data/local/tmp/evodeck/bin/evo-bardimhook64.so\n")
        f("pids/bardim.alive").writeText("999\n")
        state(0, 2, 0)
    }

    private fun run(vararg args: String): String {
        f("drive.sh").writeText(
            "cd \"\$(dirname \"\$0\")\" || exit 99\nPATH=./bin:\$PATH\nDIR=./apply\nset -- ${args.joinToString(" ")}\n" +
                f("apply/evo-barhide-apply.sh").readText().replace("DIR=\$(cd \"\$(dirname \"\$0\")\" && pwd)", "DIR=./apply")
        )
        val p = ProcessBuilder(shell!! + f("drive.sh").absolutePath.replace('\\', '/')).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        assertTrue("shell не завершился", p.waitFor(60, TimeUnit.SECONDS))
        return out.trim()
    }

    private fun bardimCalls() = f("bardim.log").takeIf { it.isFile }?.readLines().orEmpty()

    @Test
    fun hideWithLiveHookWritesLeaseAndConfirms() {
        hook()
        assertEquals("APPLY_OK evo-barhide hide done=2", run("hide", "180"))
        assertEquals("1 1180", file())
        assertEquals("живой хук не переставляем", emptyList<String>(), bardimCalls())
        assertEquals("продление", "APPLY_OK evo-barhide hide done=2", run("hide", "180"))
    }

    @Test
    fun missingOrDeadHookIsRaisedFirst() {
        assertEquals("APPLY_OK evo-barhide hide done=2", run("hide"))
        assertEquals(listOf("on"), bardimCalls())
        f("pids/bardim.alive").writeText("900\n")
        assertEquals("APPLY_OK evo-barhide hide done=2", run("hide"))
        assertEquals(listOf("on", "on"), bardimCalls())
    }

    @Test
    fun hookFailureLeavesBarsAlone() {
        f("noinject").writeText("")
        val out = run("hide")
        assertTrue(out, out.startsWith("APPLY_FAIL evo-barhide хук не поднялся: APPLY_FAIL evo-bardim"))
        assertFalse(f("base/bar.hide").exists())
    }

    @Test
    fun oldHookAsksForReboot() {
        hook()
        f("deaf").writeText("")
        f("pids/barhide.state").delete()
        assertTrue(run("hide").contains("нужна перезагрузка ГУ"))
        state(1, 2, 2, p = "77")
        assertTrue("состояние прошлого процесса", run("hide").contains("нужна перезагрузка ГУ"))
        assertFalse(f("base/bar.hide").exists())
    }

    @Test
    fun unconfirmedHideIsRolledBack() {
        hook()
        f("partial").writeText("")
        val out = run("hide")
        assertTrue(out, out.startsWith("APPLY_FAIL evo-barhide не подтверждено"))
        assertEquals("0", file())
    }

    @Test
    fun showConfirmsAndWorksWithKillSwitchAndWithoutHook() {
        hook()
        run("hide")
        f("apply/killed").writeText("")
        assertEquals("APPLY_SKIP killed", run("hide"))
        assertEquals("APPLY_OK evo-barhide show", run("show"))
        assertEquals("0", file())
        f("proc/$pid/maps").writeText("")
        assertTrue(run("show").startsWith("APPLY_OK evo-barhide show"))
        f("pid").delete()
        assertTrue(run("show").startsWith("APPLY_OK evo-barhide show"))
    }

    @Test
    fun deafHookMakesShowFailButFileIsCleared() {
        hook()
        run("hide")
        f("deaf").writeText("")
        assertTrue(run("show").startsWith("APPLY_FAIL evo-barhide полосы не вернулись"))
        assertEquals("0", file())
    }

    @Test
    fun leaseIsBoundedAndDimFileIsNeverTouched() {
        hook()
        f("base/bar.dim").writeText("60")
        run("hide", "5"); assertEquals("1 1030", file())
        run("hide", "99999"); assertEquals("1 1600", file())
        run("hide", "abc"); assertEquals("1 1180", file())
        assertTrue(run("status").contains("hook=yes alive=yes state_pid=$pid hide=1 done=2 hidden=2"))
        run("show")
        assertEquals("60", f("base/bar.dim").readText())
        assertTrue(run("dance").startsWith("APPLY_FAIL usage"))
    }

    /** Новый экземпляр хука не должен унаследовать срок прошлого процесса. */
    @Test
    fun injectionStartsWithBarsShown() {
        val src = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck")).first { it.isDirectory }
            .resolve("evo-bardim-apply.sh").readText()
        val reset = src.indexOf("printf '0\\n' > \"\$BASE/bar.hide\"")
        assertTrue(reset > 0)
        assertTrue(reset < src.indexOf("\"\$INJ\" \"\$PID\" \"\$HOOK\""))
    }
}
