package com.evolute.evodeck.core

import kotlin.math.floor

/**
 * Топливо и запас хода. Разбор логов — docs/RANGE-SIGNALS.md.
 *
 * Топливо `0x214028c3` (`FUEL_REMAINING`), Int, %: этот сигнал штатный адаптер отдаёт как `ID_VCH_FUEL`. На
 * машине видели одно значение, 87 (не литры: бак меньше); убыль и заправку — нет. До 1.118 читали `0x21600473` —
 * это датчик температуры стекла, а 87.5 — его «нет данных» (255 × 0,5 − 40).
 * Запас: три тройки «итого = электро + топливо» (сумма сходится 9 из 9 в дампах):
 *   B (по умолчанию): 0x21402821 / 0x21402822 / 0x21402823 — 932 = 20 + 912, «912» совпало с приборкой;
 *   A: 0x2140281e / 0x2140281f / 0x21402820 — 898 = 19 + 879, обновляется редко;
 *   C: 0x214028be / 0x214028bf / 0x214028c0 — 1080 = 21 + 1059.
 * НЕ ПОДТВЕРЖДЕНО НА МАШИНЕ ([RANGE_VERIFIED] = false): какой набор показывает приборка,
 * проверяется протоколом S0–S6. Итог берём из сигнала, расчётную сумму — только если итога нет.
 *
 * 0 км EV — валидное значение (ВВБ на резерве), не «нет данных». «Нет данных» — это
 * отсутствие ключа, NaN, -1, 65535 или значение вне 0…2500 км / 0…100 %.
 * Чистый Kotlin — для unit-тестов.
 */
object RangeSignals {

    const val FUEL_ID = "0x214028c3"

    /** Температура лобового стекла: в CSV до 1.118 она записана в колонку `fuel`. */
    const val NOT_FUEL_ID = "0x21600473"

    // Поездка 06.12.2026: B уменьшался синхронно, total = EV + fuel всё время
    // (1046 → 1003, EV 134 → 91, fuel 912). Набор подтверждён.
    const val RANGE_VERIFIED = true
    // Имя и источник подтверждены, изменение при заправке и работе ДВС — нет.
    const val FUEL_VERIFIED = false

    /** Разумные пределы. Вне них — сбой/заглушка, а не запас. */
    const val MAX_KM = 2500
    const val NO_DATA_RAW = 65535.0

    enum class SetId { A, B, C }

    data class RangeSet(
        val id: SetId,
        val totalId: String,
        val evId: String,
        val fuelId: String,
        val note: String
    ) {
        val ids: List<String> get() = listOf(totalId, evId, fuelId)
    }

    val SETS: List<RangeSet> = listOf(
        RangeSet(SetId.A, "0x2140281e", "0x2140281f", "0x21402820", "898 = 19 + 879; EV обновляется редко"),
        RangeSet(SetId.B, "0x21402821", "0x21402822", "0x21402823", "932 = 20 + 912; 912 совпало с приборкой"),
        RangeSet(SetId.C, "0x214028be", "0x214028bf", "0x214028c0", "1080 = 21 + 1059")
    )

    val DEFAULT = SetId.B

    /** Все ID — в watch-списке, чтобы смена набора не требовала перезапуска EvoCar. */
    val ALL_IDS: List<String> = SETS.flatMap { it.ids } + FUEL_ID

    fun set(id: SetId): RangeSet = SETS.first { it.id == id }

    /** «A»/«b»/мусор → набор; неизвестное — [DEFAULT]. */
    fun parseSet(s: String?): SetId =
        SetId.values().firstOrNull { it.name.equals(s?.trim(), ignoreCase = true) } ?: DEFAULT

    /** Километры или null (нет данных). 0 — валидно. */
    fun km(v: Double?): Int? {
        if (v == null || v.isNaN() || v == NO_DATA_RAW) return null
        if (v < 0.0 || v > MAX_KM) return null
        return v.toInt()
    }

    /** Процент топлива или null. */
    fun fuelPct(v: Double?): Double? {
        if (v == null || v.isNaN() || v == NO_DATA_RAW) return null
        return v.takeIf { it in 0.0..100.0 }
    }

    /** Запас по выбранному набору; любая часть может отсутствовать независимо. */
    data class Range(val total: Int?, val ev: Int?, val fuel: Int?) {
        val isEmpty: Boolean get() = total == null && ev == null && fuel == null
    }

    fun read(raw: Map<String, Double>, id: SetId): Range {
        val s = set(id)
        return Range(km(raw[s.totalId]), km(raw[s.evId]), km(raw[s.fuelId]))
    }

    /** Итог для показа: из сигнала; если его нет, а обе части есть — сумма с «≈». */
    fun formatTotal(r: Range): String = when {
        r.total != null -> "${r.total} км"
        r.ev != null && r.fuel != null -> "≈${r.ev + r.fuel} км"
        else -> "—"
    }

    /** Строка под итогом: «EV 20 · топливо 912»; отсутствующая часть — «—»; обе нет — «—». */
    fun formatParts(r: Range): String {
        if (r.ev == null && r.fuel == null) return "—"
        return "EV ${r.ev ?: "—"} · топливо ${r.fuel ?: "—"}"
    }

    /** Расхождение «итог − (EV + топливо)» для лаборатории; null — не посчитать. */
    fun mismatch(r: Range): Int? {
        val t = r.total ?: return null
        val e = r.ev ?: return null
        val f = r.fuel ?: return null
        return t - (e + f)
    }

    /** «87%»: округление вниз, чтобы не завышать остаток. Нет данных — «—». */
    fun formatFuel(pct: Double?): String = pct?.let { "${floor(it).toInt()}%" } ?: "—"

    /** Заполнение полосы 0..1 или null (полоса пустая, без заливки). */
    fun fuelFraction(pct: Double?): Float? = pct?.let { (it / 100.0).coerceIn(0.0, 1.0).toFloat() }
}
