package com.evolute.evodeck.core

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Лёгкий журнал событий: кольцевой буфер в памяти + последний краш на диске.
 * После [attach] строки также дописываются в `files/journal.log` (best-effort,
 * пачкой не чаще [JournalFile.FLUSH_DELAY_MS], с ротацией в `journal.log.1`).
 */
object Journal {
    private const val MAX = 200
    private val buf = ArrayDeque<String>()
    private val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private var crashFile: File? = null

    private var logFile: File? = null
    private val pending = ArrayList<String>()
    private var flushScheduled = false
    private var io: ScheduledExecutorService? = null

    @Synchronized
    fun line(text: String) {
        if (text.isBlank()) return
        if (buf.size >= MAX) buf.pollFirst()
        val entry = "${ts.format(Date())}  ${text.trim()}"
        buf.addLast(entry)
        if (logFile != null) {
            if (pending.size >= JournalFile.MAX_PENDING) pending.removeAt(0)
            pending.add(entry)
            scheduleFlush()
        }
    }

    fun err(tag: String, t: Throwable) {
        line("ОШИБКА $tag: ${t.message ?: t.javaClass.simpleName}")
        line(t.stackTraceToString().lineSequence().take(8).joinToString("\n"))
    }

    @Synchronized
    fun dump(): String = if (buf.isEmpty()) "(журнал пуст)" else buf.joinToString("\n")

    /** Чистит только буфер в памяти; файл `journal.log` остаётся для диагностики. */
    @Synchronized
    fun clear() = buf.clear()

    fun lastCrash(): String? = crashFile?.takeIf { it.exists() }?.runCatching { readText() }?.getOrNull()

    fun clearCrash() { crashFile?.runCatching { delete() } }

    /** Включить запись журнала в `files/journal.log`. Повторный вызов — no-op. */
    @Synchronized
    fun attach(ctx: Context) {
        if (logFile != null) return
        val f = runCatching { File(ctx.applicationContext.filesDir, JournalFile.NAME) }.getOrNull() ?: return
        logFile = f
        // Отметка старта процесса — чтобы в файле было видно границы сессий/ребутов.
        val head = "---- ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())} старт процесса"
        pending.add(head)
        // То, что уже успели записать в память до attach, тоже уходит в файл.
        pending.addAll(buf)
        scheduleFlush()
    }

    /** Синхронно дописать накопленное (краш-обработчик, тесты). */
    fun flushNow() {
        val batch = takePending() ?: return
        JournalFile.append(batch.first, batch.second)
    }

    @Synchronized
    private fun takePending(): Pair<File, List<String>>? {
        flushScheduled = false
        val f = logFile ?: return null
        if (pending.isEmpty()) return null
        val lines = ArrayList(pending)
        pending.clear()
        return f to lines
    }

    private fun scheduleFlush() {
        if (flushScheduled) return
        flushScheduled = true
        val ex = io ?: Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "evodeck-journal").apply { isDaemon = true }
        }.also { io = it }
        runCatching {
            ex.schedule(Runnable { runCatching { flushNow() } }, JournalFile.FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
        }.onFailure { flushScheduled = false }
    }

    /** Ставит глобальный обработчик необработанных исключений: пишет стек в файл и зовёт старый. */
    fun installCrashHandler(ctx: Context) {
        attach(ctx)
        crashFile = File(ctx.filesDir, "last-crash.txt")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, e ->
            runCatching {
                val head = "${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())}  поток ${th.name}\n"
                crashFile?.writeText(head + e.stackTraceToString())
            }
            runCatching {
                line("КРАШ в потоке ${th.name}: ${e.message ?: e.javaClass.simpleName}")
                flushNow()
            }
            prev?.uncaughtException(th, e)
        }
    }
}

/** Файловая часть журнала (чистая, JVM-тесты на временных файлах). */
internal object JournalFile {
    const val NAME = "journal.log"
    /** Порог ротации: текущий файл переименовывается в `journal.log.1`. */
    const val MAX_BYTES = 256L * 1024
    /** Пачка записей копится не дольше этого. */
    const val FLUSH_DELAY_MS = 2_000L
    /** Если запись в файл не успевает — старые несброшенные строки отбрасываются. */
    const val MAX_PENDING = 1_000

    fun shouldRotate(currentSize: Long, incoming: Long, max: Long = MAX_BYTES): Boolean =
        currentSize > 0 && currentSize + incoming > max

    fun backupOf(f: File): File = File(f.parentFile, f.name + ".1")

    /** Дописать строки; при переполнении — ротация. Ошибки глушатся (best-effort). */
    fun append(f: File, lines: List<String>, max: Long = MAX_BYTES): Boolean {
        if (lines.isEmpty()) return true
        return runCatching {
            val text = lines.joinToString(separator = "\n", postfix = "\n")
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (shouldRotate(if (f.exists()) f.length() else 0L, bytes.size.toLong(), max)) {
                val bak = backupOf(f)
                if (bak.exists()) bak.delete()
                if (!f.renameTo(bak)) f.delete()
            }
            f.appendBytes(bytes)
        }.isSuccess
    }
}
