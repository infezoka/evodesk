package com.evolute.evodeck.core

import java.io.IOException

/**
 * Ответ apply-скрипта. Пустой файл `sh` исполняет молча и с кодом 0, и до 30.12.2026 такая тишина превращалась в «OK»: в журнале стояло
 * «скрипт ответил „OK“», а помощника кнопок не было.
 */
internal object ApplyReply {

    fun silent(script: String): String = "$script: скрипт ничего не ответил — файл на машине пуст или вызов оборван"

    /** Последняя непустая строка; тишина — ошибка. */
    fun last(script: String, out: String): String = out.lines().lastOrNull { it.isNotBlank() }?.trim() ?: throw IOException(silent(script))

    /** Итог — строка `APPLY_OK`/`APPLY_SKIP`. `APPLY_FAIL` и ответ без итога — ошибка: сделал ли скрипт дело, неизвестно. */
    fun result(script: String, out: String): String {
        val last = last(script, out)
        val line = out.lines().map { it.trim() }.lastOrNull { it.startsWith("APPLY_") }
            ?: throw IOException("$script: нет итога APPLY_*, последняя строка — «${last.take(120)}»")
        if (line.startsWith("APPLY_FAIL")) throw IOException(line.take(200))
        return line
    }
}
