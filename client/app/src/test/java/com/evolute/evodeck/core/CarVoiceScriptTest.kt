package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * `evo-carvoice-apply.sh on` настоящим shell: каталоги машины и `/proc` — временные, загрузчик — заглушка, которая
 * печатает `inj.out` и выходит с `inj.rc`. Shell — [PosixShell].
 */
class CarVoiceScriptTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val root: String get() = PosixShell.path(tmp.root)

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
        PosixShell.require()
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

    private fun run(args: String): MuteVoicePlan.HelperReply = MuteVoicePlan.parseHelper(
        PosixShell.eval(tmp.root, "PATH=$root/bin:\$PATH; export PATH; ${PosixShell.quoted} $root/base/apply/${CarVoicePlan.SCRIPT} $args").out
    )

    /** Хук уже в процессе и применил [set]. */
    private fun hook(set: String) {
        file("proc/3052/maps").appendText("7f00-7f01 r-xp 0 fc:09 1 $root/base/bin/evo-carvoicehook64.so\n")
        file("dev/carvoice.alive").writeText("1000 ver=3 voices=17 bad=0 miss=- set=$set\n")
    }

    /** Предупреждение безопасности без приставки — отказ всей команды до загрузчика; набор на машине не меняется. */
    @Test
    fun safetyNeedsMarker() {
        injector(0, "")
        file("base/run/car-voice.on").writeText("1 light\n")
        val safety = CarVoicePlan.ALL.filter { CarVoicePlan.isSafety(it) } - CarVoicePlan.AVM
        assertEquals(13, safety.size)
        for (cmd in listOf("on", "check")) for (id in safety + "4117") {
            val r = run("$cmd light $id")
            assertFalse(id, r.ok)
            assertEquals("evo-carvoice safety item without confirmation: $id", r.detail)
        }
        for (id in CarVoicePlan.COMFORT.filter { it.startsWith("41") }) assertEquals("evo-carvoice not a safety item: safety:$id", run("on safety:$id").detail)
        for (bad in listOf("safety:light", "safety:avm", "safety:", "safety:4110x", "avm")) assertEquals("evo-carvoice unknown item", run("on $bad").detail)
        assertEquals("1 light", file("base/run/car-voice.on").readText().trim())
        assertEquals(0, attempts)
    }

    /** Команда EvoDeck доходит до хука без приставок: формат файла и самого хука прежний. */
    @Test
    fun markerIsStrippedForHook() {
        val items = setOf("4109", "light", "4106")
        hook("1 " + CarVoicePlan.format(items))
        val args = CarVoicePlan.command("on", items).substringAfter("${CarVoicePlan.SCRIPT} ").removeSuffix(" 2>&1")
        assertTrue(args, "safety:4109" in args)
        val r = run(args)
        assertTrue(r.detail, r.ok)
        assertEquals("1 " + CarVoicePlan.format(items), file("base/run/car-voice.on").readText().trim())
        assertTrue(run(args.replaceFirst("on", "check")).ok)
        assertEquals(0, attempts)
    }

    /** После обновления хук ещё держит прежний набор с предупреждениями: проверка комфорта это замечает. */
    @Test
    fun oldSetWithSafetyIsNotAccepted() {
        hook("1 " + CarVoicePlan.format(CarVoicePlan.ALL - CarVoicePlan.AVM))
        assertFalse(run(CarVoicePlan.command("check", CarVoicePlan.COMFORT).substringAfter("${CarVoicePlan.SCRIPT} ").removeSuffix(" 2>&1")).ok)
    }

    private fun on(): MuteVoicePlan.HelperReply {
        val out = PosixShell.eval(
            tmp.root, "PATH=$root/bin:\$PATH; export PATH; ${PosixShell.quoted} $root/base/apply/${CarVoicePlan.SCRIPT} on safety:4110 light"
        ).out
        assertEquals("Enforcing возвращён", "1", file("enf").readText().trim())
        return MuteVoicePlan.parseHelper(out)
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
