package com.evolute.evodeck.core

/**
 * Короткий итог DoIP-рутины для журнала: logcat приложения на этой прошивке не виден, и причина отказа
 * терялась. VIN и байты обмена в журнал не попадают.
 */
object DoipTrace {
    private const val MAX = 300

    /** «127.0.0.1: failed to connect…; 192.168.69.4: security access FAILED (no seed)». */
    fun summary(lines: List<String>): String {
        val out = ArrayList<Pair<String, String>>()
        for (raw in lines) {
            val l = raw.trim()
            when {
                l.startsWith("=>") -> out += l.removePrefix("=>").trim().substringBefore(':') to "нет ответа"
                out.isEmpty() || l.isEmpty() || l.contains("VIN") || l.startsWith("target") -> Unit
                else -> out[out.size - 1] = out.last().first to l.substringBefore("->").trim()
            }
        }
        if (out.isEmpty()) return "не запускалась (срок вышел)"
        return out.joinToString("; ") { "${it.first}: ${it.second.take(80)}" }.take(MAX)
    }

    /**
     * Текст ошибки: что сделать пользователю. [canWrite] — есть ли `WRITE_SECURE_SETTINGS`; [listening] — порт 5555
     * открыт: отладка уже включена, и совет включить её сбил бы с толку.
     */
    fun failText(canWrite: Boolean, listening: Boolean = false): String =
        if (listening) "ADB включён, но не отвечает EvoDeck. Если ГУ спрашивает «Разрешить отладку» — разрешите навсегда и повторите"
        else if (canWrite) "не удалось включить ADB: порт 5555 не открылся, DoIP-рутина не ответила"
        else "не удалось включить ADB: DoIP-рутина не ответила, а права включать его самому у EvoDeck ещё нет. " +
            "Включите «Отладка по USB» в настройках ГУ и откройте EvoDeck: право он возьмёт сразу, дальше ADB поднимется сам"
}
