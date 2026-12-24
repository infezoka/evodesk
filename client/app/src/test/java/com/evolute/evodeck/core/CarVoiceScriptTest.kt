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
 * `evo-carvoice-apply.sh on` настоящим shell: каталоги машины и `/proc` — временные, загрузчик — заглушка, которая
 * печатает `inj.out` и выходит с `inj.rc`. Shell — как в [EvoCommonShellTest]; нет — тест пропускается.
 */
class CarVoiceScriptTest {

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

    private fun file(name: String) = File(tmp.root, name).also { it.parentFile.mkdirs() }

    private fun exe(name: String, body: String) = file(name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }

    private fun host(pid: Int, start: Int) {
        file("pid").writeText("$pid\n")
        // starttime — 22-е поле; пробел и скобка в имени процесса не должны сбить счёт.
        file("proc/$pid/stat").writeText("$pid (seres) set) S " + (4..21).joinToString(" ") + " $start 0\n")
        file("proc/$pid/maps").writeText("7000000000-7000001000 r-xp 00000000 07:58 31 /system/lib64/libc.so\n")
    }

    private fun injector(rc: Int, out: String) {
        file("inj.rc").writeText("$rc\n")
        file("inj.out").writeText(out)
    }

    private val attempts get() = file("calls").takeIf { it.isFile }?.readLines()?.size ?: 0

    @Before
    fun setUp() {
        assumeTrue("POSIX shell не найден (EVODECK_SH или Git для Windows)", shell != null)
        assumeTrue("путь без пробелов и не-ASCII: $root", root.none { it == ' ' || it.code > 127 })
        val assets = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck")).first { it.isDirectory }
        for (n in listOf("evo-common.sh", CarVoicePlan.SCRIPT)) file("base/apply/$n").writeText(
            File(assets, n).readText().replace("/dev/evodeck", "$root/dev").replace("/data/local/tmp/evodeck", "$root/base")
                .replace("/proc/", "$root/proc/")
        )
        exe("base/bin/evo-inject64", "echo \"\$*\" >> $root/calls\ncat $root/inj.out >&2\nread -r rc < $root/inj.rc\nexit \$rc")
        file("base/bin/evo-carvoicehook64.so").writeText("so")
        exe("bin/setenforce", "echo \$1 > $root/enf")
        exe("bin/getenforce", "read -r e < $root/enf; [ \"\$e\" = 1 ] && echo Enforcing || echo Permissive")
        exe("bin/pidof", "cat $root/pid")
        exe("bin/timeout", "shift 3; \"\$@\"")
        exe("bin/sleep", "exit 0")
        file("enf").writeText("1\n")
        file("proc/uptime").writeText("1000.50 2000.00\n")
        host(3052, 4000)
    }

    private fun on(): MuteVoicePlan.HelperReply {
        val script = shell!!.joinToString(" ") { "'$it'" } + " $root/base/apply/${CarVoicePlan.SCRIPT} on 4110 light"
        val p = ProcessBuilder(shell!! + listOf("-c", "PATH=$root/bin:\$PATH; export PATH; $script"))
        val proc = p.redirectErrorStream(true).redirectOutput(file("out")).start()
        assertTrue("скрипт завис", proc.waitFor(60, TimeUnit.SECONDS))
        assertEquals("Enforcing возвращён", "1", file("enf").readText().trim())
        return MuteVoicePlan.parseHelper(file("out").readText())
    }

    /** Причина и этап видны сразу и при повторе; в один процесс загрузчик запускается один раз. */
    @Test
    fun failureNamesStageAndIsNotRepeated() {
        injector(6, "signal 10 deferred\nINJECT_FAIL stage=path errno=5\nremote_syscall nr=215 -> 0\n")
        val first = on()
        assertFalse(first.ok)
        assertEquals("evo-carvoice inject rc=6 pid=3052 stage=path errno=5", first.detail)
        assertEquals("набор снят: хука нет", "0", file("base/run/car-voice.on").readText().trim())
        assertTrue(file("base/logs/car-voice.log").readText().contains("inject failed rc=6 stage=path errno=5"))
        repeat(3) { assertEquals("evo-carvoice already tried pid=3052 rc=6 stage=path errno=5", on().detail) }
        assertEquals(1, attempts)
    }

    /** Новый процесс Настроек (перезагрузка ГУ) — новая попытка, и причина в ответе её, а не прежняя из журнала. */
    @Test
    fun newHostGetsNewAttemptWithItsOwnReason() {
        injector(7, "INJECT_FAIL stage=dlopen dlopen failed: library \"x.so\" not found\n")
        assertTrue(on().detail.endsWith("stage=dlopen dlopen failed: library \"x.so\" not found"))
        for ((i, c) in listOf(0 to "check", 137 to "timeout", 1 to "unknown").withIndex()) {
            host(4000 + i, 5000)
            injector(c.first, "")
            assertEquals("evo-carvoice inject rc=${c.first} pid=${4000 + i} stage=${c.second}", on().detail)
        }
        assertEquals(4, attempts)
    }

    /** Отметка прежнего загрузчика («pid starttime») обновлённому не мешает: одна попытка без перезагрузки. */
    @Test
    fun updatedInjectorGetsOneAttempt() {
        file("dev-hold/carvoice.tried").writeText("3052 4000\n")
        injector(6, "INJECT_FAIL stage=path errno=5\n")
        assertTrue(on().detail.startsWith("evo-carvoice inject rc=6"))
        assertTrue(on().detail.startsWith("evo-carvoice already tried"))
        assertEquals(1, attempts)
    }

    @Test
    fun youngHostIsLeftAlone() {
        host(3004, 98_000)
        injector(0, "")
        assertEquals("evo-carvoice host is starting pid=3004", on().detail)
        assertEquals(0, attempts)
    }
}
