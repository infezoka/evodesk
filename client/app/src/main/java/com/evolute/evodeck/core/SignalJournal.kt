package com.evolute.evodeck.core

/**
 * Каких сигналов машина не отдаёт: одна строка в журнал за процесс. Набор свойств CarService у машин
 * разный (23.12.2026: «propId is not in config list» на топливо, мощность привода, уставку климата),
 * а в `vehicle.json` сырых значений нет — по пакету логов это было не увидеть.
 * Чистая логика, один поток.
 */
internal class SignalPresence(private val frames: Int = FRAMES) {
    private val seen = HashSet<String>()
    private var count = 0

    /** Сигналы со значением — после того как [feed] вернул строку. */
    val present: Set<String> get() = HashSet(seen)

    /** Строка — один раз, после [frames] кадров: в первых кадрах после загрузки значения могут запаздывать. */
    fun feed(expected: List<String>, raw: Map<String, Double>): String? {
        if (count >= frames) return null
        seen.addAll(raw.keys)
        if (++count < frames) return null
        val missing = expected.filter { it !in seen }
        return if (missing.isEmpty()) "сигналы: приходят все ${expected.size}"
        else "сигналы: нет ${missing.size} из ${expected.size} — ${missing.joinToString(" ")}"
    }

    companion object {
        /** ~10 с потока 5 Гц. */
        const val FRAMES = 50
    }
}

/** Обороты ДВС в журнал: первое значение, пуски и остановки с максимумом. Чистая логика, один поток. */
internal class EngineRpmLog(
    private val threshold: Double = VehicleGateway.ENGINE_ON_RPM_HV,
    private var left: Int = MAX_LINES
) {
    private var first = true
    private var running = false
    private var streak = 0
    private var peak = 0.0

    fun feed(rpm: Double?, proven: Boolean): String? {
        if (rpm == null || left <= 0) return null
        val run = rpm > threshold && rpm <= EngineRpmCard.MAX_RPM
        if (run) peak = maxOf(peak, rpm)
        if (first) {
            first = false
            running = run
            return line("обороты ДВС: первое значение ${RpmCapture.fmt(rpm)}, цикл пуска ${if (proven) "пройден" else "ещё не пройден"}")
        }
        streak = if (run != running) streak + 1 else 0
        if (streak < EngineRpmProof.STREAK) return null
        streak = 0
        running = run
        if (run) return line("ДВС заработал: ${RpmCapture.fmt(rpm)} об/мин")
        val max = peak
        peak = 0.0
        return line("ДВС остановился: ${RpmCapture.fmt(rpm)}, максимум ${RpmCapture.fmt(max)} об/мин")
    }

    private fun line(s: String): String {
        left--
        return s
    }

    companion object {
        /** За процесс: журнал общий, частые пуски не должны вытеснить остальное. */
        const val MAX_LINES = 60
    }
}
