package com.evolute.sleepfix

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал файлом: на этой прошивке приложение не видно в logcat, поэтому всё
 * значимое пишем в `files/sleepfix.log`. Без Android-классов, кроме фабрики [get] —
 * покрыт unit-тестами на временной папке.
 *
 * Файл лежит в закрытой папке приложения и исчезает вместе с ним при удалении, поэтому
 * в `/data/local/tmp/sleepfix/` попадают только файлы root-стороны (журнал обрезки, штамп,
 * блокировка), см. `FstrimFix`.
 *
 * Ограничен по размеру: когда файл больше [maxBytes], старая половина строк удаляется.
 */
class SleepLog(private val file: File, private val maxBytes: Int = MAX_BYTES) {

    @Synchronized
    fun line(text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        runCatching {
            file.parentFile?.mkdirs()
            file.appendText(format(System.currentTimeMillis(), body) + "\n")
            trimIfNeeded()
        }
    }

    fun info(text: String) = line(text)

    /** Ошибка с первыми строками стека: в журнале должно быть видно, что именно упало. */
    fun err(tag: String, t: Throwable) {
        line("ОШИБКА $tag: ${t.message ?: t.javaClass.simpleName}")
        // Каждый кадр — с начала строки: отступ добавит формат журнала (табуляции убираем).
        line(t.stackTraceToString().lineSequence().take(STACK_LINES).joinToString("\n") { it.trim() })
    }

    @Synchronized
    fun tail(n: Int): List<String> =
        if (!file.exists()) emptyList() else runCatching { file.readLines().takeLast(n) }.getOrDefault(emptyList())

    @Synchronized
    fun clear() {
        runCatching { file.delete() }
    }

    @Synchronized
    private fun trimIfNeeded() {
        if (file.length() <= maxBytes) return
        val lines = runCatching { file.readLines() }.getOrNull() ?: return
        val kept = lines.drop(lines.size / 2)
        file.writeText((listOf(MARK) + kept).joinToString("\n") + "\n")
    }

    companion object {
        const val FILE = "sleepfix.log"
        const val MAX_BYTES = 64 * 1024
        const val STACK_LINES = 8
        const val MARK = "(старая половина журнала удалена)"

        fun get(ctx: Context): SleepLog = SleepLog(File(ctx.filesDir, FILE))

        /** Строка журнала: время устройства, текст; продолжения стека сдвинуты пробелами. */
        fun format(nowMs: Long, text: String): String {
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(nowMs))
            val body = text.trim().replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\n      ")
            return "$time  $body"
        }

        /** Последний необработанный краш — в файл, чтобы он не потерялся без logcat. */
        fun installCrashHandler(ctx: Context) {
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { th, e ->
                runCatching { get(ctx).err("краш, поток ${th.name}", e) }
                prev?.uncaughtException(th, e)
            }
        }
    }
}
