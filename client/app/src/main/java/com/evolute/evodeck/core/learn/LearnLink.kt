package com.evolute.evodeck.core.learn

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Запущенный процесс: stdin строками, stdout и stderr порциями. Вызовы блокируют, на главном потоке нельзя. */
interface LearnPipe : Closeable {
    class Chunk(val err: Boolean, val bytes: ByteArray)

    fun write(text: String)

    /** null — процесс завершился. */
    fun read(): Chunk?

    /** Завершить процесс [pid] силой: сам он на `quit` не вышел. */
    fun kill(pid: Int)
}

/** Команда и ответы `EvoCar serve learn` (`native/src/EvoCar.java`). */
object LearnProtocol {
    /** Молчание клиента, после которого процесс выходит сам: EvoDeck убит или ГУ проспало сеанс. */
    const val IDLE_S = 60
    /** Предел жизни процесса при любом сценарии. */
    const val LIMIT_S = 40 * 60

    fun command(dex: String): String =
        "export CLASSPATH=$dex; exec timeout -s KILL ${LIMIT_S + 30} app_process /system/bin EvoCar serve learn $LIMIT_S $IDLE_S"

    /** Только процесс обучения: чужой, занявший тот же pid, не трогаем. */
    fun killCommand(pid: Int): String =
        "tr '\\000' ' ' < /proc/$pid/cmdline 2>/dev/null | grep -q 'EvoCar serve learn' && kill -9 $pid; true"

    /** `EVOCAR_READY learn=1 pid=…`. У старого dex слова `learn=1` нет: такой процесс умеет писать, его не берём. */
    fun readyPid(line: String): Int? =
        if ("learn=1" !in line.split(' ')) null else Regex(" pid=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
}

/**
 * Разговор с одним процессом `EvoCar serve learn`. Без Android.
 *
 * Вывод читает свой поток: ответ, который никто не ждёт (запрос вышел по сроку), отбрасывается по номеру и не примут за
 * следующий снимок. stderr в снимок не попадает, его хвост нужен для причины обрыва.
 */
class LearnLink(private val pipe: LearnPipe, private val pingMs: Long = PING_MS, private val exitMs: Long = EXIT_MS) : Closeable {

    private class Answer(val n: Int) {
        val text = StringBuilder()
        var open = false
        val done = CompletableDeferred<String>()
    }

    private val turn = Mutex()
    private val lock = Any()
    private val writeLock = Any()
    private val ready = CompletableDeferred<Unit>()
    private val ended = CountDownLatch(1)
    private var waiting: Answer? = null
    private var seq = 0
    private var pid = 0
    /** Последние слова процесса: `EVOCAR_FAIL` вне ответа, `EVOCAR_BYE`, stderr. */
    private var last = ""
    private var stderr = ""

    /** Почему процесса больше нет; null — работает. */
    @Volatile
    var end: String? = null
        private set

    fun start() {
        thread(name = "learn-read", isDaemon = true) { readLoop() }
        thread(name = "learn-ping", isDaemon = true) {
            // Заодно держит соединение ADB: без данных сокет закрывается через 120 с.
            while (!ended.await(pingMs, TimeUnit.MILLISECONDS)) runCatching { send("ping") }
        }
    }

    suspend fun awaitReady(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { ready.await() } ?: throw IOException("процесс чтения не ответил за ${timeoutMs / 1000} с")
    }

    /** Ответ на [cmd] целиком. Срок вышел или процесс оборвался — [IOException] с причиной. */
    suspend fun ask(cmd: String, timeoutMs: Long): String = turn.withLock {
        val a = synchronized(lock) {
            end?.let { throw IOException(it) }
            Answer(++seq).also { waiting = it }
        }
        try {
            withContext(Dispatchers.IO) { send("${a.n} $cmd") }
            withTimeoutOrNull(timeoutMs) { a.done.await() } ?: throw IOException("машина не ответила за ${timeoutMs / 1000} с")
        } finally {
            synchronized(lock) { if (waiting === a) waiting = null }
        }
    }

    private fun send(line: String) = synchronized(writeLock) { pipe.write(line + "\n") }

    private fun readLoop() {
        val out = ByteArrayOutputStream()
        val why = try {
            while (true) {
                val c = pipe.read() ?: break
                if (c.err) {
                    synchronized(lock) { stderr = (stderr + String(c.bytes, Charsets.UTF_8)).takeLast(TAIL) }
                    continue
                }
                // Строка может прийти двумя порциями, в том числе посреди буквы.
                for (b in c.bytes) if (b == NL) {
                    val line = out.toString("UTF-8").trimEnd('\r')
                    synchronized(lock) { onLine(line) }
                    out.reset()
                } else out.write(b.toInt())
            }
            "процесс чтения завершился"
        } catch (t: Throwable) {
            "связь с процессом чтения оборвалась (${t.message ?: t.javaClass.simpleName})"
        }
        finish(why)
        ended.countDown()
    }

    /** Под [lock]. */
    private fun onLine(line: String) {
        val word = line.substringBefore(' ')
        val a = waiting
        when {
            word == "EVOCAR_PONG" || line.isEmpty() -> Unit
            word == "EVOCAR_READY" -> {
                val p = LearnProtocol.readyPid(line)
                if (p == null) ready.completeExceptionally(IOException("в машине старый EvoCar"))
                else {
                    pid = p
                    ready.complete(Unit)
                }
            }
            word == "EVOCAR_BEGIN" -> a?.open = line.substringAfter(' ') == a?.n.toString()
            word == "EVOCAR_END" -> if (a != null && a.open && line.substringAfter(' ') == a.n.toString()) {
                val text = a.text.toString()
                val fail = text.lineSequence().firstOrNull { it.startsWith("EVOCAR_FAIL") }
                if (fail == null) a.done.complete(text) else a.done.completeExceptionally(IOException(fail.take(200)))
            }
            // Процесс может попрощаться и посреди снимка.
            word == "EVOCAR_BYE" -> last = line.take(200)
            a != null && a.open -> a.text.append(line).append('\n')
            word == "EVOCAR_FAIL" || word == "EVOCAR_USAGE" -> last = line.take(200)
            else -> Unit
        }
    }

    private fun finish(why: String) = synchronized(lock) {
        if (end != null) return@synchronized
        val detail = last.ifEmpty { stderr.trim().lineSequence().lastOrNull().orEmpty() }
        val full = if (detail.isEmpty()) why else "$why: $detail"
        end = full
        ready.completeExceptionally(IOException(full))
        waiting?.done?.completeExceptionally(IOException(full))
        Unit
    }

    /** Завершить процесс и дождаться этого: `quit`, затем `kill`, затем закрытый stdin. Блокирует до [exitMs]. */
    override fun close() {
        finish("сеанс чтения закрыт")
        runCatching { send("quit") }
        if (!ended.await(exitMs, TimeUnit.MILLISECONDS)) {
            val p = synchronized(lock) { pid }
            if (p > 0) runCatching { pipe.kill(p) }
        }
        runCatching { pipe.close() }
        ended.countDown()
    }

    companion object {
        const val PING_MS = 15_000L
        const val EXIT_MS = 2_000L
        private const val TAIL = 300
        private const val NL = '\n'.code.toByte()
    }
}
