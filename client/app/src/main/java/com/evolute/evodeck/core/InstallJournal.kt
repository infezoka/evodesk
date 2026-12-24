package com.evolute.evodeck.core

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал установок APK: что, откуда и с каким результатом поставили.
 *
 * Хранится строкой на диске (`filesDir/install-journal.txt`), поэтому переживает
 * перезапуск приложения и виден после ребута. Старые строки обрезаются до
 * [MAX_LINES] — журнал нужен для разбора, а не как архив.
 *
 * Формат строки: `2026-12-09 14:05:11 | OK | pkg 1.2.3 | catalog:<url> | сообщение`.
 */
object InstallJournal {

    private const val FILE = "install-journal.txt"
    private const val MAX_LINES = 200
    private const val MAX_MESSAGE = 200

    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /** Записывает результат установки. Ошибки записи не валят установку. */
    @Synchronized
    fun record(ctx: Context, pkg: String, version: String, source: String, ok: Boolean, message: String) {
        val line = buildString {
            append(stamp.format(Date())).append(" | ")
            append(if (ok) "OK" else "FAIL").append(" | ")
            append(pkg.ifBlank { "?" })
            if (version.isNotBlank()) append(' ').append(version)
            append(" | ").append(source.ifBlank { "?" })
            val clean = message.replace('\n', ' ').replace('\r', ' ').trim()
            if (clean.isNotEmpty()) append(" | ").append(clean.take(MAX_MESSAGE))
        }
        runCatching {
            val file = File(ctx.filesDir, FILE)
            val old = if (file.exists()) file.readLines() else emptyList()
            file.writeText((old + line).takeLast(MAX_LINES).joinToString("\n") + "\n")
        }
        Journal.line("install: ${pkg.ifBlank { "?" }} ${if (ok) "ok" else "fail"} (${source.take(80)})")
    }

    /** Последние [n] строк в порядке записи (старые сверху, свежие снизу). */
    fun recent(ctx: Context, n: Int = 20): List<String> = runCatching {
        val file = File(ctx.filesDir, FILE)
        if (!file.exists()) return emptyList()
        file.readLines().filter { it.isNotBlank() }.takeLast(n.coerceAtLeast(0))
    }.getOrDefault(emptyList())

    fun clear(ctx: Context) {
        runCatching { File(ctx.filesDir, FILE).delete() }
    }
}
