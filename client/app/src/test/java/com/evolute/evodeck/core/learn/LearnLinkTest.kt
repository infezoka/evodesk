package com.evolute.evodeck.core.learn

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Поддельный процесс: [onWrite] отвечает на команды, [say] печатает. */
internal class FakePipe(private val onWrite: FakePipe.(String) -> Unit = {}) : LearnPipe {
    private val out = LinkedBlockingQueue<Any>()
    val written = CopyOnWriteArrayList<String>()
    val killed = CopyOnWriteArrayList<Int>()
    @Volatile var closed = false

    fun raw(bytes: ByteArray, err: Boolean = false) = out.put(LearnPipe.Chunk(err, bytes))
    fun say(vararg lines: String) = lines.forEach { raw((it + "\n").toByteArray()) }
    fun exit() = out.put(EXIT)
    fun drop() = out.put(IOException("socket closed"))

    override fun write(text: String) {
        if (closed) throw IOException("closed")
        text.trim().let { written += it; onWrite(it) }
    }

    override fun read(): LearnPipe.Chunk? = when (val x = out.take()) {
        is LearnPipe.Chunk -> x
        is IOException -> throw x
        else -> null
    }

    override fun kill(pid: Int) {
        killed += pid
        exit()
    }

    override fun close() {
        closed = true
        drop()
    }

    private companion object { val EXIT = Any() }
}

internal const val READY = "EVOCAR_READY learn=1 pid=4242 limit=2400 idle=60"

internal suspend fun failure(block: suspend () -> Unit): String {
    try {
        block()
    } catch (e: IOException) {
        return e.message.orEmpty()
    }
    fail("ожидалась ошибка")
    return ""
}

class LearnLinkTest {

    private fun link(p: FakePipe, pingMs: Long = 60_000L) = LearnLink(p, pingMs = pingMs, exitMs = 200L).also { it.start() }

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!ok()) {
            assertTrue(what, System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    @Test
    fun answerIsWholeAndClean() = runBlocking {
        val p = FakePipe { if (it.endsWith("dump")) {
            say("мусор до ответа", "EVOCAR_BEGIN 1")
            raw("WARNING: linker\n".toByteArray(), err = true)
            // Порции рвутся посреди строки и посреди буквы.
            val b = "EVOCAR_VALUE id=0x1 area=0 value=Зима\r\n".toByteArray()
            raw(b.copyOf(b.size - 5)); raw(b.copyOfRange(b.size - 5, b.size))
            say("EVOCAR_PONG", "EVOCAR_DUMP_END", "EVOCAR_END 1")
        } }
        p.say(READY)
        val l = link(p)
        l.awaitReady(2_000)
        assertEquals("EVOCAR_VALUE id=0x1 area=0 value=Зима\nEVOCAR_DUMP_END\n", l.ask("dump", 2_000))
        assertEquals(listOf("1 dump"), p.written.toList())
        l.close()
    }

    /** Ответ на просроченный запрос не должен стать следующим снимком: положение функции уже другое. */
    @Test
    fun lateAnswerIsNotTakenForTheNextOne() = runBlocking {
        val p = FakePipe { when (it) {
            "2 dump" -> say("EVOCAR_BEGIN 1", "old", "EVOCAR_END 1", "EVOCAR_BEGIN 2", "new", "EVOCAR_END 2")
        } }
        p.say(READY)
        val l = link(p)
        assertTrue(failure { l.ask("dump", 100) }.contains("не ответила"))
        assertEquals("new\n", l.ask("dump", 2_000))
        l.close()
    }

    @Test
    fun failInsideAnswerIsAnErrorButTheProcessLives() = runBlocking {
        val p = FakePipe { if (it.startsWith("1 ")) say("EVOCAR_BEGIN 1", "EVOCAR_VALUE id=0x1 area=0 value=1", "EVOCAR_FAIL car_service restarted", "EVOCAR_END 1")
            else if (it.startsWith("2 ")) say("EVOCAR_BEGIN 2", "ok", "EVOCAR_END 2") }
        p.say(READY)
        val l = link(p)
        assertTrue(failure { l.ask("dump", 2_000) }.contains("car_service restarted"))
        assertNull(l.end)
        assertEquals("ok\n", l.ask("dump", 2_000))
        l.close()
    }

    @Test
    fun endOfProcessFailsTheWaitingReadWithReason() = runBlocking {
        val p = FakePipe { if (it.endsWith("dump")) { say("EVOCAR_BEGIN 1", "EVOCAR_VALUE id=0x1"); exit() } }
        p.say(READY)
        val l = link(p)
        l.awaitReady(2_000)
        val waiting = async { failure { l.ask("dump", 20_000) } }
        assertTrue(waiting.await().contains("завершился"))
        assertTrue("дальше — сразу, без ожидания срока", failure { l.ask("dump", 20_000) }.contains("завершился"))

        val r = FakePipe { if (it.endsWith("dump")) { say("EVOCAR_BEGIN 1", "EVOCAR_VALUE id=0x1", "EVOCAR_BYE idle"); exit() } }
        r.say(READY)
        assertTrue("прощание посреди снимка", failure { link(r).ask("dump", 20_000) }.contains("EVOCAR_BYE idle"))

        val q = FakePipe()
        q.say(READY, "EVOCAR_BYE limit")
        q.drop()
        val m = link(q)
        until("конец замечен без чтений") { m.end != null }
        assertTrue(m.end!!, m.end!!.contains("EVOCAR_BYE limit") && m.end!!.contains("socket closed"))
    }

    @Test
    fun startFailureKeepsTheBinderReason() = runBlocking {
        val p = FakePipe()
        p.say("EVOCAR_FAIL DeadObjectException: Transaction failed on small parcel; remote process probably died")
        p.exit()
        val why = failure { link(p).awaitReady(2_000) }
        assertTrue(why, com.evolute.evodeck.core.SelinuxWindowPolicy.binderFail(why))
        val e = FakePipe()
        e.raw("sh: app_process: not found\n".toByteArray(), err = true)
        e.exit()
        assertTrue(failure { link(e).awaitReady(2_000) }.contains("not found"))
        assertTrue(failure { link(FakePipe()).awaitReady(50) }.contains("не ответил"))
    }

    /** Старый dex на `serve learn` поднимает прежний serve, а он умеет писать в машину. */
    @Test
    fun oldServeIsRefused() = runBlocking {
        val p = FakePipe()
        p.say("EVOCAR_READY")
        assertTrue(failure { link(p).awaitReady(2_000) }.contains("старый"))
        assertEquals(17, LearnProtocol.readyPid("EVOCAR_READY learn=1 pid=17 limit=1"))
        assertNull(LearnProtocol.readyPid("EVOCAR_READY pid=17"))
    }

    @Test
    fun closeEndsTheProcess() = runBlocking {
        val good = FakePipe { if (it == "quit") { say("EVOCAR_BYE quit"); exit() } }
        good.say(READY)
        link(good).run { awaitReady(2_000); close() }
        assertEquals(listOf("quit"), good.written.toList())
        assertTrue(good.closed && good.killed.isEmpty())

        val hung = FakePipe()
        hung.say(READY)
        val l = link(hung)
        l.awaitReady(2_000)
        val waiting = async(Dispatchers.Default) { failure { l.ask("dump", 20_000) } }
        until("запрос ушёл") { hung.written.contains("1 dump") }
        l.close()
        assertEquals("на quit не вышел", listOf(4242), hung.killed.toList())
        assertTrue(hung.closed)
        assertTrue("ожидающий освобождён", waiting.await().contains("закрыт"))
        l.close()
    }

    @Test
    fun pingKeepsTheProcessAliveAndStops() = runBlocking {
        val p = FakePipe()
        p.say(READY)
        val l = link(p, pingMs = 20L)
        until("ping") { p.written.count { it == "ping" } >= 2 }
        assertTrue("клиент напоминает о себе чаще, чем процесс теряет терпение", LearnLink.PING_MS * 3 < LearnProtocol.IDLE_S * 1_000L)
        l.close()
        // Напоминание, начатое до закрытия, может дописаться сразу после него.
        Thread.sleep(80)
        val n = p.written.size
        Thread.sleep(80)
        assertEquals(n, p.written.size)
    }

    @Test
    fun commandIsReadOnlyBoundedAndKillsOnlyItself() {
        val c = LearnProtocol.command("/data/local/tmp/evodeck/evo.dex")
        assertTrue(c, c.contains("timeout -s KILL 2430 app_process /system/bin EvoCar serve learn 2400 60"))
        assertFalse(c.contains("setenforce"))
        val k = LearnProtocol.killCommand(7)
        assertTrue(k, k.contains("/proc/7/cmdline") && k.contains("grep -q 'EvoCar serve learn' && kill -9 7"))
    }
}
