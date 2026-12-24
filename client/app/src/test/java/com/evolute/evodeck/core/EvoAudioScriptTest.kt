package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Настоящий evo-audio-apply.sh, вместо app_process — заглушка, которая печатает переданную команду. */
class EvoAudioScriptTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val shell: List<String>? = System.getenv("EVODECK_SH")?.split(' ')
        ?: listOf("C:\\Program Files\\Git\\bin\\bash.exe", "/bin/sh").firstOrNull { File(it).exists() }?.let { listOf(it) }

    @Before
    fun needsShell() = assumeTrue("POSIX shell не найден", shell != null)

    private fun run(vararg args: String): Pair<Int, String> {
        val dir = tmp.newFolder()
        val src = listOf(File("src/main/assets/evodeck"), File("client/app/src/main/assets/evodeck")).first { it.isDirectory }
        for (n in listOf("evo-audio-apply.sh", "evo-common.sh")) File(src, n).copyTo(File(dir, n))
        File(dir, "evo.dex").writeText("x")
        val bin = File(dir, "bin").apply { mkdirs() }
        // runcon CONTEXT timeout -s KILL 15 sh -c "… EvoAudio <команда>"
        File(bin, "runcon").apply {
            writeText("#!/bin/sh\nfor a in \"\$@\"; do :; done\necho \"AUDIO_OK [\${a##*EvoAudio }]\"\n")
            setExecutable(true)
        }
        // PATH задаёт сам shell: у Git для Windows разделитель и вид путей свои.
        File(dir, "drive.sh").writeText(
            "cd \"\${0%/*}\" || exit 9\nPATH=\"\$PWD/bin:\$PATH\"; export PATH\n. ./evo-audio-apply.sh\n"
        )
        val p = ProcessBuilder(shell!! + File(dir, "drive.sh").absolutePath.replace('\\', '/') + args)
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        return p.waitFor() to out
    }

    private fun passes(expected: String, vararg args: String) = assertEquals(0 to "AUDIO_OK [$expected]", run(*args))
    private fun rejects(vararg args: String) {
        val (code, out) = run(*args)
        assertEquals(args.joinToString(" "), 2, code)
        assertTrue(out, out.startsWith("APPLY_FAIL") && out.contains("usage:"))
    }

    @Test
    fun oldCommandsUnchanged() {
        passes("chime get", "chime", "get")
        passes("chime 2", "chime", "2")
        passes("notify 60", "notify", "60")
        passes("media up", "media", "up")
        passes("media step -3", "media", "step", "-3")
    }

    @Test
    fun newCommands() {
        passes("list", "list")
        for (k in listOf("alarm", "ring", "system", "safety", "vehicle")) {
            passes("$k get", k, "get")
            passes("$k 100", k, "100")
        }
        for (k in listOf("touch", "lock", "unlock")) {
            passes("$k get", k, "get")
            passes("$k 0", k, "0")
        }
    }

    @Test
    fun diagnosticCommands() {
        for (k in listOf("usage", "group")) {
            passes("$k 7 get", k, "7", "get")
            passes("$k 7 3", k, "7", "3")
            passes("$k 7 100", k, "7", "100")
            rejects(k)
            rejects(k, "7")
            rejects(k, "get")
            rejects(k, "7", "101")
            rejects(k, "7", "-1")
            rejects(k, "-1", "get")
            rejects(k, "10000", "get")
            rejects(k, "7; reboot", "get")
            rejects(k, "7", "3 | reboot")
            rejects(k, "7", "99999999999999999999")
        }
        passes("usage 1024 get", "usage", "1024", "get")
        assertTrue(run("usage", "x").second.contains("usage N get|0..100 | group ID get|0..100"))
    }

    @Test
    fun badArgumentsNeverReachTheCar() {
        rejects("chime", "3")
        rejects("notify", "101")
        rejects("alarm", "-1")
        rejects("ring", "5; reboot")
        rejects("safety")
        rejects("touch", "2")
        rejects("lock", "on")
        rejects("mute", "1")
    }
}
