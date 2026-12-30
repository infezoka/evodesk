package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * `evo_hb_label` из `evo-common.sh` настоящим shell: метка heartbeat меняется только при живом ударе после
 * смены, иначе возвращается; повторов за загрузку нет. `ls`/`chcon`/`sleep` — заглушки.
 */
class EvoHeartbeatLabelTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private fun f(n: String) = File(tmp.root, n)
    private val old = "u:object_r:device:s0:c512,c768"
    private val new = "u:object_r:app_data_file:s0:c512,c768"

    @Before
    fun setUp() {
        PosixShell.require()
        val src = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck"))
            .map { File(it, "evo-common.sh") }.first { it.isFile }.readText()
        val start = src.indexOf("evo_hb_label() {")
        f("fn.sh").writeText(src.substring(start, src.indexOf("\n}\n", start) + 3))
        f("bin").mkdirs()
        f("holds").mkdirs()
        // Пути относительные: двоеточие диска Windows в PATH — разделитель.
        for ((n, b) in mapOf(
            "ls" to "echo \"\$(cat label) \$2\"",
            "chcon" to "[ -f refuse ] && exit 1; echo \"\$1\" > label; echo \"\$1\" >> chcon.log",
            // Хук бьёт раз в «секунду», если после смены метки ему дают писать.
            "sleep" to "[ -f mute ] || echo 105 > bardim.alive"
        )) File(f("bin"), n).apply { writeText("#!/bin/sh\n$b\n"); setExecutable(true) }
        f("label").writeText("$old\n")
        f("bardim.alive").writeText("100\n")
    }

    private fun run(times: Int = 1): String {
        f("drive.sh").writeText(
            "set -u\ncd \"\$(dirname \"\$0\")\" || exit 99\nPATH=./bin:\$PATH\nHOLDS=./holds\n" +
                "evo_log() { echo \"\$*\" >> log; }\nevo_read() { EVO_VAL=; { read -r EVO_VAL < \"\$1\"; } 2>/dev/null; return 0; }\n" +
                "_evo_uptime() { EVO_VAL=101; }\n. ./fn.sh\n" + "evo_hb_label ./bardim.alive\n".repeat(times) + "echo rc=\$?\n"
        )
        val out = PosixShell.run(f("drive.sh")).out
        assertEquals("rc=0", out.trim())
        return f("label").readText().trim()
    }

    private fun chcons() = f("chcon.log").takeIf { it.isFile }?.readLines().orEmpty()

    @Test
    fun liveHeartbeatGetsAppDataLabelOnce() {
        assertEquals(new, run(times = 3))
        assertEquals("уровень MLS сохранён, одна смена", listOf(new), chcons())
        assertTrue(f("log").readText().contains("relabelled, alive"))
    }

    @Test
    fun labelIsRestoredWhenBeatStops() {
        f("mute").writeText("")
        assertEquals(old, run(times = 2))
        assertEquals("повторов за загрузку нет", listOf(new, old), chcons())
    }

    @Test
    fun refusedOrForeignLabelIsLeftAlone() {
        f("refuse").writeText("")
        assertEquals(old, run())
        File(f("holds"), "hb-bardim.alive").delete()
        f("refuse").delete()
        f("label").writeText("u:object_r:tmpfs:s0\n")
        assertEquals("u:object_r:tmpfs:s0", run())
        assertFalse(f("chcon.log").exists())
    }
}
