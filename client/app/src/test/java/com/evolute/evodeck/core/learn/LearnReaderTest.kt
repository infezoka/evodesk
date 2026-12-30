package com.evolute.evodeck.core.learn

import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LearnReaderTest {

    /** Машина: в Enforcing процесс получает binder только при открытом окне, как F515. */
    private class Car(var enforcing: Boolean, var quota: String? = null, var broken: Boolean = false) : LearnPort {
        val pipes = CopyOnWriteArrayList<FakePipe>()
        val singles = CopyOnWriteArrayList<String>()
        val logs = CopyOnWriteArrayList<String>()
        var windows = 0
        @Volatile var windowOpen = false
        /** Окно было открыто, когда шло чтение: лишнее время без защиты. */
        @Volatile var readInWindow = false
        @Volatile var connected = false
        var silent = false
        var onLaunch: () -> Unit = {}

        /** `evo.dex` не разложен: [AdbLearnPort.connect] бросает причину. */
        var refusal: String? = null
        var connects = 0
        override fun connect() {
            connects++
            refusal?.let { throw java.io.IOException(it) }
            connected = true
        }

        override fun launch(): LearnPipe {
            onLaunch()
            val p = FakePipe { cmd ->
                if (cmd == "quit") exit()
                else if (cmd != "ping") {
                    if (windowOpen) readInWindow = true
                    val n = cmd.substringBefore(' ')
                    say("EVOCAR_BEGIN $n", cmd.substringAfter(' '), "EVOCAR_END $n")
                }
            }
            when {
                silent -> Unit
                broken -> p.exit()
                enforcing && !windowOpen -> { p.say("EVOCAR_FAIL DeadObjectException: Transaction failed on small parcel"); p.exit() }
                else -> p.say(READY)
            }
            pipes += p
            return p
        }

        override fun window(): Closeable? {
            if (quota != null) return null
            windows++
            windowOpen = true
            return Closeable { windowOpen = false }
        }

        override fun quota() = quota
        override suspend fun single(args: String): String { singles += args; return "single $args" }
        override fun log(text: String) { logs += text }
        override fun close() { connected = false }

        val alive get() = pipes.count { !it.closed }
    }

    private fun reader(c: Car, readyMs: Long = 2_000L) = LearnReader(c, readyMs) { LearnLink(it, exitMs = 200L) }

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!ok()) {
            assertTrue(what, System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    /** Главное: сколько бы ни было снимков, окно одно, и закрыто оно до первого из них. */
    @Test
    fun oneWindowPerSession() = runBlocking {
        val c = Car(enforcing = true)
        val r = reader(c)
        repeat(12) { assertEquals("dump\n", r.dump()) }
        assertEquals("get 0x21400162 0\n", r.get("0x21400162", 0))
        assertEquals(1, c.windows)
        assertFalse("чтение идёт уже при Enforcing", c.windowOpen || c.readInWindow)
        assertEquals("неудачный запуск закрыт, работает один", 1, c.alive)
        assertTrue(c.singles.isEmpty())
        r.close("тест")
        until("процесс завершён, ADB закрыт") { c.alive == 0 && !c.connected }
        assertTrue(failure { r.dump() }.contains("закрыт"))
        until("в журнале — итог") { c.logs.any { "чтений 13" in it } }
    }

    @Test
    fun permissiveNeedsNoWindow() = runBlocking {
        val c = Car(enforcing = false)
        val r = reader(c)
        repeat(3) { r.dump() }
        assertEquals(0, c.windows)
        assertEquals(1, c.pipes.size)
        r.close("тест")
    }

    /** Обрыв посреди сеанса: повтор без окна; второго окна и тихого возврата к старому пути нет. */
    @Test
    fun brokenSessionNeverOpensSecondWindow() = runBlocking {
        val c = Car(enforcing = true)
        val r = reader(c)
        r.dump()
        c.pipes.last().drop()
        until("обрыв замечен") { runBlocking { runCatching { r.dump() }.isFailure } }
        val why = failure { r.dump() }
        assertTrue(why, why.contains("второй раз за сеанс") && why.contains("начните заново"))
        assertEquals(1, c.windows)
        assertTrue(c.singles.isEmpty())
        // Permissive держит кто-то другой — тот же сеанс продолжается.
        c.enforcing = false
        assertEquals("dump\n", r.dump())
        assertEquals(1, c.windows)
        r.close("тест")
        until("ничего не осталось") { c.alive == 0 }
    }

    @Test
    fun fallsBackToSingleDumps() = runBlocking {
        val c = Car(enforcing = false, broken = true)
        val r = reader(c)
        assertEquals("single dump", r.dump())
        assertEquals("single get 0x21400162 0", r.get("0x21400162", 0))
        assertEquals("каждый раз заново не пробуем", 1, c.pipes.size)
        assertEquals(0, c.alive)
        assertFalse(c.connected)
        assertEquals(1, c.logs.count { "по-старому" in it })
        r.close("тест")
    }

    /** Раскладка отказала: причина идёт наверх, процесса, окна и отдельных запусков тем же файлом нет. Починилось — сеанс продолжается. */
    @Test
    fun refusedDexStartsNothing() = runBlocking {
        val c = Car(enforcing = true)
        c.refusal = "evo.dex не готов, EvoCar не запускаю: ADB не передал файл"
        val r = reader(c)
        assertEquals(c.refusal, failure { r.dump() })
        assertEquals(c.refusal, failure { r.get("0x21400162", 0) })
        assertEquals("каждое чтение проверяет файл заново", 2, c.connects)
        assertTrue(c.pipes.isEmpty() && c.singles.isEmpty())
        assertEquals(0, c.windows)
        assertFalse(c.connected)
        c.refusal = null
        assertEquals("dump\n", r.dump())
        r.close("тест")
    }

    @Test
    fun silentProcessFallsBackAndIsClosed() = runBlocking {
        val c = Car(enforcing = false).apply { silent = true }
        val r = reader(c, readyMs = 60L)
        assertEquals("single dump", r.dump())
        assertEquals(0, c.alive)
        r.close("тест")
    }

    /** Отдельный снимок упёрся бы в ту же квоту: говорим срок и оставляем возможность повторить. */
    @Test
    fun quotaIsExplainedAndRetryWorks() = runBlocking {
        val c = Car(enforcing = true, quota = "Повторите через 7 мин")
        val r = reader(c)
        assertTrue(failure { r.dump() }.contains("7 мин"))
        assertTrue(c.singles.isEmpty())
        c.quota = null
        assertEquals("dump\n", r.dump())
        assertEquals(1, c.windows)
        r.close("тест")
    }

    /** «Прервать», пока процесс запускается: он не должен пережить сеанс. */
    @Test
    fun closeDuringLaunchLeavesNothing() = runBlocking {
        val c = Car(enforcing = false)
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        c.onLaunch = { entered.countDown(); go.await(5, TimeUnit.SECONDS) }
        val r = reader(c)
        val read = async(Dispatchers.Default) { failure { r.dump() } }
        entered.await(5, TimeUnit.SECONDS)
        r.close("отмена")
        go.countDown()
        assertTrue(read.await().contains("закрыт"))
        until("процесс и ADB закрыты") { c.pipes.size == 1 && c.alive == 0 && !c.connected }
    }

    @Test
    fun cancelWhileWaitingReadyLeavesNothing() = runBlocking {
        val c = Car(enforcing = false).apply { silent = true }
        val r = reader(c, readyMs = 20_000L)
        val job = launch(Dispatchers.Default) { r.dump() }
        until("запущен") { c.pipes.isNotEmpty() }
        // Порядок LearnRuntime.close(): сначала работа, потом процесс.
        job.cancel()
        r.close("отмена")
        job.join()
        until("закрыт") { c.alive == 0 && !c.connected }
        assertTrue(c.singles.isEmpty())
    }

    /** Обучение читает машину только через [LearnReader] и закрывает его на каждом выходе из сеанса. */
    @Test
    fun runtimeUsesOnlyTheSessionReader() {
        val dir = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val src = File(dir, "com/evolute/evodeck/core/learn/LearnRuntime.kt").readText()
        for (w in listOf("CompatRuntime.snapshot", "CompatRuntime.readOne", "SelinuxWindow", "openShell")) assertFalse(w, src.contains(w))
        val cancel = src.substringAfter("fun cancel()").substringBefore("\n    }")
        assertTrue("отмена закрывает процесс", cancel.contains("close()"))
        assertTrue(src.contains("private fun close(keepReader: Boolean = false)"))
        assertTrue("погасший экран", src.contains("PowerGate.screenOnFlow.first { !it }"))
    }
}
