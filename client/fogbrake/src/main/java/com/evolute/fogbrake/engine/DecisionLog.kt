package com.evolute.fogbrake.engine

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал решений для «Диагностики»: последние [limit] строк с меткой времени.
 *
 * Пишут сразу несколько потоков (тикер, чтение watch/serve, главный поток).
 * SimpleDateFormat не потокобезопасен, поэтому метка формируется под тем же замком,
 * что и очередь: раньше общий форматтер мог отдать чужое время или бросить исключение
 * прямо в цикле автоматики.
 */
internal class DecisionLog(
    private val limit: Int,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lines = ArrayDeque<String>()
    private val ts = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** Добавить строку; возвращает её вместе с меткой времени. */
    fun add(line: String): String = synchronized(lines) {
        val s = "${ts.format(Date(clock()))} $line"
        while (lines.size >= limit && lines.isNotEmpty()) lines.removeFirst()
        lines.addLast(s)
        s
    }

    fun recent(): List<String> = synchronized(lines) { lines.toList() }

    fun clear() {
        synchronized(lines) { lines.clear() }
    }
}
