package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/** `evo-cover-apply.sh`: пауза и замок перезапуска media.listen, пустой/потерянный хеш, сброс после ребута. */
class CoverApplyScriptTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val pid = "4242"
    private fun f(n: String) = File(tmp.root, n)

    @Before
    fun setUp() {
        PosixShell.require()
        val assets = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck")).first { it.isDirectory }
        listOf("apply", "bin", "base/bin", "base/run", "base/logs", "pids", "holds", "proc/$pid").forEach { f(it).mkdirs() }
        val common = File(assets, "evo-common.sh").readText()
            .replace("BASE=/data/local/tmp/evodeck", "BASE=./base")
            .replace("PIDS=/dev/evodeck\n", "PIDS=./pids\n")
            .replace("HOLDS=/dev/evodeck-hold", "HOLDS=./holds")
            .replace("/proc/uptime", "./uptime")
        f("apply/evo-common.sh").writeText(common)
        val cover = File(assets, "evo-cover-apply.sh").readText()
            .replace("/proc/uptime", "./uptime")
            .replace("\"/proc/\$PID/maps\"", "\"./proc/\$PID/maps\"")
        f("apply/evo-cover-apply.sh").writeText(cover)
        f("base/bin/evo-inject64").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
        f("base/bin/evo-coverhook64.so").writeText("so")
        f("bin/pidof").apply { writeText("#!/bin/sh\ncat ./pid 2>/dev/null\n"); setExecutable(true) }
        f("bin/setenforce").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
        f("bin/getenforce").apply { writeText("#!/bin/sh\necho Enforcing\n"); setExecutable(true) }
        f("pid").writeText("$pid\n")
        f("uptime").writeText("1000.50 900.0\n")
        f("pids/cover.alive").writeText("1000\n")
        f("proc/$pid/maps").writeText("7f00 r-xp 0 fc:09 1 /data/local/tmp/evodeck/bin/evo-coverhook64.so\n")
        f("sha.out").writeText("newhash -\n")
        f("apply/driver.sh").writeText(
            "#!/bin/sh\ncd \"\$(dirname \"\$0\")/..\" || exit 99\nPATH=\"./bin:\$PATH\"; export PATH\n" +
                "kill() { echo \"\$*\" >> ./kill.log; }\n" +
                "sleep() { :; }\n" +
                "sha256sum() { cat ./sha.out 2>/dev/null; }\n" +
                ". ./apply/evo-cover-apply.sh \"\$@\"\n"
        )
    }

    private fun run(cmd: String = "on"): PosixShell.Result = PosixShell.run(f("apply/driver.sh"), cmd)

    private fun kills(): List<String> = f("kill.log").takeIf { it.isFile }?.readLines().orEmpty()

    private fun lockDir() = f("holds/evo-inject-media.listen.lock")

    @Test
    fun emptyHookHashIsNotAVersionChange() {
        f("sha.out").writeText("")
        f("base/run/cover.hook.sha").writeText("oldhash")
        val r = run()
        assertEquals(0, r.code)
        assertTrue(r.out, r.out.contains("APPLY_OK evo-cover already resident"))
        assertTrue("пустой хеш не должен убивать хост: ${kills()}", kills().isEmpty())
        assertFalse("лок не должен остаться", lockDir().exists())
    }

    @Test
    fun missingHashFileKillsAtMostOncePerCooldown() {
        f("sha.out").writeText("newhash -\n")
        // cover.hook.sha не записан: версия кажется изменённой.
        val first = run()
        assertEquals(1, first.code)
        assertTrue(first.out, first.out.contains("APPLY_FAIL evo-cover old hook still resident"))
        assertEquals(listOf(pid), kills())
        assertEquals("1000", f("base/run/cover-kill-at").readText().trim())
        assertFalse("лок должен отпускаться при выходе", lockDir().exists())

        // Чужой живой лок не должен мешать раннему APPLY_RETRY по паузе (лок до kill не берём).
        lockDir().mkdirs()
        f("holds/evo-inject-media.listen.lock/pid").writeText("1\n")
        val second = run()
        assertEquals(0, second.code)
        assertTrue(second.out, second.out.contains("APPLY_RETRY evo-cover version cooldown"))
        assertEquals("повторный вызов в паузе не убивает", 1, kills().size)
        assertTrue("чужой лок не тронут", lockDir().exists())
    }

    @Test
    fun killMarkerFromPreviousBootDoesNotBlockRestart() {
        f("pids/cover.alive").writeText("900\n")
        f("base/run/cover-stale-count").writeText("1 990\n")
        f("base/run/cover-kill-at").writeText("2000\n")
        val r = run()
        assertEquals(1, r.code)
        assertFalse("после ребута пауза не действует: ${r.out}", r.out.contains("APPLY_RETRY"))
        assertTrue(r.out, r.out.contains("APPLY_FAIL evo-cover hook still resident"))
        assertEquals(listOf(pid), kills())
        assertEquals("1000", f("base/run/cover-kill-at").readText().trim())
        assertFalse("лок должен отпускаться при выходе", lockDir().exists())
    }
}
