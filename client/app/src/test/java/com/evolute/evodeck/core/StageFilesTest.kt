package com.evolute.evodeck.core

import com.evolute.evodeck.core.StageFiles.State
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Раскладка ассетов; команды машины выполняет настоящий sh. */
class StageFilesTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val assets = linkedMapOf(
        "evo-common.sh" to "LOGS=1\n".toByteArray(),
        "evo-modem-profiles.tsv" to "vid\tpid\n12d1\t1001\n".toByteArray(),
        "evo-keys-apply.sh" to "echo APPLY_OK\n".toByteArray(),
        "evo.dex" to ByteArray(5_000) { (it * 7).toByte() },
        "evo-inject64" to ByteArray(900) { 3 },
        "libevohook64.so" to ByteArray(700) { 4 },
        "readme.txt" to ByteArray(1)
    )
    private val items by lazy { StageFiles.plan(assets.keys.toList()) { assets.getValue(it) } }
    private val dir by lazy { File(tmp.root, "evodeck") }
    private val base by lazy { PosixShell.path(dir) }
    private val cache by lazy { tmp.newFolder("cache") }

    private val commands = ArrayList<String>()
    private val pushed = ArrayList<String>()
    private val notes = ArrayList<String>()
    private var transfer: (File, File) -> String? = { from, to -> from.copyTo(to, overwrite = true); null }
    private var shaMissing = false

    private val io = object : StageFiles.Io {
        override fun shell(cmd: String): ShellResult {
            commands += cmd
            val r = PosixShell.eval(tmp.root, if (shaMissing) "sha256sum() { return 127; }; $cmd" else cmd)
            return ShellResult(r.code, r.out)
        }

        override fun push(local: File, remote: String, mode: Int): String? {
            pushed += remote.removePrefix("$base/").substringBefore(".evo-tmp")
            return transfer(local, File(dir, remote.removePrefix("$base/")))
        }
    }

    @Before
    fun setUp() = PosixShell.require()

    private fun ensure(
        stamp: String = "149:1", full: Boolean = false, deadline: Deadline = Deadline.NONE,
        locked: (() -> Unit) -> Unit = { it() }, upgrade: () -> Unit = {}
    ) {
        commands.clear()
        pushed.clear()
        StageFiles.ensure(stamp, items, full, io, { assets.getValue(it) }, cache, deadline, locked, upgrade, { notes += it }, base)
    }

    private fun file(path: String) = File(dir, path)
    private fun assertAllGood() {
        for (i in items) assertArrayEquals(i.path, assets.getValue(i.asset), file(i.path).readBytes())
        assertEquals("временные файлы", emptyList<String>(), dir.walk().filter { "evo-tmp" in it.name }.map { it.name }.toList())
        assertEquals("копии в кэше", emptyList<String>(), cache.list()!!.toList())
    }

    @Test
    fun `empty machine gets every file and then costs one command`() {
        ensure()
        assertAllGood()
        assertEquals("149:1", file(".stage").readText())
        assertTrue("evo-inject64 запускаемый", file("bin/evo-inject64").canExecute())
        assertFalse("tsv только для чтения", file("apply/evo-modem-profiles.tsv").canExecute())
        assertEquals(items.map { it.path }, pushed)
        assertEquals(listOf("ассеты разложены: заменено 7, все 7 целы"), notes)
        ensure(locked = { error("целым файлам замок не нужен") })
        assertEquals(1, commands.size)
        assertEquals(1, notes.size)
    }

    /** 28.12.2026: метка верна, а скрипты пустые. */
    @Test
    fun `zero files under a valid stamp are healed`() {
        ensure()
        val zero = listOf("apply/evo-common.sh", "apply/evo-keys-apply.sh", "bin/evo-inject64")
        zero.forEach { file(it).writeBytes(ByteArray(0)) }
        file("agents/evo.dex").delete()
        ensure()
        assertAllGood()
        assertEquals("целое не трогаем", (zero + "agents/evo.dex").toSet(), pushed.toSet())
        assertTrue(notes.last(), notes.last().startsWith("ассеты были повреждены при верной метке (целых 3, пустых 3, нет 1, не совпало 0; пуст: apply/evo-common.sh"))
    }

    /** Те же нулевые копии в кэше приложения, которые раньше уходили на машину как готовые. */
    @Test
    fun `old local cache is never a source`() {
        for (n in listOf("evo-common.sh", "evo.dex")) File(cache, "stage_1_evodeck_$n").writeBytes(ByteArray(0))
        File(cache, "stage_1_evodeck_evo-inject64").writeBytes(ByteArray(900) { 9 })
        ensure()
        assertAllGood()
    }

    @Test
    fun `same size damage is found by the full check`() {
        ensure()
        file("apply/evo.dex").writeBytes(ByteArray(5_000))
        ensure()
        assertTrue("размер верный — быстрая проверка не видит", pushed.isEmpty())
        ensure(full = true)
        assertEquals(listOf("apply/evo.dex"), pushed)
        assertAllGood()
    }

    /** Перезагрузка или обрыв посреди раскладки: метки нет, готовое не перекладывается. */
    @Test
    fun `interrupted staging leaves no stamp and continues`() {
        ensure(stamp = "148:1")
        assets["evo.dex"] = ByteArray(6_000) { 5 }
        assets["evo-common.sh"] = "LOGS=2\n".toByteArray()
        assets["evo-inject64"] = ByteArray(901) { 6 }
        val good = transfer
        transfer = { from, to -> if ("evo.dex" in to.name) throw IOException("closed") else good(from, to) }
        val fresh = StageFiles.plan(assets.keys.toList()) { assets.getValue(it) }
        fun next() = StageFiles.ensure("149:1", fresh, false, io, { assets.getValue(it) }, cache, note = { notes += it }, base = base)
        assertThrows(IOException::class.java) { next() }
        assertFalse(file(".stage").exists())
        assertEquals("прежний файл цел", 5_000L, file("apply/evo.dex").length())
        transfer = good
        pushed.clear()
        next()
        assertEquals(listOf("apply/evo.dex", "agents/evo.dex", "bin/evo-inject64"), pushed)
        assertEquals("149:1", file(".stage").readText())
    }

    @Test
    fun `damaged transfer never replaces a file and never gets a stamp`() {
        ensure()
        file("apply/evo-common.sh").writeBytes(ByteArray(0))
        val good = transfer
        for (bad in listOf<(File, File) -> String?>(
            { _, to -> to.writeBytes(ByteArray(0)); null },
            { from, to -> to.writeBytes(ByteArray(from.length().toInt())); null },
            { _, _ -> "No space left on device" }
        )) {
            transfer = bad
            val e = assertThrows(StageFiles.Broken::class.java) { ensure() }
            assertTrue(e.message!!, "НЕ разложены — целых 6, пустых 1" in e.message!!)
            assertFalse(file(".stage").exists())
        }
        assertTrue(dir.walk().none { "evo-tmp" in it.name })
        transfer = good
        ensure()
        assertAllGood()
    }

    @Test
    fun `upgrade removes old assets after stopping them and keeps state`() {
        ensure()
        val old = listOf("apply/evo-gone.sh", "agents/old.dex", "bin/libold.so")
        val state = listOf("apply/status-keys", "apply/killed", "apply/sysrq-on", "apply/early-suspend", "run/x.pid", "logs/a.log")
        (old + state).forEach { file(it).writeText("x") }
        ensure(stamp = "150:2", upgrade = { assertTrue("остановка до удаления", file("apply/evo-gone.sh").exists()) })
        old.forEach { assertFalse(it, file(it).exists()) }
        state.forEach { assertTrue(it, file(it).exists()) }
        assertTrue("совпавшее не перезаливаем", pushed.isEmpty())
        assertEquals("150:2", file(".stage").readText())
    }

    @Test
    fun `other process finished while we waited`() {
        ensure()
        file(".stage").delete()
        ensure(locked = { block -> file(".stage").writeText("149:1"); block() }, upgrade = { error("уже разложено") })
        assertEquals(2, commands.size)
        assertTrue(pushed.isEmpty())
    }

    @Test
    fun `deadline stops between files`() {
        var now = 0L
        val good = transfer
        transfer = { a, b -> now += 40; good(a, b) }
        val e = assertThrows(IOException::class.java) { ensure(deadline = Deadline.after(100, { now }, {})) }
        assertFalse("нехватка времени — не порча", e is StageFiles.Broken)
        assertEquals(3, pushed.size)
        assertFalse(file(".stage").exists())
        ensure()
        assertEquals(4, pushed.size)
        assertAllGood()
    }

    @Test
    fun `machine without sha256sum is checked by size`() {
        shaMissing = true
        ensure(full = true)
        file("apply/evo-common.sh").writeBytes(ByteArray(0))
        ensure(full = true)
        assertEquals(listOf("apply/evo-common.sh"), pushed)
        assertAllGood()
    }

    @Test
    fun `cut answer is not missing files`() {
        assertNull(StageFiles.parse("S|149:1\nZ|7|apply/evo-common.sh", items, false))
        val cut = object : StageFiles.Io by io { override fun shell(cmd: String) = ShellResult(0, "S|149:1\n") }
        val e = assertThrows(IOException::class.java) {
            StageFiles.ensure("149:1", items, false, cut, { assets.getValue(it) }, cache, base = base)
        }
        assertTrue(e.message!!, "оборван" in e.message!!)
        assertTrue(pushed.isEmpty())
    }

    /** sha256sum не прочитал один файл — это порча, а не «нет sha256sum». */
    @Test
    fun `file without a hash among hashed ones is bad`() {
        val out = "S|149:1\n" + items.joinToString("") { "Z|${it.size}|${it.path}\n" } +
            items.drop(1).joinToString("") { "${it.sha}  ${it.path}\n" } + "EVO_STAGE_END\n"
        assertEquals(mapOf(items[0].path to State.DIFFERENT), StageFiles.parse(out, items, true)!!.bad)
    }

    @Test
    fun `empty asset in the apk is refused`() {
        assertThrows(StageFiles.Broken::class.java) { StageFiles.plan(listOf("a.sh")) { ByteArray(0) } }
        assertThrows(StageFiles.Broken::class.java) { StageFiles.plan(emptyList()) { ByteArray(0) } }
    }

    /** Замок держит другая JVM — так же, как `:cluster` и `:guard` держат его для `main`. */
    @Test
    fun `lock works between processes and dies with the owner`() {
        val lock = File(tmp.root, "stage.lock")
        val p = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, LockHolder::class.java.name, lock.path)
            .apply { environment()["CLASSPATH"] = System.getProperty("java.class.path") }
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            assertEquals("locked", p.inputStream.bufferedReader().readLine())
            var ran = false
            val e = assertThrows(IOException::class.java) { StageFiles.acrossProcesses(lock, Deadline.after(500)) { ran = true } }
            assertTrue(e.message!!, "другой процесс" in e.message!!)
            assertFalse(ran)
            p.destroyForcibly().waitFor()
            StageFiles.acrossProcesses(lock, Deadline.after(5_000)) { ran = true }
            assertTrue(ran)
        } finally {
            p.destroyForcibly()
        }
    }

    @Test
    fun `lock file that cannot be opened does not block staging`() {
        var ran = false
        StageFiles.acrossProcesses(File(tmp.root, "no/such/dir/lock"), Deadline.after(500)) { ran = true }
        assertTrue(ran)
    }

    /** Раздел собирает команда пакета логов: проверяем вместе с её форматом. */
    @Test
    fun `log summary counts good empty and missing`() {
        ensure()
        file("apply/evo-common.sh").writeBytes(ByteArray(0))
        file("agents/evo.dex").delete()
        file("apply/evo.dex").writeBytes(ByteArray(5_000))
        file("kmod/usbserial.ko").writeBytes(ByteArray(3))
        val kmodItem = StageFiles.plan(listOf("evo-usbserial.ko")) { ByteArray(3) }
        val raw = PosixShell.eval(
            tmp.root,
            "echo '=== evodeck files'; cd $base && sha256sum evo.dex evo.dex.version apply/* bin/* agents/* kmod/* 2>/dev/null | awk '{print substr(\$1,1,12), \$2}'; echo '=== adapter ids'"
        ).out
        assertEquals(
            "целых 5, пустых 1, нет 1, не совпало 1; пуст: apply/evo-common.sh; нет: agents/evo.dex; не совпал: apply/evo.dex",
            StageFiles.compare(raw, items + kmodItem)
        )
        assertTrue(StageFiles.compare(raw.substringBefore("=== adapter"), items).startsWith("не сверены"))
        val diagSrc = File("src/main/java/com/evolute/evodeck/core/DeviceDiag.kt").let { if (it.exists()) it else File("app", it.path) }.readText()
        assertTrue(diagSrc.contains("echo '=== evodeck files'; cd \$DIR 2>/dev/null && sha256sum "))
        assertTrue("sha256sum в DeviceDiag должен включать kmod/*", diagSrc.contains("agents/* kmod/*"))
    }

    @Test
    fun kernelModuleAssetIsStagedUnderModuleName() {
        val item = StageFiles.plan(listOf("evo-ppp_async.ko")) { byteArrayOf(1) }.single()
        assertEquals("kmod/ppp_async.ko", item.path)
        val wwan = StageFiles.plan(listOf("evo-usb_wwan.ko")) { byteArrayOf(1) }.single()
        assertEquals("kmod/usb_wwan.ko", wwan.path)
        val serial = StageFiles.plan(listOf("evo-usbserial.ko")) { byteArrayOf(1) }.single()
        assertEquals("kmod/usbserial.ko", serial.path)
        val option = StageFiles.plan(listOf("evo-option.ko")) { byteArrayOf(1) }.single()
        assertEquals("kmod/option.ko", option.path)
    }

    @Test
    fun `kernel modules are covered by look and purge commands`() {
        val kmodItems = StageFiles.plan(listOf("evo-option.ko", "evo-ppp_async.ko")) { byteArrayOf(1) }
        val look = StageFiles.lookCommand(kmodItems, full = true)
        assertTrue(look, look.contains("kmod/option.ko"))
        assertTrue(look, look.contains("kmod/ppp_async.ko"))
        val purge = StageFiles.purgeCommand(kmodItems)
        assertTrue(purge, purge.contains("keepk=' kmod/option.ko kmod/ppp_async.ko '"))
    }
}

/** Отдельный процесс, который взял замок и не отдаёт. */
object LockHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        val lock = RandomAccessFile(args[0], "rw").channel.lock()
        println("locked")
        Thread.sleep(60_000)
        lock.release()
    }
}