package com.evolute.evodeck.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/*
 * Кто и когда держит поток машины (docs/PERFORMANCE.md, «Владение потоком»). Без Android — JVM-тесты.
 */

/**
 * Держатели потока [VehicleGateway] в процессе. Неизменяемое значение: замена целиком под
 * `@Synchronized`, чтение без блокировки. Чистая логика, покрыта JVM-тестом.
 */
internal class FeedOwners(val names: Set<String> = emptySet()) {
    val wanted: Boolean get() = names.isNotEmpty()
    fun add(owner: String): FeedOwners = if (owner in names) this else FeedOwners(names + owner)
    fun remove(owner: String): FeedOwners = if (owner in names) FeedOwners(names - owner) else this

    companion object {
        private val seq = AtomicInteger()

        /**
         * Имя держателя для одного экземпляра экрана. Главных экранов бывает несколько сразу (26.12.2026 в 22:02:28 закрылись
         * три): под общим именем «home» уход первого отнимал поток у остальных.
         */
        fun unique(base: String): String = "$base#${seq.incrementAndGet()}"
    }
}

/**
 * Межпроцессное владение потоком: файл `vehicle.feed.lock`. Блокировку снимает сама ОС, когда процесс умер, поэтому
 * после kill поток не залипает. Рядом — `vehicle.feed.owner`: кто взял последним, только для журнала.
 *
 * На процесс — один экземпляр: закрытие второго канала того же файла в Linux сняло бы и первую блокировку.
 */
internal class FeedLock(private val dir: File) {
    enum class Result { OWNED, BUSY, ERROR }

    private var lock: FileLock? = null
    private var channel: FileChannel? = null

    /** Почему последний [acquire] вернул [Result.ERROR]. */
    var error: String = ""
        private set

    val held: Boolean get() = lock?.isValid == true

    fun acquire(who: String): Result {
        if (held) return Result.OWNED
        release()
        var ch: FileChannel? = null
        return try {
            val c = RandomAccessFile(File(dir, LOCK), "rw").channel
            ch = c
            val l = try {
                c.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (l == null) {
                c.close()
                Result.BUSY
            } else {
                channel = c
                lock = l
                runCatching { File(dir, OWNER).writeText(who) }
                Result.OWNED
            }
        } catch (t: Throwable) {
            runCatching { ch?.close() }
            error = t.message ?: t.javaClass.simpleName
            Result.ERROR
        }
    }

    fun release() {
        runCatching { lock?.release() }
        runCatching { channel?.close() }
        lock = null
        channel = null
    }

    /** Кто ведёт поток, когда он занят; пусто — неизвестно. */
    fun leader(): String = runCatching { File(dir, OWNER).readText().trim().take(80) }.getOrDefault("")

    companion object {
        const val LOCK = "vehicle.feed.lock"
        const val OWNER = "vehicle.feed.owner"
    }
}

/**
 * Ожидание занятого потока — что писать в журнал. Обычная передача от приборки укладывается в 1–2 с: это не сбой, и строки «уже ведёт
 * другой процесс» нет. Она появляется один раз и только если поток не отдают дольше [LOG_AFTER_MS].
 */
internal class FeedWait {
    data class Got(val ms: Long, val from: String)

    private var since = -1L
    private var last = 0L
    private var from = ""
    private var logged = false

    /** Попытка в [now] не удалась. Не null — пора написать в журнал: сколько мс уже ждём. */
    fun busy(now: Long, leader: String): Long? {
        // Давно не пробовали — это новое ожидание, а не часть прежнего.
        if (since < 0L || now - last > GAP_MS) {
            since = now
            logged = false
        }
        last = now
        from = leader
        if (logged || now - since < LOG_AFTER_MS) return null
        logged = true
        return now - since
    }

    /** Поток получен. null — ждать не пришлось. */
    fun owned(now: Long): Got? = (if (since < 0L || now - last > GAP_MS) null else Got(now - since, from)).also { reset() }

    fun reset() {
        since = -1L
        logged = false
    }

    companion object {
        const val LOG_AFTER_MS = 5_000L
        /** Больше самой длинной паузы между попытками. */
        const val GAP_MS = 10_000L
    }
}

/** Решения о передаче потока. */
internal object FeedHandover {
    /**
     * Последний держатель ушёл — поток живёт ещё столько. 26.12.2026 главный экран закрывался и открывался за 2–4 с, и каждый раз
     * поток уходил приборке и обратно: EvoCar запускался дважды, рвалась запись поездки. Меньше 10 с, которые `:cluster`
     * верит отметке `vehicle.ui-wanted`.
     */
    const val LINGER_MS = 8_000L

    /** Паузы между попытками забрать занятый поток: приборка отдаёт его в пределах своего шага (1 с). */
    private val RETRY_MS = longArrayOf(500L, 1_000L, 2_000L)
    private const val RETRY_MAX_MS = 3_000L

    fun retryMs(attempt: Int): Long = RETRY_MS.getOrElse(attempt) { RETRY_MAX_MS }

    enum class Release {
        /** Держатели ещё есть, либо отпускает тот, кто и не держал, а поток уже дожидается срока. */
        KEEP,
        /** Последний ушёл: подождать [LINGER_MS]. */
        LINGER,
        /** Гасить сразу: поток никто не держал (`:cluster`), он не идёт или ГУ засыпает. */
        STOP
    }

    /** [before] и [after] — держатели до и после ухода; [lingering] — отсчёт [LINGER_MS] уже идёт. */
    fun onRelease(before: FeedOwners, after: FeedOwners, running: Boolean, awake: Boolean, lingering: Boolean): Release = when {
        after.wanted -> Release.KEEP
        lingering && !before.wanted -> Release.KEEP
        before.wanted && running && awake -> Release.LINGER
        else -> Release.STOP
    }

    enum class AfterEnd {
        /** Поднять снова. */
        RESUME,
        /** Поднять, когда ГУ проснётся. */
        ON_WAKE,
        NOTHING
    }

    /** Цикл потока кончился сам, без [VehicleGateway.stop]: ГУ «моргнуло» сном или сбой. Блокировку к этому моменту уже отпустили. */
    fun afterEnd(wanted: Boolean, awake: Boolean): AfterEnd = when {
        !wanted -> AfterEnd.NOTHING
        awake -> AfterEnd.RESUME
        else -> AfterEnd.ON_WAKE
    }
}

/** Открытые экраны одного вида. Повторные [enter] и [leave] безвредны. */
internal class OpenScreens {
    private var names = FeedOwners()

    @Synchronized
    fun enter(name: String) {
        names = names.add(name)
    }

    /** true — закрылся последний; для уже закрытого экрана и пока открыты другие — false. */
    @Synchronized
    fun leave(name: String): Boolean {
        val left = names.remove(name)
        val last = left !== names && !left.wanted
        names = left
        return last
    }
}

/**
 * Одна работа за раз: повторный [start] ничего не делает, а [replace] ждёт, пока прежние закончат начатый шаг.
 * Отмена корутины не прерывает блокирующий вызов, и без ожидания две работы шли бы одновременно.
 */
internal class SoloJob(private val scope: CoroutineScope) {
    private var job: Job? = null
    /** Все ещё не закончившие: отменённую до старта работу ждать мало — перед ней могла быть другая. */
    private var unfinished: List<Job> = emptyList()

    val active: Boolean @Synchronized get() = job?.isActive == true

    @Synchronized
    fun start(block: suspend CoroutineScope.() -> Unit): Boolean {
        if (job?.isActive == true) return false
        launchAfterOld(block)
        return true
    }

    @Synchronized
    fun replace(block: suspend CoroutineScope.() -> Unit) {
        job?.cancel()
        launchAfterOld(block)
    }

    private fun launchAfterOld(block: suspend CoroutineScope.() -> Unit) {
        val old = unfinished.filterNot { it.isCompleted }
        val j = scope.launch {
            old.joinAll()
            block()
        }
        job = j
        unfinished = old + j
    }
}
