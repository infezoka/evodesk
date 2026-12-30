package com.evolute.evodeck.core.voice.asr

/**
 * Конец фразы. Громкость не годится: в салоне шум и музыка. Смотрим на текст: пока человек говорит, частичный текст растёт. Время — по
 * записанному звуку, а не по часам: если распознавание отстаёт, фраза не обрежется.
 *
 * Частичный текст служит только для этого и для показа на экране — команду по нему не выполняем.
 */
class SpeechEnd(
    private val maxMs: Long = MAX_MS,
    private val silenceMs: Long = SILENCE_MS,
    /** Сколько текст не должен меняться. */
    private val settleMs: (String) -> Long = { SETTLE_MS }
) {
    enum class Verdict { GOING, DONE, SILENCE }

    private var last = ""
    private var changedAt = 0L

    fun see(audioMs: Long, text: String): Verdict {
        val t = text.trim()
        if (t != last) {
            last = t
            changedAt = audioMs
        }
        return when {
            last.isEmpty() -> if (audioMs >= silenceMs) Verdict.SILENCE else Verdict.GOING
            audioMs >= maxMs || audioMs - changedAt >= settleMs(last) -> Verdict.DONE
            else -> Verdict.GOING
        }
    }

    companion object {
        const val MAX_MS = 10_000L
        const val SILENCE_MS = 5_000L
        const val SETTLE_MS = 1_300L
        /** Фраза оборвана на полуслове: «проложи маршрут до…» — человек вспоминает адрес. */
        const val SETTLE_UNFINISHED_MS = 2_500L
        /** Готовая команда целиком: ждать нечего. */
        const val SETTLE_COMMAND_MS = 800L
    }
}
