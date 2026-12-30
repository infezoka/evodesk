package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Выключение помощников и снимок состояния настоящим shell. Каталоги машины и `/proc` временные; `pgrep` — заглушка, процесс — папка в
 * `/proc`, `sleep` двигает время: послушный помощник уходит, прочитав «off».
 */
class VoiceMuteScriptTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val root: String get() = PosixShell.path(tmp.root)
    private fun file(name: String) = File(tmp.root, name).also { it.parentFile.mkdirs() }
    private fun exe(name: String, body: String) = file(name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }

    private class Helper(val script: String, val cls: String, val flag: String, val pid: Int, val version: String)
    private val helpers = listOf(
        Helper(MuteVoicePlan.HELPER, "EvoVoiceMute", "voice-mute", 4000001, "v2"),
        Helper(CarVoicePlan.AVM_SCRIPT, "EvoAvmMute", "avm-voice", 4000002, "v1")
    )

    private fun local(s: String) = s.replace("/dev/evodeck", "$root/dev").replace("/data/local/tmp/evodeck", "$root/base")
        .replace("/data/system", "$root/system").replace("/proc/", "$root/proc/")

    @Before
    fun setUp() {
        PosixShell.require()
        val assets = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck")).first { it.isDirectory }
        for (n in listOf("evo-common.sh") + helpers.map { it.script }) file("base/apply/$n").writeText(local(File(assets, n).readText()))
        file("base/run/x").writeText("")
        file("proc/uptime").writeText("1003.20 5000.10\n")
        // Чужой процесс: apply-скрипт, который запускает помощника. Он не помощник.
        file("proc/4000009/cmdline").writeText("sh\u0000-c\u0000CLASSPATH='x' app_process /system/bin EvoVoiceMute run EvoAvmMute run ")
        exe("bin/pgrep", "for d in $root/proc/4*; do [ -d \"\$d\" ] && echo \"\${d##*/}\"; done")
        exe("bin/pidof", "cat $root/settings.pid 2>/dev/null")
        exe("bin/sleep", "[ -f $root/stubborn ] || for h in voice-mute:4000001 avm-voice:4000002; do read -r f < $root/base/run/\${h%%:*}.on; " +
            "[ \"\$f\" = off ] && rm -rf $root/proc/\${h#*:}; done 2>/dev/null; exit 0")
    }

    private fun run(cmd: String): String =
        PosixShell.eval(tmp.root, "PATH=$root/bin:\$PATH; export PATH; $cmd").out

    // `sh` в том же Git Bash: вложенный `bash.exe` на Windows переставляет PATH и заглушка `sleep` теряется.
    private fun apply(h: Helper, cmd: String) = MuteVoicePlan.parseHelper(run("sh $root/base/apply/${h.script} $cmd"))

    private fun start(h: Helper) {
        file("base/run/${h.flag}.on").writeText("on\n")
        file("proc/${h.pid}/cmdline").writeText("app_process\u0000/system/bin\u0000${h.cls}\u0000run\u0000f\u0000l\u0000${h.version}\u0000")
    }

    private fun state(): VoiceMutePlan.State = VoiceMutePlan.parse(run(local(VoiceMutePlan.readCommand())))!!

    @Test
    fun offStopsTheHelper() {
        for (h in helpers) {
            start(h)
            assertTrue(h.script, apply(h, "check").ok)
            val r = apply(h, "off")
            assertTrue(r.detail, r.ok)
            assertFalse("процесса нет", file("proc/${h.pid}").exists())
            assertEquals("off", file("base/run/${h.flag}.on").readText().trim())
            assertTrue("повтор безвреден", apply(h, "off").ok)
        }
    }

    /** Раньше после `kill -9` ответ был «off: killed» без проверки. */
    @Test
    fun survivorIsNotReportedAsStopped() {
        file("stubborn").writeText("")
        for (h in helpers) {
            start(h)
            val r = apply(h, "off")
            assertFalse(r.detail, r.ok)
            assertTrue(r.detail, r.detail.contains("still alive pid=${h.pid}"))
        }
    }

    @Test
    fun stateIsReadFromTheCar() {
        file("system/packages.list").writeText("com.seres.settings 1000 0 /x\ncom.huawei.voice.car 10028 0 /x\ncom.seres.avm 1000 0 /x\n")
        file("system/appops.xml").writeText("<app-ops>\n<pkg n=\"com.seres.settings\">\n<uid n=\"1000\">\n<op n=\"28\" m=\"3\" />\n</uid>\n</pkg>\n" +
            "<pkg n=\"com.huawei.voice.car\">\n<uid n=\"10028\">\n<op n=\"28\" m=\"1\" />\n</uid>\n</pkg>\n</app-ops>\n")
        var s = state()
        assertEquals(10028, s.assistant.uid)
        assertEquals("ignore", s.assistant.mode)
        assertTrue("строка запуска — не помощник", s.voicePids.isEmpty() && s.avmPids.isEmpty())
        assertFalse(s.hookLoaded)
        assertEquals("0", s.hookSet)

        helpers.forEach { start(it) }
        file("settings.pid").writeText("3244\n")
        file("proc/3244/maps").writeText("7000-8000 r-xp 0 07:58 31 /data/local/tmp/evodeck/bin/evo-carvoicehook64.so\n")
        file("dev/carvoice.alive").writeText("1002 ver=3 voices=17 bad=0 miss=- set=1 4110 light      \n")
        file("base/run/car-voice.on").writeText("1 4110 light\n")
        s = state()
        assertEquals(listOf(4000001), s.voicePids)
        assertEquals(listOf(4000002), s.avmPids)
        assertEquals(3244, s.settingsPid)
        assertEquals("1 4110 light", s.hookSet)
        assertEquals("1 4110 light", s.flagHook)
        assertEquals(1000, s.avmUid)
        assertEquals(VoiceMutePlan.Left.values().toSet(), VoiceMutePlan.leftovers(s, false, emptySet(), false))
    }

    @Test
    fun readingWritesNothing() {
        val c = VoiceMutePlan.readCommand().replace("2>/dev/null", "")
        for (w in listOf(" > ", ">>", "appops set", "setenforce", "kill", "rm ", "sh /")) assertFalse(w, c.contains(w))
    }
}
