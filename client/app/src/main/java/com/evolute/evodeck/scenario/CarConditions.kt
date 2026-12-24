package com.evolute.evodeck.scenario

/**
 * Состояния машины для условий сценариев (docs/FIRMWARE-COMPAT.md, «Состояния для условий сценариев»). Только чтение:
 * команд к ним нет. Номера — проверенной прошивки, на другой их находит по имени `CarIds`.
 *
 * Смысл значений взят из штатного адаптера и на машине не сверен. Код, которого мы не знаем, — «нет данных», а не
 * «нет»: правило по нему не срабатывает.
 */
object CarConditions {
    private fun flag(on: Set<Int>, off: Set<Int>): Map<Int, Double> = on.associateWith { 1.0 } + off.associateWith { 0.0 }
    private fun codes(vararg v: Int): Map<Int, Double> = v.associateWith { it.toDouble() }

    /** Номер → код сигнала → значение для правил; кода нет в карте — «нет данных». */
    private val DECODE: Map<String, Map<Int, Double>> = mapOf(
        // VCU_DRIVEREADY: 2 — в поездке, 0 — ГУ считает машину не готовой; 1 не встречали.
        "0x21400148" to flag(on = setOf(2), off = setOf(0)),
        "0x2140015b" to codes(0, 1, 2, 3, 4),
        "0x2140015c" to codes(0, 1, 2, 4),
        "0x2140015f" to codes(0, 1, 2),
        "0x21400461" to flag(on = setOf(1), off = setOf(0)),
        "0x2140043e" to flag(on = setOf(1), off = setOf(0)),
        "0x2140043f" to flag(on = setOf(1), off = setOf(0)),
        // BMS_ONCCONST: 1…4 — виды кабеля (3 — разгрузочный).
        "0x21400108" to flag(on = setOf(1, 2, 3, 4), off = setOf(0)),
        // Зарядка и разрядка: 2 — идёт; остальное — готова, закончена, ошибка.
        "0x2140011d" to flag(on = setOf(2), off = setOf(0, 1, 3, 4)),
        "0x2140011f" to flag(on = setOf(2), off = setOf(0, 1, 3, 4)),
        // EPB_STATES: 1 — затянут, 2 — отпущен, 3 и 4 — в движении.
        "0x214001c4" to flag(on = setOf(1), off = setOf(2, 3, 4)),
        "0x21400484" to flag(on = setOf(1), off = setOf(0)),
        "0x2140012e" to flag(on = setOf(1), off = setOf(0))
    )

    /** Номера всех состояний, вместе с теми, чьи коды не разобраны и идут как есть. */
    val IDS: Set<String> = DECODE.keys + setOf("0x21400452", "0x214001d5", "0x214001cf")

    /** Значения для правил по пришедшим [raw]; не пришло — ключа нет, неизвестный код — NaN. */
    fun decode(raw: Map<String, Double>): Map<String, Double> = DECODE.keys.filter { it in raw }.associateWith { id ->
        val v = raw.getValue(id)
        v.takeIf { it == Math.rint(it) }?.let { DECODE.getValue(id)[it.toInt()] } ?: Double.NaN
    }
}
