package com.evolute.evodeck.core.wheel

import com.evolute.evodeck.core.Journal
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Журнал кнопок руля: какое событие пришло и какое действие выполнено.
 * Кольцевой буфер в памяти (экран «Кнопки руля» показывает последние строки)
 * плюс дублирование в общий [Journal] (`wheel: …`).
 *
 * События приходят с main-лупера сервиса и из корутин климата, поэтому доступ
 * синхронизирован.
 */
object WheelLog {
    private const val MAX = 150
    private const val SHOWN = 40
    private val buf = ArrayDeque<String>()
    private val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Synchronized
    fun add(text: String) {
        val line = text.trim()
        if (line.isEmpty()) return
        val stamped = "${time.format(Date())}  $line"
        if (buf.size >= MAX) buf.pollFirst()
        buf.addLast(stamped)
        runCatching { Journal.line("wheel: $line") }
    }

    /** Последние [SHOWN] строк, свежие внизу. */
    @Synchronized
    fun lines(): List<String> = buf.toList()

    @Synchronized
    fun dump(): String = if (buf.isEmpty()) "(журнал пуст)" else buf.joinToString("\n")

    @Synchronized
    fun clear() = buf.clear()
}
