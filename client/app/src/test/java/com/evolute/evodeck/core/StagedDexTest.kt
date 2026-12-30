package com.evolute.evodeck.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException

/** Копии `evo.dex` в `agents/` и `apply/` перед запуском; команды выполняет настоящий sh. */
class StagedDexTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val dex = ByteArray(5_000) { (it * 7).toByte() }
    private val want = EvoDexGuard.Want(dex.size.toLong(), EvoDex.sha256(dex), 138)
    private lateinit var dir: File
    private val commands = ArrayList<String>()
    private val journal = ArrayList<String>()
    private var mains = 0

    @Before
    fun setUp() {
        PosixShell.require()
        dir = tmp.newFolder("evodeck")
        for (n in listOf(EvoDexGuard.MAIN, StagedDex.AGENTS, StagedDex.APPLY)) file(n).apply { parentFile!!.mkdirs(); writeBytes(dex) }
        file("evo.dex.version").writeText(want.marker + "\n")
        file(".stage").writeText("138:1798300000000")
    }

    private fun file(name: String) = File(dir, name)

    private fun shell(cmd: String): ShellResult {
        commands += cmd
        val r = PosixShell.eval(tmp.root, cmd.replace(EvoDex.DIR, PosixShell.path(dir)))
        return ShellResult(r.code, r.out)
    }

    private fun check(copy: String, main: String? = null, sh: (String) -> ShellResult = ::shell): String? =
        StagedDex.check(copy, want, sh, { mains++; main }, { journal += it })

    @Test
    fun `whole copy costs one read only command`() {
        assertNull(check(StagedDex.AGENTS))
        assertNull(check(StagedDex.APPLY))
        assertEquals(List(2) { EvoDexGuard.inspectCommand() }, commands)
        assertEquals(0, mains)
        assertTrue(journal.isEmpty())
    }

    @Test
    fun `empty foreign and missing copies are restored before launch`() {
        for (copy in listOf(StagedDex.AGENTS, StagedDex.APPLY)) {
            for (spoil in listOf<(File) -> Unit>({ it.writeBytes(ByteArray(0)) }, { it.writeBytes(ByteArray(dex.size)) }, { it.delete() })) {
                spoil(file(copy))
                assertNull(check(copy))
                assertArrayEquals(copy, dex, file(copy).readBytes())
            }
        }
        assertEquals(6, journal.size)
        assertEquals("копия agents/evo.dex была повреждена (0 Б вместо 5000), восстановлена", journal.first())
    }

    @Test
    fun `refused main file is the reason and is never copied`() {
        file(StagedDex.AGENTS).writeBytes(ByteArray(0))
        val why = check(StagedDex.AGENTS, main = "ADB не передал файл: No space left on device")
        assertEquals("agents/evo.dex: 0 Б вместо 5000, основной файл не готов: ADB не передал файл: No space left on device", why)
        assertTrue(commands.none { it.startsWith("cp ") })
        assertEquals("чужую копию не тронули", 0L, file(StagedDex.AGENTS).length())
    }

    @Test
    fun `copy that cannot be restored is refused with shell error`() {
        file(StagedDex.APPLY).writeBytes(ByteArray(0))
        val why = check(StagedDex.APPLY) { cmd -> if (cmd.startsWith("cp ")) ShellResult(1, "cp: No space left on device\n") else shell(cmd) }
        assertEquals("apply/evo.dex: 0 Б вместо 5000, восстановить не удалось (cp: No space left on device)", why)
        assertTrue(journal.isEmpty())
    }

    /** Обрыв — не «цел» и не «повреждён»: запуска нет, файл не трогаем. */
    @Test
    fun `lost adb is an error and not a permission to launch`() {
        assertTrue(runCatching { check(StagedDex.AGENTS) { throw IOException("closed") } }.isFailure)
        assertTrue(runCatching { check(StagedDex.AGENTS) { ShellResult(0, "M|x\n") } }.exceptionOrNull()!!.message!!.contains("оборвал"))
        assertEquals(0, mains)
    }

    @Test
    fun `scripts know which copy they need`() {
        for (s in listOf("evo-car.sh", "evo-adapter.sh")) assertEquals(StagedDex.APPLY, StagedDex.needed(s, listOf("get")))
        for (s in listOf("evo-audio-apply.sh", "evo-avas-apply.sh")) assertEquals(StagedDex.AGENTS, StagedDex.needed(s, listOf("off")))
        assertEquals(StagedDex.AGENTS, StagedDex.needed("evo-keys-apply.sh", listOf("on", "boot")))
        assertNull("выключить кнопки руля можно и без файла", StagedDex.needed("evo-keys-apply.sh", listOf("off")))
        assertNull(StagedDex.needed("evo-bardim-apply.sh", listOf("on")))
    }

    // ---- те же скрипты, если копию испортили уже после проверки

    private val assets = listOf(File("src/main/assets/evodeck"), File("client/app/src/main/assets/evodeck")).first { it.isDirectory }

    /** Скрипт над временным каталогом; `app_process`, `runcon` и `setenforce` только отмечаются в `calls`. */
    private fun script(name: String, vararg args: String): PosixShell.Result {
        val at = PosixShell.path(dir)
        val bin = file("stubs").apply { mkdirs() }
        for (s in listOf("app_process", "runcon", "setenforce")) {
            File(bin, s).apply { writeText("#!/bin/sh\necho \"$s \$*\" >> $at/calls\n"); setExecutable(true) }
        }
        File(bin, "getenforce").apply { writeText("#!/bin/sh\necho Enforcing\n"); setExecutable(true) }
        // /dev/evodeck и /dev/evodeck-hold — там блокировки: без root (и в Git Bash) каталог в /dev не создать.
        for (d in listOf("dev", "dev-hold")) file(d).mkdirs()
        for (n in listOf(name, "evo-common.sh")) {
            file("apply/$n").writeText(File(assets, n).readText().replace("\r\n", "\n").replace(EvoDex.DIR, at).replace("/dev/evodeck", "$at/dev"))
        }
        file("drive.sh").writeText("PATH=\"$at/stubs:\$PATH\"; export PATH\nset -- ${args.joinToString(" ")}\ncd $at/apply && ${PosixShell.quoted} $at/apply/$name \"\$@\"\n")
        return PosixShell.run(file("drive.sh"))
    }

    private fun calls() = file("calls").takeIf { it.exists() }?.readText().orEmpty()

    @Test
    fun `scripts with empty dex neither launch nor open selinux window`() {
        val all = listOf(
            listOf("evo-car.sh", "get", "0x21400162") to "EVOCAR_FAIL evo.dex пуст",
            listOf("evo-adapter.sh", "set", "ID_X", "1") to "EVOADAPTER_FAIL evo.dex пуст",
            listOf("evo-audio-apply.sh", "list") to "APPLY_FAIL no evo.dex",
            listOf("evo-avas-apply.sh", "on") to "no evo.dex",
            listOf("evo-keys-apply.sh", "on") to "no evo.dex"
        )
        for ((cmd, text) in all) {
            for (n in listOf(StagedDex.AGENTS, StagedDex.APPLY)) file(n).writeBytes(ByteArray(0))
            val r = script(cmd[0], *cmd.drop(1).toTypedArray())
            assertEquals("$cmd: ${r.out}", 1, r.code)
            assertTrue("$cmd: ${r.out}", r.out.contains(text))
            assertEquals("$cmd", "", calls())
        }
    }

    @Test
    fun `script with whole dex still launches`() {
        script("evo-car.sh", "get", "0x21400162")
        assertTrue(calls(), calls().contains("app_process /system/bin EvoCar get 0x21400162"))
    }

    @Test
    fun `every script that launches a dex checks it is not empty`() {
        val launching = assets.listFiles()!!.filter { it.extension == "sh" && Regex("(?m)^[^#\n]*app_process /system/bin Evo").containsMatchIn(it.readText()) }
        assertEquals(7, launching.size)
        for (f in launching) {
            val t = f.readText()
            assertFalse("${f.name}: [ -f ] пропускает 0 байт", t.contains("[ -f \"\$DEX\" ]"))
            assertNotNull(f.name, Regex("""(?m)^\s*\[ -s "\${'$'}DEX" ] \|\| \{ .*exit 1; }""").find(t))
        }
    }
}
