package com.evolute.evodeck.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Раскладка `evo.dex` на устройство: общий файл нельзя писать параллельно, а
 * совпавший маркер версии не гарантирует, что файл цел (регрессия 1.135: 0 байт
 * при верном маркере → `EvoCar` падал с ClassNotFoundException, пропадали
 * «Статистика» и температура ОЖ).
 */
class EvoDexSyncTest {

    private class FakeRemote {
        val files = HashMap<String, ByteArray>()
        var failPush = false
        var transform: (ByteArray) -> ByteArray = { it }
        var pushes = 0
        val moved = ArrayList<String>()

        fun shell(cmd: String): ShellResult {
            val p = cmd.trim()
            return when {
                p.startsWith("mkdir -p ") -> ShellResult(0, "")
                p == "cat ${EvoDex.DIR}/evo.dex.version 2>/dev/null" -> {
                    val b = files["${EvoDex.DIR}/evo.dex.version"]
                    if (b == null) ShellResult(1, "") else ShellResult(0, String(b) + "\n")
                }
                p.startsWith("wc -c < ") -> {
                    val path = p.removePrefix("wc -c < ").removeSuffix(" 2>/dev/null")
                    val b = files[path]
                    if (b == null) ShellResult(1, "") else ShellResult(0, "${b.size}\n")
                }
                p.startsWith("chmod 644 ") -> {
                    val path = p.removePrefix("chmod 644 ")
                    if (files.containsKey(path)) ShellResult(0, "") else ShellResult(1, "")
                }
                p.startsWith("sha256sum ") -> {
                    val path = p.removePrefix("sha256sum ").removeSuffix(" 2>/dev/null")
                    val b = files[path] ?: return ShellResult(1, "")
                    ShellResult(0, "${sha(b)}  $path\n")
                }
                p.startsWith("mv -f ") -> {
                    val parts = p.split(" ")
                    val src = parts[2]
                    val dst = parts[3]
                    val b = files.remove(src) ?: return ShellResult(1, "")
                    files[dst] = b
                    moved += "$src -> $dst"
                    ShellResult(0, "")
                }
                p.startsWith("printf '%s\\n' '") -> {
                    val re = Regex("^printf '%s\\\\n' '([^']*)' > (\\S+) && mv -f (\\S+) (\\S+)$")
                    val m = re.matchEntire(p) ?: return ShellResult(1, "")
                    val (value, tmp, from, to) = m.destructured
                    if (from != tmp) return ShellResult(1, "")
                    files[tmp] = value.toByteArray()
                    val b = files.remove(tmp) ?: return ShellResult(1, "")
                    files[to] = b
                    ShellResult(0, "")
                }
                p.startsWith("rm -f ") -> {
                    p.removePrefix("rm -f ").split(" ").forEach { files.remove(it) }
                    ShellResult(0, "")
                }
                else -> error("unexpected shell command: $p")
            }
        }

        fun push(file: File, remote: String, mode: Int): Boolean {
            pushes++
            if (failPush) return false
            files[remote] = transform(file.readBytes())
            return true
        }

        private fun sha(b: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }

    private fun remote(): FakeRemote = FakeRemote()

    private fun local(content: ByteArray = "dex-content-v136".toByteArray()): File =
        File.createTempFile("evo-test", ".dex").apply { writeBytes(content); deleteOnExit() }

    private fun marker(local: File): String = "${EvoDex.sha256(local)}-136"

    @Test
    fun `matching marker and size skips push`() {
        val f = local()
        val r = remote()
        val m = marker(f)
        r.files[EvoDex.DEX] = f.readBytes()
        r.files["${EvoDex.DIR}/evo.dex.version"] = m.toByteArray()
        assertTrue(EvoDex.sync(f, m, EvoDex.sha256(f), r::shell, r::push))
        assertEquals(0, r.pushes)
    }

    @Test
    fun `zero byte dex with matching marker is repaired`() {
        val f = local()
        val r = remote()
        val m = marker(f)
        r.files[EvoDex.DEX] = ByteArray(0)
        r.files["${EvoDex.DIR}/evo.dex.version"] = m.toByteArray()
        assertTrue(EvoDex.sync(f, m, EvoDex.sha256(f), r::shell, r::push))
        assertEquals(1, r.pushes)
        assertArrayEquals(f.readBytes(), r.files[EvoDex.DEX])
        assertEquals(m, String(r.files["${EvoDex.DIR}/evo.dex.version"]!!))
        assertTrue("файл заменяется только через временный", r.moved.any { " -> ${EvoDex.DEX}" in it && ".tmp." in it })
        assertTrue(r.files.keys.none { it.contains(".tmp.") })
    }

    @Test
    fun `fresh device gets complete dex and marker`() {
        val f = local()
        val r = remote()
        val m = marker(f)
        assertTrue(EvoDex.sync(f, m, EvoDex.sha256(f), r::shell, r::push))
        assertArrayEquals(f.readBytes(), r.files[EvoDex.DEX])
        assertEquals(m, String(r.files["${EvoDex.DIR}/evo.dex.version"]!!))
    }

    @Test
    fun `old marker triggers rewrite`() {
        val f = local("new-dex".toByteArray())
        val r = remote()
        val m = marker(f)
        r.files[EvoDex.DEX] = "old-dex".toByteArray()
        r.files["${EvoDex.DIR}/evo.dex.version"] = "${EvoDex.sha256(f)}-135".toByteArray()
        assertTrue(EvoDex.sync(f, m, EvoDex.sha256(f), r::shell, r::push))
        assertArrayEquals(f.readBytes(), r.files[EvoDex.DEX])
        assertEquals(m, String(r.files["${EvoDex.DIR}/evo.dex.version"]!!))
    }

    @Test
    fun `failed push keeps old files and does not write marker`() {
        val f = local()
        val r = remote()
        val m = marker(f)
        r.failPush = true
        assertFalse(EvoDex.sync(f, m, EvoDex.sha256(f), r::shell, r::push))
        assertNull(r.files[EvoDex.DEX])
        assertNull(r.files["${EvoDex.DIR}/evo.dex.version"])
    }

    @Test
    fun `truncated push is rejected before rename`() {
        val f = local()
        val r = remote()
        val m = marker(f)
        val old = "старый-целый".toByteArray()
        r.files[EvoDex.DEX] = old
        r.files["${EvoDex.DIR}/evo.dex.version"] = "old-marker-135".toByteArray()
        r.transform = { it.copyOf(it.size / 2) }
        assertFalse(EvoDex.sync(f, m, EvoDex.sha256(f), r::shell, r::push))
        assertArrayEquals(old, r.files[EvoDex.DEX])
        assertEquals("old-marker-135", String(r.files["${EvoDex.DIR}/evo.dex.version"]!!))
        assertTrue(r.files.keys.none { it.contains(".tmp.") })
    }

    @Test
    fun `same size with wrong sha256 is rejected`() {
        val f = local()
        val r = remote()
        val m = marker(f)
        r.transform = { it.reversedArray() }
        assertFalse(EvoDex.sync(f, m, EvoDex.sha256(f), r::shell, r::push))
        assertNull(r.files[EvoDex.DEX])
        assertNull(r.files["${EvoDex.DIR}/evo.dex.version"])
    }

    /** Размер совпал, а содержимое нет: так выглядит файл после обрыва питания. Маркер при этом верный. */
    @Test
    fun `same size garbage with matching marker is repaired`() {
        val f = local()
        val r = remote()
        val m = marker(f)
        r.files[EvoDex.DEX] = ByteArray(f.length().toInt())
        r.files["${EvoDex.DIR}/evo.dex.version"] = m.toByteArray()
        assertTrue(EvoDex.sync(f, m, EvoDex.sha256(f), r::shell, r::push))
        assertArrayEquals(f.readBytes(), r.files[EvoDex.DEX])
    }

    // ---- причина в журнале ----

    private fun notes(r: FakeRemote, f: File = local(), m: String = marker(f)): List<String> {
        val out = ArrayList<String>()
        EvoDex.sync(f, m, EvoDex.sha256(f), r::shell, r::push) { out += it }
        return out
    }

    @Test
    fun `every failure and repair is explained`() {
        val f = local()
        val m = marker(f)
        val size = f.length()
        assertEquals(listOf("разложен, $size Б"), notes(remote(), f, m))
        val broken = remote().apply {
            files[EvoDex.DEX] = ByteArray(0)
            files["${EvoDex.DIR}/evo.dex.version"] = m.toByteArray()
        }
        assertEquals(listOf("файл был повреждён (0 Б вместо $size), переложен, $size Б"), notes(broken, f, m))
        assertEquals("целый файл журнал не засоряет", emptyList<String>(), notes(broken, f, m))
        assertEquals(listOf("ADB не передал файл"), notes(remote().apply { failPush = true }, f, m))
        assertEquals(listOf("передан не целиком: 3 Б из $size"), notes(remote().apply { transform = { it.copyOf(3) } }, f, m))
        assertEquals(listOf("передан с ошибкой: не сошёлся sha256"), notes(remote().apply { transform = { it.reversedArray() } }, f, m))
        assertEquals(listOf("в APK пустой evo.dex"), notes(remote(), local(ByteArray(0)), m))
    }

    @Test
    fun `journal names the reason once and then rarely`() {
        val out = ArrayList<String>()
        val log = EvoDex.Log { out += it }
        log.result(true, "")
        assertTrue("обычная проверка молчит", out.isEmpty())
        repeat(EvoDex.Log.EVERY + 1) { log.result(false, "ADB не передал файл: No space left on device") }
        assertEquals(
            listOf(
                "evo.dex: НЕ разложен, попытка 1 — ADB не передал файл: No space left on device",
                "evo.dex: НЕ разложен, попытка ${EvoDex.Log.EVERY} — ADB не передал файл: No space left on device"
            ), out
        )
        out.clear()
        log.result(false, "ошибка: Socket\nclosed")
        log.result(true, "разложен, 5 Б")
        log.result(true, "")
        assertEquals(
            listOf(
                "evo.dex: НЕ разложен, попытка ${EvoDex.Log.EVERY + 2} — ошибка: Socket closed",
                "evo.dex: разложен, 5 Б (после отказов: ${EvoDex.Log.EVERY + 2})"
            ), out
        )
    }

    // ---- поток сигналов ----

    /** 26.12.2026: 30 с между попытками при пустом dex. Теперь не дольше 5 с, а сам EvoCar стартует без накопленной паузы. */
    @Test
    fun `missing dex does not wait 30 seconds`() {
        val r = VehicleGateway.Reconnect()
        repeat(8) { r.next(noDex = false, sessionMs = 100) }
        assertEquals("падения EvoCar — как раньше", 30_000L, r.next(noDex = false, sessionMs = 100))
        val waits = List(6) { r.next(noDex = true, sessionMs = 100) }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 5_000L, 5_000L, 5_000L), waits)
        assertEquals("dex появился — без накопленной паузы", 500L, r.next(noDex = false, sessionMs = 100))
        assertEquals(1_000L, r.next(noDex = false, sessionMs = 100))
        assertEquals("долгая сессия сбрасывает паузу", 500L, r.next(noDex = false, sessionMs = 60_001))
    }

    /** Без dex EvoCar не запускаем (exit 134), а после его падения файл проверяем заново, а не верим старой проверке. */
    @Test
    fun `evocar needs a verified dex and rechecks it after a crash`() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val gw = File(root, "com/evolute/evodeck/core/VehicleGateway.kt").readText()
        val gate = gw.indexOf("if (!dexPrepared) return@withContext End.NoDex")
        assertTrue(gate > gw.indexOf("dexPrepared = EvoDex.ensure(ctx, adb)"))
        assertTrue("отказ раньше запуска EvoCar", gate < gw.indexOf("adb.openShell(cmd)"))
        assertTrue(gw.contains("if (end is End.Exited && end.code != 0) dexPrepared = false"))
    }

    @Test
    fun `failed dex deployment is retried on next stream attempt`() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val gw = File(root, "com/evolute/evodeck/core/VehicleGateway.kt").readText()
        assertTrue(gw.contains("dexPrepared = EvoDex.ensure(ctx, adb)"))
        assertTrue(gw.contains("dexPrepared = EvoDex.ensure(app, adb)"))
        assertFalse(gw.contains("dexPrepared = true"))
    }

    @Test
    fun `local cache is unique per call and install is locked`() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val src = File(root, "com/evolute/evodeck/core/EvoDex.kt").readText()
        assertTrue(src.contains("synchronized(LOCK)"))
        assertTrue(src.contains("File.createTempFile(\"evo\", \".dex\", ctx.cacheDir)"))
        assertFalse("общий cache/evo.dex больше не пишется", src.contains("File(ctx.cacheDir, \"evo.dex\")"))
        assertTrue("на устройство кладётся временный файл", src.contains("val tmp = \"\$DEX.tmp."))
        assertTrue("маркер пишется только после подмены", src.indexOf("mv -f " + "$" + "tmp " + "$" + "DEX") < src.indexOf("printf '%s"))
        assertTrue(src.contains("sha256sum " + "$" + "path"))
    }
}
