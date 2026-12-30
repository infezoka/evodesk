package com.evolute.evodeck.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Обрывы ADB при сборе логов: настоящий dadb против [FakeAdbd]. */
class DiagAdbTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val stamp = "20261227-120000"
    private val eof = "ADB закрыл сеанс до конца команды (EOFException)"
    private val quick = DiagAdb.Limits(firstMs = 400, outageMs = 3_000, totalMs = 5_000, reopens = 3, probeMs = 1_000, stepMs = 50)
    private var adbd: FakeAdbd? = null

    @After
    fun tearDown() { adbd?.close() }

    @Volatile private var uid = "0"

    /** [other] — ответ на всё, кроме проверки связи. */
    private fun adbd(other: FakeAdbd.Shell.(String) -> Unit) = FakeAdbd { c ->
        if (c.startsWith(DeviceDiag.ALIVE_CMD)) { out("evo-ok\n" + if ("id -u" in c) "$uid\n" else ""); exit() } else other(c)
    }.also { adbd = it }

    private fun diag(f: FakeAdbd, limits: DiagAdb.Limits = quick): DiagAdb {
        val port = f.listens
        return DiagAdb(limits) { ms -> FakeAdbd.Link(port, ms) }
    }

    private fun FakeAdbd.ran(cmd: String) = cmds.count { it == cmd }

    @Test
    fun healthySessionProbesOnceAndLeavesNothingOpen() {
        val f = adbd { out("ответ $it"); exit(3) }
        val d = diag(f)
        for (c in listOf("a", "b", "c")) assertEquals(DeviceDiag.Answer("ответ $c", 3), d.ask(c, 2_000).copy(ms = 0))
        assertEquals("проверка связи — одна на сбор", 4, f.cmds.size)
        assertNull(d.lost)
        Thread.sleep(200)
        assertEquals("соединения не копятся", 0, f.open)
    }

    /** Почему прежний сеанс не оживал: `Dadb` сам заново не соединяется, если сокет закрыл adbd. */
    @Test
    fun oldSessionStaysDeadAfterAdbdRestart() {
        val f = adbd { out("x"); exit() }
        val old = FakeAdbd.Link(f.listens, 2_000)
        assertEquals("x", old.open("a").readAll().output)
        f.down(); f.up()
        repeat(3) { assertTrue(runCatching { old.open("a").readAll() }.isFailure) }
        assertEquals("x", diag(f).ask("a", 2_000).text)
    }

    /** Почему «err null» не доказывает обрыв: срок сокета dadb отдаёт тем же `EOFException` без текста. */
    @Test
    fun dadbReportsSilenceAsEof() {
        val f = adbd { }
        val t = runCatching { FakeAdbd.Link(f.listens, 300).open("тихо").readAll() }.exceptionOrNull()
        assertTrue("$t", t is java.io.EOFException && t.message == null)
    }

    /** `device-keys` 27.12.2026: молчала дольше срока сокета. Теперь это срок команды, а не обрыв, и полученное остаётся. */
    @Test
    fun silenceIsNamedTimeoutNotBreak() {
        val f = adbd { if (it == "тихо") out("начало\n") else { out("дальше"); exit() } }
        val d = diag(f)
        val a = d.ask("тихо", 600)
        assertEquals(DeviceDiag.Answer("начало\n", null, DeviceDiag.EXPIRED), a.copy(ms = 0))
        assertTrue("срок честный: ${a.ms}", a.ms in 550..1_200)
        assertEquals("дальше", d.ask("b", 2_000).also { assertNull("это не обрыв", it.reopened) }.text)
        assertEquals(1, f.ran("тихо"))
    }

    /** Молчит дольше прежних 8 с сокета, но укладывается в срок — ответ целый. */
    @Test
    fun pauseWithinDeadlineIsAllowed() {
        val f = adbd { out("раз "); Thread.sleep(900); out("два"); exit() }
        assertEquals("раз два" to null, diag(f).ask("a", 3_000).let { it.text to it.error })
    }

    @Test
    fun breakKeepsPartialAndNextCommandReconnects() {
        val f = adbd { if (it == "рвётся") { out("часть\n"); Thread.sleep(100); die() } else { out("ок"); exit() } }
        val d = diag(f)
        val a = d.sure("рвётся", 2_000)
        assertEquals("часть\n", a.text)
        assertTrue("$a", a.broken && a.error != null && "null" !in a.error!!)
        assertEquals("частичный ответ не повторяем", 1, f.ran("рвётся"))
        val b = d.ask("b", 2_000)
        assertEquals("ок", b.text)
        assertTrue("$b", b.reopened!!.startsWith("соединение открыто заново через "))
        assertNull("дальше — без пометок", d.ask("c", 2_000).reopened)
    }

    @Test
    fun streamClosedWithoutExitCodeIsBreak() {
        val f = adbd { out("часть"); closeStream() }
        assertEquals(DeviceDiag.Answer("часть", null, eof, 0, broken = true), diag(f).ask("a", 2_000).copy(ms = 0))
    }

    /** adbd перезапускается: ждём порт, а команду, до которой не дошло, запускаем один раз. */
    @Test
    fun waitsForAdbdAndRunsPendingCommandOnce() {
        val f = adbd { out("ок $it"); exit() }
        val d = diag(f)
        d.ask("a", 2_000)
        f.down()
        Thread { Thread.sleep(700); f.up() }.start()
        val b = d.ask("b", 2_000)
        assertEquals("ок b" to null, b.text to b.error)
        assertTrue("$b", b.reopened != null)
        assertEquals(1, f.ran("a"))
        assertEquals(1, f.ran("b"))
    }

    @Test
    fun givesUpAfterLimitAndThenAnswersAtOnce() {
        val f = adbd { out("ок"); exit() }
        val d = diag(f, quick.copy(outageMs = 500))
        d.ask("a", 2_000)
        f.down()
        val t0 = System.nanoTime()
        val b = d.ask("b", 20_000)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("$ms", ms in 300..2_500)
        assertTrue("$b", b.broken && b.error!!.startsWith("нет связи: 127.0.0.1:5555 не ответил за 0.") && "ConnectException" in b.error!!)
        val t1 = System.nanoTime()
        repeat(10) { assertTrue(d.sure("c", 20_000).broken) }
        assertTrue("больше не ждём", (System.nanoTime() - t1) / 1_000_000 < 200)
        assertEquals(0, f.ran("b") + f.ran("c"))
    }

    @Test
    fun reopensAreLimited() {
        val f = adbd { die() }
        val d = diag(f)
        repeat(8) { d.ask("x$it", 2_000) }
        assertEquals("первая и три после переоткрытия", 4, f.cmds.count { it.startsWith("x") })
        assertTrue(d.lost, d.lost!!.startsWith("ADB оборвался 4 раз, больше не открываю"))
    }

    @Test
    fun blankBreakIsTriedOnceMore() {
        var n = 0
        val f = adbd { if (it == "a" && n++ == 0) die() else { out("ок"); exit() } }
        val d = diag(f)
        assertEquals("ок", d.sure("a", 2_000).text)
        assertEquals(2, f.ran("a"))
    }

    @Test
    fun lostRootIsReported() {
        val f = adbd { if (it == "рвётся") die() else { out("ок"); exit() } }
        val d = diag(f)
        d.ask("рвётся", 2_000)
        uid = "2000"
        assertTrue(d.ask("b", 2_000).reopened!!.endsWith("; adbd вернулся без root (uid 2000) — часть данных не прочитается"))
    }

    /** Весь сбор: на `device-keys` adbd перезапустился и вернулся. Файлы полные, выполненное не повторялось. */
    @Test
    fun collectSurvivesAdbdRestart() {
        val keys = DeviceDiag.extras(stamp).first { it.name.startsWith("device-keys-") }.cmd
        var n = 0
        lateinit var f: FakeAdbd
        f = adbd { c ->
            if (c == keys && n++ == 0) {
                f.down()
                Thread { Thread.sleep(1_500); f.up() }.start()
            } else { out("данные"); exit() }
        }
        val d = diag(f)
        val files = DeviceDiag.collect(tmp.newFolder("c"), stamp, listOf("LSJW74U99PZ123456"), "dev-x") { c, ms -> d.ask(c, ms) }
        val log = files.single { it.name.startsWith("device-collect-") }.readText()
        for (e in DeviceDiag.extras(stamp)) {
            assertEquals(e.name, if (e.cmd == keys) 2 else 1, f.ran(e.cmd))
            assertTrue(e.name, "данные" in files.first { it.name == e.name }.readText())
        }
        val line = log.lines().first { it.startsWith("device-keys-") }
        assertTrue(line, ", код 0, 6 зн., со второй попытки; первая: " in line && ", связь: соединение открыто заново через " in line)
        assertEquals(log, 1, log.lines().count { "связь:" in it })
        assertFalse(log, "ОБРЫВ" in log || "пропущено" in log)
    }

    /** adbd не вернулся: сбор кончается быстро, причина — в каждом файле, частичный вывод цел. */
    @Test
    fun collectStopsWhenAdbdIsGone() {
        val keys = DeviceDiag.extras(stamp).first { it.name.startsWith("device-keys-") }.cmd
        lateinit var f: FakeAdbd
        f = adbd { c -> if (c == keys) { out("=== files\nначало\n"); Thread.sleep(100); f.down() } else { out("данные"); exit() } }
        val d = diag(f, quick.copy(outageMs = 500))
        val files = DeviceDiag.collect(tmp.newFolder("g"), stamp, listOf("LSJW74U99PZ123456"), "dev-x", {}) { c, ms -> d.ask(c, ms) }
        fun text(n: String) = files.first { it.name == "device-$n-$stamp.txt" }.readText()
        assertTrue(text("keys"), "начало" in text("keys") && "(сбор оборван через 0." in text("keys"))
        for (n in listOf("hvac", "speech")) assertTrue(text(n), DeviceDiag.SKIPPED in text(n) && "причина: device-keys-$stamp.txt — " in text(n))
        assertTrue("данные" in text("windows"))
        assertEquals(1, f.ran(keys))
    }

    /** Сборщик только подключается: ни настроек, ни порта, ни перезапуска adbd. */
    @Test
    fun reconnectNeverChangesTheCar() {
        fun src(p: String) = listOf(File(p), File("app", p)).first { it.exists() }.readText()
        val own = src("src/main/java/com/evolute/evodeck/core/DiagAdb.kt").substringAfter("class DiagAdb")
        for (bad in listOf("ensureAdb", "ensureRoot", "requestRoot", "bringUp", "AdbAutoEnable", "AdbPersist", "Doip", "setprop", "Settings.", "\"root:"))
            assertFalse(bad, bad in own)
        val ui = src("src/main/java/com/evolute/evodeck/DashboardActivity.kt")
        val collect = ui.substringAfter("private fun collectLogFiles").substringBefore("private fun tripsDialog") +
            ui.substringAfter("private fun collectDiagFiles").substringBefore("private fun tripUploadDialog")
        assertFalse("ADB не включаем ради логов", "ensureAdb" in collect)
        assertEquals("один общий сеанс — только раскладка своих скриптов", 1, Regex("adbShell\\.").findAll(collect).count())
    }
}
