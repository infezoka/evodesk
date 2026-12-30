package com.evolute.evodeck.core

import com.evolute.evodeck.core.fogbrake.CarServeLink
import com.evolute.evodeck.core.fogbrake.ServePort
import dadb.AdbShellStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Отказ раскладки `evo.dex`: никто не запускает `app_process`, причина доходит до журнала и до вызвавшего. */
class EvoDexLaunchTest {

    private val refusal = EvoDex.refused("EvoCar", "ADB не передал файл: No space left on device")

    private class Port(var dex: String?) : ServePort {
        val calls = CopyOnWriteArrayList<String>()
        override fun connect() { calls += "connect" }
        override fun dexRefusal(): String? { calls += "dex"; return dex }
        override fun window(): SelinuxWindow? { calls += "window"; return null }
        override fun open(cmd: String): AdbShellStream { calls += "open $cmd"; throw IOException("запущен") }
        override fun close() { calls += "close" }
    }

    private fun run(port: Port): Pair<CarServeLink, List<String>> {
        val faults = CopyOnWriteArrayList<String>()
        val l = CarServeLink(port, onEvent = {}, onFault = { faults += it })
        l.start()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!l.dead) {
            assertTrue("мост не остановился", System.nanoTime() < end)
            Thread.sleep(5)
        }
        // onFault из обрыва приходит сразу после dead.
        while (faults.isEmpty() && System.nanoTime() < end) Thread.sleep(5)
        return l to faults
    }

    @Test
    fun `fog bridge does not start evocar without dex`() {
        val port = Port(refusal)
        val (l, faults) = run(port)
        assertEquals("ни окна SELinux, ни EvoCar", listOf("connect", "dex", "close"), port.calls.toList())
        assertEquals(listOf(refusal), faults)
        assertEquals("причину видит и тот, кто ждёт мост", refusal, l.notStarted)
        assertFalse(l.ready)
    }

    @Test
    fun `fog bridge starts evocar once dex is ready`() {
        val port = Port(refusal)
        run(port)
        port.dex = null
        port.calls.clear()
        val (l, faults) = run(port)
        assertEquals("open CLASSPATH=${EvoDex.DEX} app_process /system/bin EvoCar serve", port.calls[2])
        assertEquals(listOf("ADB: запущен"), faults)
        assertNull("обрыв — не отказ раскладки", l.notStarted)
    }

    @Test
    fun `refusals are journaled once per reason and again after success`() {
        val out = ArrayList<String>()
        val r = EvoDex.Refusals { out += it }
        repeat(19) { r.note("ПТФ-стоп", refusal) }
        r.note("Климат", refusal)
        assertEquals(listOf("ПТФ-стоп: $refusal", "Климат: $refusal"), out)
        r.note("ПТФ-стоп", refusal)
        assertEquals("ПТФ-стоп: $refusal (повтор 20)", out.last())
        r.note("ПТФ-стоп", "другая")
        r.note("ПТФ-стоп", null)
        r.note("ПТФ-стоп", "другая")
        assertEquals(listOf("ПТФ-стоп: другая", "ПТФ-стоп: другая"), out.takeLast(2))
        assertTrue(refusal, refusal.contains("EvoCar не запускаю") && refusal.contains("No space left"))
    }

    // ---- исходники: новый запуск без проверки не должен пройти незамеченным

    private val main = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
    private val sources by lazy { main.walk().filter { it.extension == "kt" }.associate { it.name to it.readText().replace("\r\n", "\n") } }
    private fun src(name: String) = sources.getValue(name)
    private fun String.code() = lineSequence().filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("//") || t.startsWith("/*") } }.joinToString("\n")

    @Test
    fun `result of dex check is never dropped`() {
        val bare = Regex("""(?m)^\s*(runCatching \{ )?(EvoDex\.(ensure|prepare|refusal)|StagedDex\.prepare)\([^()\n]*\)( })?$""")
        // Последнее выражение лямбды repair — это и есть её ответ.
        val found = sources.flatMap { (n, t) -> bare.findAll(t).map { "$n: ${it.value.trim()}" } } -
            setOf("EvoDexGuard.kt: EvoDex.ensure(app, adb)", "HvacDaemon.kt: StagedDex.prepare(ctx, a, StagedDex.AGENTS)")
        assertEquals(emptyList<String>(), found)
        assertTrue(src("EvoDexGuard.kt").contains("if (!repair()) return Outcome.FAILED"))
        assertTrue(src("HvacDaemon.kt").contains("val why = try {\n            StagedDex.prepare(ctx, a, StagedDex.AGENTS)"))
    }

    /** Все места, где собирается команда с `app_process`. Новое — добавить сюда вместе с проверкой. */
    @Test
    fun `every app_process launch is known and guarded`() {
        val launch = Regex("""app_process /system/bin (Evo|Qnx)""")
        val known = mapOf(
            // Команду потока и снимка собирает EvoCarLaunch, запускает только VehicleGateway — проверка у него.
            "EvoCarLaunch.kt" to "fun command(args: String, inWindow: Boolean",
            "CompatRuntime.kt" to "EvoDex.refusal(app, adb)?.let { error(it) }",
            "CarServeLink.kt" to "port.dexRefusal()?.let { why ->",
            "LearnLink.kt" to "object LearnProtocol",
            "EvodJob.kt" to "[ ! -s \${EvoDex.DEX} ]",
            "HvacDaemon.kt" to "readyToLaunch(first) ?: return false",
            "DeviceDiag.kt" to "\${EvoDex.SHELL_OK} ||"
        )
        val found = sources.filterValues { launch.containsMatchIn(it.code().replace("[a]pp_process", "")) }.keys
        assertEquals(known.keys, found)
        for ((n, guard) in known) assertTrue("$n: нет проверки «$guard»", src(n).contains(guard))
        assertEquals(setOf("VehicleGateway.kt"), sources.filterValues { it.code().contains("EvoCarLaunch.command(") }.keys)
        assertTrue(src("VehicleGateway.kt").contains("if (!dexPrepared) return@withContext End.NoDex"))
    }

    private fun String.before(guard: String, launch: String) {
        val g = indexOf(guard)
        assertTrue("$guard → $launch", g >= 0 && g < indexOf(launch))
    }

    @Test
    fun `check comes before launch and before selinux window`() {
        val dump = src("VehicleGateway.kt").substringAfter("suspend fun captureDump(").substringBefore("fun dumpDiff(")
        for (launch in listOf("SelinuxWindow.open(", "EvoCarLaunch.command(\"dump\"")) dump.before("if (!dexPrepared) error(EvoDex.refused(\"EvoCar\", why))", launch)
        assertFalse("прошлой проверке не верим", dump.contains("if (!dexPrepared) {"))
        src("CompatRuntime.kt").substringAfter("private fun dump(").before("EvoDex.refusal(app, adb)?.let", "EvoCar \$args")
        src("LearnReader.kt").substringAfter("class AdbLearnPort").before("throw IOException(why)", "openShell(LearnProtocol.command(EvoDex.DEX))")
        val hvac = src("HvacDaemon.kt")
        for (f in listOf("private fun restart(", "private fun restartForced(")) {
            hvac.substringAfter(f).before("readyToLaunch(first) ?: return", "launchAndWait(a, \"setsid\")")
        }
        assertTrue("причина — в ответе на команду", hvac.contains("refusal ?: \"демон климата не поднялся\""))
        val adb = src("AdbShell.kt")
        for (f in listOf("fun apply(deadline: Deadline", "fun applyLocal(")) adb.substringAfter(f).before("requireDex(a, script, args)", "/apply/\$script'")
        assertTrue(adb.contains("if (why != null) throw IOException(why)"))
    }
}
