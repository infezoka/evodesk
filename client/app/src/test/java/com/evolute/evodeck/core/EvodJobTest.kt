package com.evolute.evodeck.core

import com.evolute.evodeck.core.EvodJob.End
import com.evolute.evodeck.core.EvodPolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Запуск `evod` и решения по его концу. Случай 26.12.2026 (1.135): `evo.dex` 0 байт, `app_process` падал сразу с кодом
 * 134, а EvoDeck 180 с ждал JSON и так — на каждое нажатие.
 */
class EvodJobTest {

    /** Машина с часами: [poll] отвечает на опрос по времени от запуска, мс; null — ADB не отвечает. */
    private class Car(val launchCode: Int = 0, val mark: String? = "evod:1\n", val poll: (Long) -> String?) {
        var t = 0L
        var cancelledAt = -1L
        val cmds = ArrayList<String>()
        fun shell(cmd: String): ShellResult {
            cmds += cmd
            return when {
                cmd.startsWith("setsid ") -> ShellResult(launchCode, "")
                cmd.startsWith("c=") -> ShellResult(0, poll(t) ?: throw IOException("closed"))
                cmd.startsWith("touch ") -> { cancelledAt = t; ShellResult(0, "") }
                cmd.startsWith("[ -e ") -> ShellResult(0, (mark ?: throw IOException("closed")) + "вывод\n")
                cmd.startsWith("rm -f ") -> ShellResult(0, "")
                else -> error("unexpected: $cmd")
            }
        }
        val job = EvodJob("abc", ::shell, { t }, { t += it })
        fun run() = job.run("args", 180_000L)
    }

    private val working = "evod:1:1:\n"

    @Test
    fun `crashed process is noticed at once instead of 180 s`() {
        val car = Car { if (it < 1_000) working else "evod:0:1:134\n" }
        val end = car.run() as End.Exited
        assertEquals(134, end.code)
        assertEquals("вывод", end.out)
        assertTrue("ждали ${car.t} мс", car.t <= 2_000)
        assertTrue("следы убраны", car.cmds.last().startsWith("rm -f "))
    }

    @Test
    fun `result wins over exit code`() {
        assertEquals(End.Json("{\"ok\":true}"), Car { if (it < 3_000) working else "evod:0:1:0\n{\"ok\":true}\n" }.run())
        assertEquals("процесс ещё выходит", End.Json("{\"ok\":true}"), Car { "evod:1:1:\n{\"ok\":true}\n" }.run())
    }

    @Test
    fun `vanished process without code is noticed but one miss is not enough`() {
        val car = Car { "evod:0:1:\n" }
        assertEquals(End.Exited(null, "вывод"), car.run())
        assertTrue(car.t < 5_000)
        assertEquals("код дописан следом", 0, (Car { if (it < 1_000) "evod:0:1:\n" else "evod:0:1:0\n" }.run() as End.Exited).code)
    }

    /** Прежде чем ставить другим путём, запоздалый старт отменяется. */
    @Test
    fun `process that never started is cancelled first`() {
        val car = Car { "evod:0::\n" }
        assertEquals(End.NotStarted, car.run())
        assertEquals(EvodJob.START_MS, car.cancelledAt)
        assertTrue(car.t < 20_000)
        lateinit var late: Car
        late = Car { if (late.cancelledAt < 0) "evod:0::\n" else "evod:0:1:${EvodJob.RC_CANCELLED}\n" }
        assertEquals(End.NotStarted, late.run())
        assertTrue("запрет не снимаем: оболочка может проснуться позже", car.cmds.none { it.startsWith("rm -f ") })
        val refused = Car(launchCode = 1) { working }
        assertEquals(End.NotStarted, refused.run())
        assertEquals("и при отказе запуска — сначала запрет", 0L, refused.cancelledAt)
    }

    /** Метка «дошёл до PackageInstaller»: есть или не прочитана — считаем, что сессия могла начаться. */
    @Test
    fun `crash tells whether installer was reached`() {
        fun end(mark: String?) = Car(mark = mark) { "evod:0:1:134\n" }.run() as End.Exited
        assertEquals(End.Exited(134, "вывод", reached = false), end("evod:1\n"))
        assertEquals(End.Exited(134, "вывод", reached = true), end("evod:0\n"))
        assertTrue("ADB пропал перед чтением метки", end(null).reached)
    }

    @Test
    fun `shell warnings before answer are skipped`() {
        val noise = "WARNING: linker: unused DT entry\n"
        assertEquals(End.Json("{}"), Car { noise + "evod:0:1:0\n{}" }.run())
        assertEquals(134, (Car(mark = noise + "evod:1\n") { noise + "evod:0:1:134\n" }.run() as End.Exited).code)
    }

    /** Обрыв ADB на каждом шаге: до запуска, посреди установки, в самом конце. Ни разу — «не запустился». */
    @Test
    fun `adb loss at any step is never a failed start`() {
        val noLaunch = EvodJob("abc", { throw IOException("closed") }, { 0L }, {}).run("args", 180_000L)
        assertEquals(End.AdbLost, noLaunch)
        for (at in listOf(0L, 1_000L, 14_000L, 60_000L, 179_000L)) {
            val end = Car { t -> if (t >= at) null else if (t < 2_000) "evod:0::\n" else working }.run()
            assertTrue("$at: $end", end == End.AdbLost || at == 179_000L && end == End.Running)
        }
        // Запрет на поздний старт не записался: запуск ещё возможен.
        var t = 0L
        val job = EvodJob("abc", { c ->
            when {
                c.startsWith("setsid ") -> ShellResult(0, "")
                c.startsWith("c=") -> ShellResult(0, "evod:0::\n")
                else -> throw IOException("closed")
            }
        }, { t }, { t += it })
        assertEquals(End.AdbLost, job.run("args", 180_000L))
    }

    @Test
    fun `slow start and long install are waited for`() {
        assertEquals(End.Json("{}"), Car { if (it < 14_000) "evod:0::\n" else if (it < 150_000) working else "evod:1:1:\n{}" }.run())
        val hung = Car { working }
        assertEquals(End.Running, hung.run())
        assertEquals(180_000L, hung.t)
        assertTrue("живой процесс не теряем из виду", hung.cmds.none { it.startsWith("rm -f ") })
    }

    @Test
    fun `lost adb is not a verdict about install`() {
        val dead = Car { null }
        assertEquals(End.AdbLost, dead.run())
        assertTrue(dead.t < 10_000)
        assertEquals("короткий обрыв", End.Json("{}"), Car { if (it in 1_000..3_000) null else if (it < 5_000) working else "evod:0:1:0\n{}" }.run())
        assertEquals("пустой ответ — тоже обрыв", End.AdbLost, Car { "" }.run())
    }

    // ------------------------------------------------------------ решения

    private class Plan(
        val prepare: List<String?> = listOf(null), val ends: List<End>, val intact: Boolean = true, val installed: Boolean = false
    ) {
        var prepared = 0
        var launched = 0
        fun run() = EvodPolicy.run(
            prepare = { prepare[minOf(prepared++, prepare.size - 1)] },
            launch = { "id$launched" to ends[minOf(launched++, ends.size - 1)] },
            intact = { intact }, installed = { installed }
        )
    }

    private fun failed(p: Plan) = p.run() as Verdict.Failed

    @Test
    fun `evod is not launched without confirmed dex`() {
        val p = Plan(prepare = listOf("нет места"), ends = listOf(End.Running))
        val v = failed(p)
        assertEquals(0, p.launched)
        assertEquals(EvodPolicy.DEX, v.code)
        assertTrue(v.message, v.message.contains("нет места"))
        assertTrue(EvodPolicy.mayFallback(v.code))
    }

    @Test
    fun `broken dex is repaired and relaunched only once`() {
        val crash = End.Exited(134, "")
        val forever = Plan(ends = listOf(crash), intact = false)
        assertEquals(EvodPolicy.DEX, failed(forever).code)
        assertEquals("без вечных повторов", 2, forever.launched)
        assertEquals("перед каждым запуском — проверка", 2, forever.prepared)

        val cured = Plan(ends = listOf(crash, End.Json("{}")), intact = false)
        assertEquals(Verdict.Result("id1", "{}"), cured.run())
        val cannot = Plan(prepare = listOf(null, "нет места"), ends = listOf(crash), intact = false)
        assertEquals(EvodPolicy.DEX, failed(cannot).code)
        assertEquals(1, cannot.launched)
        for (e in listOf(End.Exited(EvodJob.RC_NO_DEX, ""), End.Exited(1, "java.lang.ClassNotFoundException: EvoInstall"))) {
            assertEquals("$e", 2, Plan(ends = listOf(e)).also { it.run() }.launched)
        }
    }

    @Test
    fun `crash with good dex is not repeated and may use system installer`() {
        val p = Plan(ends = listOf(End.Exited(134, "")))
        val v = failed(p)
        assertEquals(EvodPolicy.CRASH, v.code)
        assertTrue(v.message, v.message.contains("код 134"))
        assertEquals(1, p.launched)
        assertTrue(EvodPolicy.mayFallback(v.code) && EvodPolicy.apkIsFine(v.code))
        assertTrue(EvodPolicy.mayFallback(failed(Plan(ends = listOf(End.NotStarted))).code))
    }

    /** Сессия могла уйти системе: вторую параллельно не открываем. */
    @Test
    fun `unknown outcome gives neither retry nor fallback`() {
        for (e in listOf(End.Exited(0, ""), End.Exited(null, ""), End.Exited(137, ""), End.Running, End.AdbLost)) {
            val p = Plan(ends = listOf(e))
            val v = failed(p)
            assertEquals("$e", 1, p.launched)
            assertFalse("$e", EvodPolicy.mayFallback(v.code))
            assertTrue("$e: APK не качаем заново", EvodPolicy.apkIsFine(v.code))
            assertEquals("$e", e == End.Running || e == End.AdbLost, EvodPolicy.isPending(v.code))
        }
        for (code in listOf("SIGNATURE", "DOWNGRADE", "INVALID")) {
            assertFalse(code, EvodPolicy.mayFallback(code) || EvodPolicy.apkIsFine(code))
        }
        for (code in listOf("ROM_BLOCKED", "INCONSISTENT", "STORAGE", "FAILED", "INTERNAL", EvodPolicy.BUSY)) {
            assertTrue("$code: не из-за APK", EvodPolicy.apkIsFine(code))
            assertFalse(code, EvodPolicy.mayFallback(code))
        }
        // Сессия отдана системе, ответа нет.
        for (code in listOf(EvodPolicy.LOST, EvodPolicy.TIMEOUT, EvodPolicy.RUNNING, EvodPolicy.ADB, EvodPolicy.ABORTED)) {
            assertTrue(code, EvodPolicy.isUnknown(code))
            assertFalse(code, EvodPolicy.mayFallback(code))
        }
        for (code in listOf(EvodPolicy.DEX, EvodPolicy.CRASH, EvodPolicy.START, EvodPolicy.BUSY)) assertFalse(code, EvodPolicy.isUnknown(code))
    }

    /** Падение с кодом 134 посреди установки: раньше открыли бы вторую сессию системным установщиком или запустили evod ещё раз. */
    @Test
    fun `crash after reaching package installer is unknown outcome`() {
        for (code in listOf(134, 139, 1)) for (intact in listOf(true, false)) {
            val p = Plan(ends = listOf(End.Exited(code, "java.lang.ClassNotFoundException: X", reached = true)), intact = intact)
            assertEquals("$code/$intact", EvodPolicy.LOST, failed(p).code)
            assertEquals("$code/$intact", 1, p.launched)
        }
        val done = Plan(ends = listOf(End.Exited(0, "EVOINST_DONE {\"pi_trace\":\"ClassNotFoundException\"}")))
        assertEquals("дошёл до конца, JSON не записан", EvodPolicy.LOST, failed(done).code)
        assertEquals(1, done.launched)
    }

    /** Без ADB спросить машину нельзя: после неизвестного итога ждём, сколько evod может прожить. */
    @Test
    fun `without adb unknown outcome blocks second path for evod lifetime`() {
        val life = EvodJob.KILL_S * 1_000L
        assertEquals(0L, EvodPolicy.waitLeftMs(0L, 5_000L))
        assertEquals(life, EvodPolicy.waitLeftMs(5_000L, 5_000L))
        assertEquals(1_000L, EvodPolicy.waitLeftMs(5_000L, 5_000L + life - 1_000L))
        assertEquals(0L, EvodPolicy.waitLeftMs(5_000L, 5_000L + life + 1L))
        assertEquals("после перезагрузки", 0L, EvodPolicy.waitLeftMs(900_000L, 20_000L))
    }

    /** Код выхода попадает в журнал до проверки PackageManager: она занимает секунды. */
    @Test
    fun `exit code is noted before slow checks`() {
        val order = ArrayList<String>()
        EvodPolicy.run({ null }, { "a" to End.Exited(134, "x") }, { true }, { order += "pm"; false }, { order += it })
        assertTrue("$order", order[0].contains("код 134") && order[1] == "pm")
    }

    /** Две установки разом: вторая сразу получает отказ, первая не страдает. */
    @Test
    fun `second install is refused while first runs`() {
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        var first = ""
        val t = thread { first = EvodInstaller.exclusive { entered.countDown(); leave.await(20, TimeUnit.SECONDS); EvodInstaller.exclusive { "ok" } } }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        val e = assertThrows(InstallUnavailable::class.java) { EvodInstaller.exclusive { "второй" } }
        assertTrue(e.message!!, e.message!!.contains("другая установка"))
        leave.countDown()
        t.join(20_000)
        assertEquals("из того же потока вход разрешён", "ok", first)
        assertThrows(IOException::class.java) { EvodInstaller.exclusive<String> { throw IOException("сбой") } }
        assertEquals("после сбоя замок снят", "третий", EvodInstaller.exclusive { "третий" })
    }

    @Test
    fun `installed version beats missing result`() {
        for (e in listOf(End.Exited(134, ""), End.Running)) {
            assertEquals(Verdict.Installed("id0"), Plan(ends = listOf(e), installed = true).run())
        }
    }

    // ------------------------------------------------------------ те же команды настоящим shell

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val root: String get() = PosixShell.path(tmp.root)

    private fun file(name: String) = File(tmp.root, name)

    /** Живой установщик ищется среди всех процессов компьютера: в тесте — только свой, по каталогу заглушки. */
    private fun real(cmd: String): ShellResult {
        val own = cmd.replace(EvoDex.DIR, root)
        // В busyCmd [E]voInstall — шаблон, чтобы grep не нашёл сам себя. Для пути заглушки
        // нужен такой же трюк: иначе в Linux grep находит свой же /proc/<pid>/cmdline.
        val marker = "${tmp.root.name}/bin/app_process"
        val pattern = "[${marker.first()}]" + marker.drop(1)
        val replaced = own.replace("[E]voInstall", pattern)
        return PosixShell.eval(tmp.root, "PATH=$root/bin:\$PATH; export PATH\n$replaced").let { ShellResult(it.code, it.out) }
    }

    private fun device(appProcess: String) {
        PosixShell.require()
        tmp.newFolder("bin")
        // setsid нет в Git Bash; app_process — заглушка.
        for ((n, body) in mapOf("setsid" to "exec \"\$@\"", "app_process" to appProcess)) {
            file("bin/$n").apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        }
        file("evo.dex").writeText("dex")
    }

    private fun realRun(args: String = "x") = EvodJob("0a1b", ::real, sleep = { Thread.sleep(100) }).run(args, 60_000L)

    @Test
    fun `real shell reports crash code and output`() {
        device("echo \"\$CLASSPATH|\$1|\$2|\$3\"; exit 134")
        val end = realRun() as End.Exited
        assertEquals(134, end.code)
        assertEquals("$root/evo.dex|/system/bin|EvoInstall|install", end.out)
        assertEquals(listOf("evod-0a1b.out"), tmp.root.list()!!.filter { it.startsWith("evod-") })
    }

    @Test
    fun `real shell passes arguments and result intact`() {
        device("echo \"{\\\"apk\\\":\\\"\$4\\\",\\\"pkg\\\":\\\"\$6\\\"}\" > \"\$5\"")
        val args = listOf("/data/local/tmp/it's a.apk", "${EvoDex.DIR}/evod-0a1b.json", "").joinToString(" ") { EvodJob.quote(it) }
        assertEquals(End.Json("{\"apk\":\"/data/local/tmp/it's a.apk\",\"pkg\":\"\"}"), realRun(args))
    }

    /** Настоящий сбой evod посреди установки: метка есть — код виден, но запасного пути нет. */
    @Test
    fun `real shell reports crash after reaching installer`() {
        device("echo 1 > \"\${5%.json}.pi\"; kill -ABRT \$\$")
        val args = listOf("a.apk", "${EvoDex.DIR}/evod-0a1b.json").joinToString(" ") { EvodJob.quote(it) }
        val end = realRun(args) as End.Exited
        assertTrue("$end", end.reached && end.code != 0)
        assertEquals("следы убраны", listOf("evod-0a1b.out"), tmp.root.list()!!.filter { it.startsWith("evod-") })
        assertEquals(EvodPolicy.LOST, failed(Plan(ends = listOf(end))).code)
    }

    /** Нет места под pid: раньше evod ставил APK, а EvoDeck считал, что он не запустился, и звал системный установщик. */
    @Test
    fun `real shell does not start without pid file`() {
        device("echo started > $root/started")
        tmp.newFolder("evod-0a1b.pid")
        val job = EvodJob("0a1b", ::real)
        assertEquals(0, real(job.launchCmd("x")).exitCode)
        Thread.sleep(700)
        assertFalse(file("started").exists())
    }

    /** Оболочку убили, а сам установщик жив: второй рядом не запускаем. */
    @Test
    fun `real shell sees installer without its shell`() {
        assertTrue("сама команда под образец не попадает", EvodJob.busyCmd().contains("'[E]voInstall' /proc/[0-9]*/cmdline"))
        device("n=0; while [ ! -f $root/go ] && [ \$n -lt 200 ]; do sleep 0.1; n=\$((n+1)); done")
        val orphan = thread { PosixShell.run(file("bin/app_process"), "/system/bin", "EvoInstall", "install") }
        fun busy() = real(EvodJob.busyCmd()).output.trim()
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (busy().isEmpty() && System.nanoTime() < until) Thread.sleep(50)
            assertEquals("evod-other", busy())
        } finally {
            file("go").writeText("")
            orphan.join(30_000)
        }
        assertEquals("", busy())
    }

    @Test
    fun `real shell refuses empty dex and cancelled start`() {
        device("echo started > $root/started")
        file("evo.dex").writeText("")
        assertEquals(EvodJob.RC_NO_DEX, (realRun() as End.Exited).code)
        file("evo.dex").writeText("dex")
        file("evod-0a1b.cancel").writeText("")
        assertEquals(End.NotStarted, realRun())
        assertFalse("app_process не запускался", file("started").exists())
    }

    @Test
    fun `real shell sees running evod and forgets dead one`() {
        device("n=0; while [ ! -f $root/go ] && [ \$n -lt 200 ]; do sleep 0.1; n=\$((n+1)); done")
        file("evod-dead.pid").writeText("999999\n")
        file("evod-dead.rc").writeText("0\n")
        assertEquals(0, real(EvodJob("0a1b", ::real).launchCmd("x")).exitCode)
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!file("evod-0a1b.pid").isFile && System.nanoTime() < until) Thread.sleep(50)
        assertEquals("evod-0a1b", real(EvodJob.busyCmd()).output.trim())
        assertFalse(file("evod-dead.pid").exists() || file("evod-dead.rc").exists())
        assertTrue(real(EvodJob("0a1b", ::real).pollCmd()).output.startsWith("evod:1:1:"))
        file("go").writeText("")
        while (!file("evod-0a1b.rc").isFile && System.nanoTime() < until) Thread.sleep(50)
        // Код выхода записан, но сам sh мог ещё не уйти.
        while (real(EvodJob.busyCmd()).output.isNotBlank() && System.nanoTime() < until) Thread.sleep(50)
        assertEquals("", real(EvodJob.busyCmd()).output.trim())
    }
}
