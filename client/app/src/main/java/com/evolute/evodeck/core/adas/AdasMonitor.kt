package com.evolute.evodeck.core.adas

import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway

/**
 * Что и когда говорили штатные помощники: строка журнала на событие и строки для «Диагностики сигналов». Только чтение
 * CarProperty: в PPS, QNX и машину не пишет, своих предупреждений водителю не показывает и штатные не заменяет
 * (internal ADAS notes).
 */
object AdasMonitor {
    /** `MRR_FCWPREWARNING` — радар: опасное сближение. Коды не проверены. */
    const val FCW_ID = "0x214001dd"

    /** `MRR_AEBREQ` — радар просит торможение. Коды не проверены. */
    const val AEB_REQ_ID = "0x214001d9"

    /** `ESP_EMERGENCYBRAKESTS` — отсюда штатный адаптер берёт «сработало автоторможение». */
    const val AEB_ID = "0x214001b8"

    internal val FLAGS = linkedMapOf(
        AEB_ID to "экстренное торможение (ESP)",
        AEB_REQ_ID to "радар просит торможение",
        FCW_ID to "радар предупреждает о сближении"
    )

    private val log = AdasLog()

    fun onVehicle(s: VehicleGateway.State) {
        log.feed(s.raw, s.speedKmh, s.receivedAtMs ?: return)?.let { Journal.line("ADAS: $it") }
    }

    /** Свойство комплектации; нет доступа или не машина — пусто. */
    private fun config(name: String): String = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "seres.platform.config.$name") as String
    }.getOrDefault("")

    /** Какие датчики есть в комплектации: предупреждение о столкновении и автоторможение работают от радара впереди. */
    fun sensors(read: (String) -> String = ::config): List<Pair<String, String>> =
        AdasPps.SENSORS.map { (name, title) -> title to AdasPps.installed(read(name)) }

    /** Подпись и значение для экрана; пришедшее без расшифровки показываем кодом. */
    fun rows(raw: Map<String, Double>): List<Pair<String, String>> {
        fun flag(id: String) = when (val v = AdasWarn.byte(raw[id])) {
            null -> "нет данных"
            0 -> "нет"
            else -> "код $v"
        }
        return listOf(
            "Приборка" to AdasWarn.describe(AdasWarn.byte(raw[AdasWarn.ID])),
            "Экстренное торможение" to flag(AEB_ID),
            "Радар просит торможение" to flag(AEB_REQ_ID),
            "Радар предупреждает о сближении" to flag(FCW_ID),
            "Помеха двери слева" to flag("0x214001d5"),
            "Помеха двери справа" to flag("0x214001cf")
        )
    }
}

/** Из потока сигналов — строки журнала: по одной на новое предупреждение, без повторов и без потока. */
internal class AdasLog {
    private var warn = AdasWarn.NONE
    private val flags = HashMap<String, Int>()
    private val shownAt = HashMap<Int, Long>()
    private var hourAt = Long.MIN_VALUE
    private var lines = 0

    /** Новое предупреждение или смена признака радара/ESP; null — писать нечего. */
    @Synchronized
    fun feed(raw: Map<String, Double>, speedKmh: Int?, atMs: Long): String? {
        val out = ArrayList<String>(2)
        AdasWarn.byte(raw[AdasWarn.ID])?.let { code ->
            val changed = code != warn
            warn = code
            val recent = shownAt[code]?.let { atMs - it < REPEAT_MS } == true
            if (changed && !AdasWarn.none(code) && !recent) {
                shownAt[code] = atMs
                out += "приборка: ${AdasWarn.describe(code)}"
            }
        }
        for ((id, name) in AdasMonitor.FLAGS) {
            val v = AdasWarn.byte(raw[id]) ?: continue
            val was = flags.put(id, v) ?: continue
            if (v != was && v != 0) out += "$name, код $v"
        }
        if (out.isEmpty()) return null
        if (hourAt == Long.MIN_VALUE || atMs - hourAt >= HOUR_MS) {
            hourAt = atMs
            lines = 0
        }
        if (++lines > MAX_LINES) return null
        return out.joinToString("; ") + (speedKmh?.let { ", $it км/ч" } ?: "") +
            if (lines == MAX_LINES) " — дальше до конца часа не пишу" else ""
    }

    companion object {
        /** Круиз в пробке переключается часто: тот же код чаще не пишем. */
        const val REPEAT_MS = 30_000L
        const val HOUR_MS = 3_600_000L
        const val MAX_LINES = 60
    }
}
