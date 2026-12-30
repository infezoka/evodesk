package com.evolute.evodeck.core

/**
 * Итог одной проверки локального ADB. Без Android-классов — логика ожидания покрыта тестами.
 * Перенесено из `client/sleepfix/Bridge.kt`.
 */
sealed class AdbCheck<out T> {
    /** adbd ответил на `echo ok`; [enabled] — значение `adb_enabled` как есть. */
    data class Up<T>(val session: T, val enabled: String) : AdbCheck<T>()

    /** Соединения нет: adbd не слушает, отказал в ключе или не ответил вовремя. */
    data class Down(val reason: String) : AdbCheck<Nothing>()
}

object AdbWait {

    /** Пауза между попытками подключиться после DoIP: adbd поднимается не сразу. */
    const val PAUSE_MS = 1_500L

    /** Сколько ждать adbd после успешной DoIP-рутины (не дольше общего срока). */
    const val AFTER_DOIP_MS = 15_000L

    /** Строка журнала по первой проверке: «не отвечает» и «adb_enabled=0» — разные причины. */
    fun describe(check: AdbCheck<*>): String = when (check) {
        is AdbCheck.Down -> "adb: ${Adb.HOST}:${Adb.PORT} не отвечает (${check.reason})"
        is AdbCheck.Up ->
            if (check.enabled == "1") "adb: подключено"
            else "adb: adbd отвечает, но adb_enabled=${check.enabled.ifBlank { "<пусто>" }} — включаем DoIP-рутиной"
    }

    /**
     * Ждать живой adbd после DoIP: повторять [attempt], пока он не ответит или не выйдет срок.
     * Ответивший adbd принимается и при `adb_enabled` ≠ 1 — рутина его уже подняла.
     *
     * @return сессия или null и причина последней неудачи
     */
    fun <T : Any> await(deadline: Deadline, pauseMs: Long = PAUSE_MS, attempt: () -> AdbCheck<T>): Pair<T?, String> {
        var last = "срок вышел до первой попытки"
        var tries = 0
        val session = deadline.retry(pauseMs) {
            tries++
            when (val c = attempt()) {
                is AdbCheck.Up -> c.session
                is AdbCheck.Down -> {
                    last = c.reason
                    null
                }
            }
        }
        return session to if (session != null) "" else "$last (попыток: $tries)"
    }
}
