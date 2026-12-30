package com.evolute.evodeck.core.learn

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.EvoDex
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.SelinuxWindow
import com.evolute.evodeck.core.SelinuxWindowPolicy
import com.evolute.evodeck.core.compat.CompatRuntime
import dadb.AdbShellStream
import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Что [LearnReader] нужно от машины; в тестах — поддельное. Вызовы, кроме [single], блокируют. */
interface LearnPort : Closeable {
    /** Новое соединение ADB и проверенный `evo.dex`; прежнее закрывается. Файл не готов — исключение: ни процесса, ни чтений по-старому. */
    fun connect()

    /** Запустить `EvoCar serve learn` по соединению из [connect]. */
    fun launch(): LearnPipe

    /** Окно Permissive (или присоединение к уже открытому). null — не открылось. */
    fun window(): Closeable?

    /** Квота окон исчерпана — причина и срок для человека. */
    fun quota(): String?

    /** Прежний путь: отдельный `EvoCar <args>` на одно чтение. */
    suspend fun single(args: String): String

    fun log(text: String)
}

/**
 * Чтение машины на один сеанс обучения: один root-процесс и не больше одного окна Permissive на все снимки.
 *
 * Процесс не поднялся с самого начала — чтения идут по-старому, отдельными запусками. Поднялся и оборвался — пробуем
 * поднять снова, но уже без окна: второго окна за сеанс не будет, человек увидит причину.
 */
class LearnReader(
    private val port: LearnPort,
    private val readyMs: Long = READY_MS,
    private val link: (LearnPipe) -> LearnLink = { LearnLink(it) }
) {
    private val turn = Mutex()
    private val lock = Any()
    private var current: LearnLink? = null
    private var closed = false
    /** Процесс в этом сеансе уже работал. */
    private var worked = false
    private var windowUsed = false
    private var fallback = false
    private var reads = 0

    /** Снимок всех свойств — то же, что `EvoCar dump`. */
    suspend fun dump(): String = read("dump", DUMP_MS)

    /** Одно свойство: строка `EVOCAR_VALUE`. */
    suspend fun get(id: String, area: Int): String {
        require(Regex("0x[0-9a-f]{8}").matches(id))
        return read("get $id $area", GET_MS)
    }

    private suspend fun read(args: String, timeoutMs: Long): String = turn.withLock {
        val l = synchronized(lock) {
            if (closed) throw IOException(CLOSED)
            reads++
            if (fallback) null else current?.takeIf { it.end == null }
        }
        if (fallback) port.single(args) else (l ?: open())?.ask(args, timeoutMs) ?: port.single(args)
    }

    /** null — процесс не поднялся, дальше отдельными запусками. */
    private suspend fun open(): LearnLink? {
        try {
            withContext(Dispatchers.IO) { port.connect() }
            // Сначала без окна: Permissive мог быть и до нас, тогда окно не нужно.
            var why = attempt() ?: return opened()
            if (SelinuxWindowPolicy.binderFail(why)) {
                if (windowUsed) throw IOException("$LOST: $NO_SECOND_WINDOW")
                val w = withContext(Dispatchers.IO) { port.window() }
                if (w == null) port.quota()?.let { throw IOException(it) }
                else {
                    windowUsed = true
                    why = try {
                        attempt()
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) { runCatching { w.close() } }
                    } ?: return opened()
                }
            }
            if (worked) throw IOException("$LOST: $why. Прервите обучение и начните заново")
            fallback = true
            port.log("один процесс на сеанс не поднялся ($why) — читаю по-старому, отдельным запуском на снимок")
            return null
        } finally {
            // Сеанс закрыли, пока мы подключались: соединение могло открыться уже после close().
            if (fallback || synchronized(lock) { closed }) withContext(NonCancellable + Dispatchers.IO) { runCatching { port.close() } }
        }
    }

    private fun opened(): LearnLink? {
        port.log(if (worked) "процесс чтения поднят снова, без нового окна" else "один процесс чтения на сеанс, окон Permissive: ${if (windowUsed) 1 else 0}")
        worked = true
        return synchronized(lock) { current }
    }

    /** Поднять процесс. null — готов, иначе причина. */
    private suspend fun attempt(): String? {
        var l: LearnLink? = null
        try {
            withContext(Dispatchers.IO) {
                val next = link(port.launch())
                l = next
                // Прерванный сеанс этот процесс не увидит: без проверки он жил бы до своего срока.
                val old = synchronized(lock) { current.also { if (!closed) current = next } }
                next.start()
                old?.close()
                if (synchronized(lock) { closed }) throw IOException(CLOSED)
            }
            l!!.awaitReady(readyMs)
            return null
        } catch (t: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { l?.close() }
            if (t is CancellationException || synchronized(lock) { closed }) throw t
            return t.message ?: t.javaClass.simpleName
        }
    }

    /** Завершить процесс. Возвращается сразу; новых чтений уже не будет. */
    fun close(why: String) {
        val l = synchronized(lock) {
            if (closed) return
            closed = true
            current
        }
        thread(name = "learn-close", isDaemon = true) {
            runCatching { l?.close() }
            runCatching { port.close() }
            if (reads > 0) port.log("чтение закрыто ($why), чтений $reads")
        }
    }

    companion object {
        const val READY_MS = 12_000L
        /** Как у отдельного `dump`; обычный снимок на F515 — около 3 с. */
        const val DUMP_MS = 25_000L
        const val GET_MS = 8_000L
        const val CLOSED = "сеанс чтения закрыт"
        const val LOST = "процесс чтения оборвался и не поднялся снова"
        const val NO_SECOND_WINDOW = "второй раз за сеанс защиту SELinux не снимаю. Прервите обучение и начните заново"
    }
}

/** [LearnPort] поверх ADB машины. */
class AdbLearnPort(private val app: Context) : LearnPort {
    @Volatile
    private var adb: Adb? = null

    override fun connect() {
        close()
        val a = Adb(app)
        adb = a
        a.connect()
        runCatching { a.ensureRoot(Deadline.after(8_000L)) }
        // Отдельные запуски ([single]) берут тот же файл, поэтому и к ним не переходим.
        EvoDex.refusal(app, a)?.let { why ->
            close()
            throw IOException(why)
        }
    }

    override fun launch(): LearnPipe {
        val s = (adb ?: throw IOException("ADB не подключён")).openShell(LearnProtocol.command(EvoDex.DEX))
        return AdbPipe(s)
    }

    private inner class AdbPipe(private val s: AdbShellStream) : LearnPipe {
        override fun write(text: String) = s.write(text)
        override fun read(): LearnPipe.Chunk? {
            val p = s.read()
            return if (p.id == EXIT) null else LearnPipe.Chunk(p.id == STDERR, p.payload)
        }

        /** Отдельным соединением: поток процесса может быть уже неисправен. */
        override fun kill(pid: Int) = Adb(app, socketTimeout = 5_000, connectTimeout = 4_000).use {
            it.connect()
            it.shell(LearnProtocol.killCommand(pid))
            Journal.line("learn: процесс чтения $pid не вышел сам — завершён")
        }

        override fun close() = s.close()
    }

    override fun window(): Closeable? =
        SelinuxWindow.open(app, SelinuxWindowPolicy.LEARN_TAG)?.let { w -> Closeable { w.close("процесс чтения запущен") } }

    override fun quota(): String? =
        CompatRuntime.quotaNote(SelinuxWindowPolicy.waitMs(SelinuxWindowPolicy.LEARN_TAG, SystemClock.elapsedRealtime()))

    override suspend fun single(args: String): String {
        val a = args.split(' ')
        return (if (a[0] == "get") CompatRuntime.readOne(app, a[1], a[2].toInt()) else CompatRuntime.snapshot(app)).getOrThrow()
    }

    override fun log(text: String) = Journal.line("learn: $text")

    override fun close() {
        val a = adb
        adb = null
        runCatching { a?.close() }
    }

    private companion object {
        const val STDERR = 2
        const val EXIT = 3
    }
}
