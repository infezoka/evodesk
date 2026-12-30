package com.evolute.evodeck.core

import com.evolute.evodeck.core.EvoDexGuard.Outcome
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

/** Проверка `evo.dex` при старте: команды выполняет настоящий sh над временным каталогом вместо `/data/local/tmp/evodeck`. */
class EvoDexGuardTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val dex = ByteArray(5_000) { (it * 7).toByte() }
    private val want = EvoDexGuard.Want(dex.size.toLong(), EvoDex.sha256(dex), 138)
    private val all = listOf(EvoDexGuard.MAIN) + EvoDexGuard.STAGED

    private lateinit var dir: File
    private lateinit var local: File
    private val commands = ArrayList<String>()
    private val journal = ArrayList<String>()
    private var seen = ""
    private var repairs = 0

    @Before
    fun setUp() {
        dir = tmp.newFolder("evodeck")
        local = tmp.newFile("local.dex").apply { writeBytes(dex) }
        for (name in all) file(name).apply { parentFile!!.mkdirs(); writeBytes(dex) }
        file("evo.dex.version").writeText(want.marker + "\n")
        file(".stage").writeText("138:1798300000000")
    }

    private fun file(name: String) = File(dir, name)

    private fun shell(cmd: String): ShellResult {
        commands += cmd
        val r = PosixShell.eval(tmp.root, cmd.replace(EvoDex.DIR, PosixShell.path(dir)))
        return ShellResult(r.code, r.out)
    }

    /** Как в приложении: чинит настоящий [EvoDex.sync], журнал — через [EvoDex.Log]. */
    private fun repair(push: Boolean = true): Boolean {
        repairs++
        var why = ""
        val ok = EvoDex.sync(local, want.marker, want.sha, ::shell, { f, remote, _ ->
            if (push) File(remote.replace(EvoDex.DIR, dir.path)).writeBytes(f.readBytes())
            push
        }, { why = it })
        EvoDex.Log { journal += it }.result(ok, why)
        return ok
    }

    private fun guard(push: Boolean = true, connect: () -> Unit = {}, sh: (String) -> ShellResult = ::shell): Outcome {
        PosixShell.require()
        return EvoDexGuard.run(want, connect, sh, { repair(push) }, { seen = it }, { journal += "evo.dex: $it" })
    }

    private fun assertAllWhole() {
        for (name in all) assertArrayEquals(name, dex, file(name).readBytes())
        assertEquals(want.marker, file("evo.dex.version").readText().trim())
        assertTrue("временных файлов нет", dir.walk().none { ".tmp." in it.name || "evo-tmp" in it.name })
    }

    @Test
    fun `whole files cost one read only command and no journal line`() {
        assertEquals(Outcome.OK, guard())
        assertEquals(listOf(EvoDexGuard.inspectCommand()), commands)
        assertEquals(0, repairs)
        assertTrue(journal.isEmpty())
        assertEquals("все три названы", 3, seen.lines().count { it.endsWith(": цел") })
    }

    @Test
    fun `right marker and zero byte file is repaired before evocar`() {
        file(EvoDexGuard.MAIN).writeBytes(ByteArray(0))
        assertEquals(Outcome.REPAIRED, guard())
        assertAllWhole()
        assertEquals(listOf("evo.dex: файл был повреждён (0 Б вместо 5000), переложен, 5000 Б"), journal)
        assertTrue("в пакет логов — состояние до починки: $seen", seen.contains("маркер верный") && seen.contains("evo.dex: 0 Б вместо 5000"))
        assertEquals("второй проход уже ничего не делает", Outcome.OK, guard())
    }

    @Test
    fun `right marker and size but foreign sha256 is repaired`() {
        file(EvoDexGuard.MAIN).writeBytes(ByteArray(dex.size))
        assertEquals(Outcome.REPAIRED, guard())
        assertAllWhole()
        assertEquals(listOf("evo.dex: файл был повреждён (размер верный, sha256 чужой), переложен, 5000 Б"), journal)
    }

    @Test
    fun `missing file and update are laid out too`() {
        file(EvoDexGuard.MAIN).delete()
        assertEquals(Outcome.REPAIRED, guard())
        file("evo.dex.version").writeText("${want.sha}-137\n")
        assertEquals(Outcome.REPAIRED, guard())
        assertAllWhole()
        assertEquals("обновление поломкой не называем", "evo.dex: разложен, 5000 Б", journal.last())
    }

    /** Климат, кнопки руля и AVAS запускаются с agents/evo.dex: метка stage верная, и сама раскладка файл уже не проверит. */
    @Test
    fun `damaged staged copies are restored from the verified file`() {
        file("agents/evo.dex").writeBytes(ByteArray(0))
        file("apply/evo.dex").writeBytes(ByteArray(dex.size))
        assertEquals(Outcome.REPAIRED, guard())
        assertAllWhole()
        assertEquals(
            listOf(
                "evo.dex: копия agents/evo.dex была повреждена (0 Б вместо 5000), восстановлена",
                "evo.dex: копия apply/evo.dex была повреждена (размер верный, содержимое чужое), восстановлена"
            ), journal
        )
    }

    /** После обновления в agents/ законно лежит прошлая версия, пока её не заменит stage(). */
    @Test
    fun `staging in progress is not damage`() {
        for (stamp in listOf("137:1", null)) {
            if (stamp == null) file(".stage").delete() else file(".stage").writeText(stamp)
            file("agents/evo.dex").writeText("old")
            assertEquals(Outcome.OK, guard())
            assertEquals("old", file("agents/evo.dex").readText())
        }
        assertTrue(journal.isEmpty())
    }

    @Test
    fun `failed repair is reported as failure and never spreads the bad file`() {
        file(EvoDexGuard.MAIN).writeBytes(ByteArray(0))
        file("agents/evo.dex").writeBytes(ByteArray(0))
        assertEquals(Outcome.FAILED, guard(push = false))
        assertTrue(journal.single().startsWith("evo.dex: НЕ разложен, попытка 1 — файл был повреждён (0 Б вместо 5000), ADB не передал файл"))
        assertTrue("с негодного файла не копируем", commands.none { it.startsWith("cp ") })
    }

    @Test
    fun `no adb and broken answer are not called damage`() {
        assertEquals(Outcome.NO_ADB, guard(connect = { throw IOException("refused") }))
        assertEquals(Outcome.NO_ADB, guard(sh = { throw IOException("timeout") }))
        assertEquals(Outcome.NO_ADB, guard(sh = { ShellResult(0, "M|${want.marker}\nS|138:1\n") }))
        assertEquals(0, repairs)
        assertTrue(journal.isEmpty())
    }

    @Test
    fun `adb lost after repair is not success`() {
        file(EvoDexGuard.MAIN).writeBytes(ByteArray(0))
        var inspects = 0
        assertEquals(Outcome.FAILED, guard(sh = {
            if (it == EvoDexGuard.inspectCommand() && ++inspects > 1) throw IOException("closed")
            shell(it)
        }))
    }

    /** Файл с тем же размером, чью sha256 не удалось прочитать, раньше считался целым. */
    @Test
    fun `unread sha256 does not confirm the file`() {
        fun sync(sha: (String) -> ShellResult) =
            EvoDex.sync(local, want.marker, want.sha, { if (it.startsWith("sha256sum")) sha(it) else shell(it) }, { _, _, _ -> false })
        PosixShell.require()
        assertTrue(sync(::shell))
        assertTrue("команды нет в прошивке — хватит размера", sync { ShellResult(127, "") })
        assertFalse("ошибка чтения", sync { ShellResult(1, "") })
        assertTrue("обрыв ADB", runCatching { sync { throw IOException("closed") } }.isFailure)
    }

    @Test
    fun `retries are rare and finite`() {
        fun run(o: Outcome): Pair<List<Long>, EvoDexGuard.Retry> {
            val r = EvoDexGuard.Retry()
            return generateSequence { r.next(o) }.take(1_000).toList() to r
        }
        val (repairs, failed) = run(Outcome.FAILED)
        assertEquals(listOf(10_000L, 30_000L, 60_000L, 120_000L, 300_000L), repairs)
        assertTrue(failed.gaveUp!!.contains("НЕ восстановлен за 6 попыток"))
        val (waits, noAdb) = run(Outcome.NO_ADB)
        assertTrue("${waits.size}", waits.size in 10..16 && waits.sum() <= EvoDexGuard.Retry.ADB_WAIT_MS)
        assertEquals("не чаще раза в минуту, когда ясно, что ADB нет", 60_000L, waits.last())
        assertTrue(noAdb.gaveUp!!.contains("ADB не отвечал 10 мин"))
        for (o in listOf(Outcome.OK, Outcome.REPAIRED)) {
            val (none, r) = run(o)
            assertTrue(none.isEmpty())
            assertNull(r.gaveUp)
        }
    }

    @Test
    fun `only the main process checks`() {
        val pkg = "com.evolute.evodeck"
        assertTrue(EvoDexGuard.isMain(pkg, pkg))
        assertTrue(EvoDexGuard.isMain(null, pkg))
        assertFalse(EvoDexGuard.isMain("$pkg:cluster", pkg))
        assertFalse(EvoDexGuard.isMain("$pkg:guard", pkg))
    }

    @Test
    fun `wired into start and logs without telling the stream that dex is ready`() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        fun src(name: String) = File(root, "com/evolute/evodeck/$name").readText()
        assertTrue(src("EvoApplication.kt").contains("whenUnlocked { com.evolute.evodeck.core.EvoDexGuard.start(this) }"))
        val guard = src("core/EvoDexGuard.kt")
        assertTrue("проверка не на главном потоке", guard.contains("CoroutineScope(SupervisorJob() + Dispatchers.IO).launch"))
        for (bad in listOf("dexPrepared", "ensureAdb", "SelinuxWindow", "app_process")) assertFalse(bad, guard.contains(bad))
        val diag = src("core/DeviceDiag.kt")
        val check = diag.indexOf("EvoDexGuard.refreshForLogs()")
        assertTrue("до снимка свойств: он сам чинит файл", check in 0 until diag.indexOf("CompatRuntime.refreshForLogs()"))
        assertNotNull(EvoDexGuard.parse("M|\nS|\nEVO_DEX_END\n"))
    }
}
