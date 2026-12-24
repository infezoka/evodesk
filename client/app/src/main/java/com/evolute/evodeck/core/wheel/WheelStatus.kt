package com.evolute.evodeck.core.wheel

/**
 * Протокол агента `evo-keys.js` → [WheelKeyService] (abstract-сокет `evodeck_keys_v1`).
 *
 * Агент открывает **новое соединение на каждое нажатие**: одна строка и close. Поэтому разрыв
 * соединения — норма, а не сбой, и состояние детектора на нём сбрасывать нельзя.
 *
 * Строки:
 * - `GESTURE <keyCode> <SINGLE|LONG> <eventTime> <seq>` — жест от агента;
 *   Последним может идти `cap`: штатный обработчик нажатие не получил (для 231 — Sera молчит);
 * - `VOICE <состояние>` — кто отвечает на 231: `sera=on|off|absent|unknown want=on|off …`;
 * - `PING <что угодно>` — самопроверка сокета из экрана «Кнопки руля».
 */
object WheelProtocol {
    const val SOCKET = "evodeck_keys_v1"

    sealed class Line {
        data class Gesture(
            val keyCode: Int, val gesture: WheelGesture, val seq: Long?, val captured: Boolean = false
        ) : Line()
        data class Voice(val state: String) : Line()
        data class Ping(val tag: String) : Line()
    }

    fun parse(raw: String): Line? {
        val parts = raw.trim().split(Regex("\\s+"))
        if (parts.isEmpty()) return null
        return when (parts[0]) {
            "GESTURE" -> {
                if (parts.size < 3) return null
                val code = parts[1].toIntOrNull() ?: return null
                if (code !in 1..999) return null
                val gesture = WheelGesture.byToken(parts[2]) ?: return null
                Line.Gesture(code, gesture, parts.getOrNull(4)?.toLongOrNull(), "cap" in parts.drop(5))
            }
            "VOICE" -> Line.Voice(parts.drop(1).joinToString(" "))
            "PING" -> Line.Ping(parts.drop(1).joinToString(" "))
            else -> null
        }
    }
}

/**
 * Состояние приёмника для экрана диагностики: запущен ли сервис, слушает ли сокет,
 * сколько строк пришло и когда, последняя ошибка. Пишет сервис, читает UI.
 */
object WheelStatus {
    @Volatile var serviceRunning: Boolean = false
    @Volatile var listening: Boolean = false
    @Volatile var connections: Long = 0
    @Volatile var gestures: Long = 0
    /** Строк, пришедших broadcast'ом (агент не смог в сокет под Enforcing). */
    @Volatile var broadcasts: Long = 0
    @Volatile var lastLine: String = ""
    @Volatile var lastLineAt: Long = 0L
    @Volatile var lastPingAt: Long = 0L
    @Volatile var lastError: String = ""
    /** Последнее состояние Sera на 231 от EvoKeys. */
    @Volatile var voiceState: String = ""
    @Volatile var startedAt: Long = 0L

    fun reset() {
        serviceRunning = false
        listening = false
        connections = 0
        gestures = 0
        broadcasts = 0
        lastLine = ""
        lastLineAt = 0L
        lastPingAt = 0L
        lastError = ""
        voiceState = ""
        startedAt = 0L
    }
}
