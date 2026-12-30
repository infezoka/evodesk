package com.evolute.evodeck.core.voice.asr

import com.evolute.evodeck.core.voice.own.Heard
import java.io.Closeable

/** Словарь прохода. [PHRASE] — свободный текст и команды, [CONFIRM] — «да/нет». */
enum class AsrMode { PHRASE, CONFIRM }

/** Распознавание речи. Движок меняется здесь: остальной код знает только этот интерфейс. */
interface AsrEngine {
    val name: String

    /** Почему сейчас распознавать нечем; null — можно. */
    fun problem(): String?

    /** Новая фраза. Может загружать модель секунды — не с main. Не вышло — исключение с причиной. */
    fun open(mode: AsrMode): AsrStream
}

interface AsrStream : Closeable {
    /** Звук 16 кГц моно PCM16. */
    fun feed(pcm: ShortArray, size: Int)

    /** Что слышно к этой минуте. Только показать и понять, говорит ли ещё человек. */
    fun partial(): String

    fun finish(): Heard
}

/** Микрофон 16 кГц моно PCM16. */
interface PcmSource : Closeable {
    /** null — пишем; иначе причина отказа. */
    fun start(): String?

    /** Сколько отсчётов прочитано; меньше нуля — запись кончилась. */
    fun read(buf: ShortArray): Int

    /** Система отдаёт вместо голоса тишину; null — всё хорошо. */
    fun muted(): String? = null

    companion object {
        const val RATE = 16_000
    }
}
