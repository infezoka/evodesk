package com.evolute.evodeck.core.trip

import java.util.Locale

/**
 * Единица «сырой» мощности ВВБ `0x21600101`.
 *
 * На машине подтверждено: **амперы** (docs/TRIP-STATS.md, поездка 12.12.2026:
 * 11.5 км, SOC −18.6 %, интеграл `raw × U / 1000` = 3.5 кВт·ч при ВВБ ≈ 19 кВт·ч;
 * трактовка «кВт» дала бы 10.5 кВт·ч = 55 % SOC). [KW] оставлен на случай другой
 * прошивки/канала, но по умолчанию — [AMP]. `VehicleGateway.State.powerKw`
 * исторически назван «кВт», хотя хранит эти же амперы.
 */
enum class PowerUnit { KW, AMP }

/**
 * Итог поездки. Поля сгруппированы так же, как блоки на экране «Статистика».
 * Старые имена (`distanceKm`, `battInKwh`, `battOutKwh`, `regenKwh`, `generatorKwh`,
 * `engineMs`) сохранены — на них завязаны `TripWidget` и `TripLogger.summary()`.
 */
data class TripStats(
    val version: Int = VERSION,
    val startWall: Long = 0L,
    val endWall: Long = 0L,

    /** Время записи, время в движении и «дыры» (нет кадров > 30 с). */
    val durationMs: Long = 0L,
    val movingMs: Long = 0L,
    val gapMs: Long = 0L,
    val interpMs: Long = 0L,
    val noPowerMs: Long = 0L,

    val distanceKm: Double = 0.0,
    val distanceEvKm: Double = 0.0,
    val distanceIceKm: Double = 0.0,
    val distanceUnknownKm: Double = 0.0,

    /** Энергия: отдано, принято, из них в движении. */
    val battOutKwh: Double = 0.0,
    val battInKwh: Double = 0.0,
    val battOutMovingKwh: Double = 0.0,
    val battInMovingKwh: Double = 0.0,

    /** Принятая энергия по источникам (сумма равна [battInKwh]). */
    val regenKwh: Double = 0.0,
    val generatorKwh: Double = 0.0,
    val gridKwh: Double = 0.0,
    val otherInKwh: Double = 0.0,
    /**
     * Те же источники «рекуперация» и «прочее», но только в движении — чтобы
     * [battUsedMovingKwh] считался той же формулой, что [battUsedKwh].
     */
    val regenMovingKwh: Double = 0.0,
    val otherInMovingKwh: Double = 0.0,
    /** ДВС не подтверждён: часть «рекуперации» могла быть генератором. */
    val regenAssumed: Boolean = false,

    val engineMs: Long = 0L,
    val engineMovingMs: Long = 0L,
    val engineParkedMs: Long = 0L,
    val engineStarts: Int = 0,
    val engineKnownMs: Long = 0L,
    val startedRunning: Boolean = false,

    val socStart: Double? = null,
    val socEnd: Double? = null,

    val fuelStartPct: Double? = null,
    val fuelEndPct: Double? = null,
    val fuelUsedPct: Double = 0.0,
    val refuels: Int = 0,
    val rangeFuelStartKm: Int? = null,
    val rangeFuelEndKm: Int? = null,

    val powerUnit: PowerUnit = PowerUnit.AMP,
    /** 5 — живая запись, 1 — пересчёт из старого CSV. */
    val sourceRateHz: Int = 5
) {
    /** Нетто отдано из ВВБ: «всего». */
    val netKwh: Double get() = battOutKwh - battInKwh

    /**
     * Энергия, реально взятая из ВВБ на движение: отдано минус рекуперация.
     * Заряд от сети и генератора **не вычитается** — он не «вернул» потраченное,
     * а пришёл извне (иначе расход уходил в минус после зарядки на стоянке).
     */
    val battUsedKwh: Double
        get() = (battOutKwh - regenKwh - otherInKwh).coerceAtLeast(0.0)

    /**
     * То же, но только пока машина ехала — **та же формула**: отдано в движении
     * минус рекуперация и «прочее» в движении (генератор в движении не вычитается,
     * как и в [battUsedKwh]).
     */
    val battUsedMovingKwh: Double
        get() = (battOutMovingKwh - regenMovingKwh - otherInMovingKwh).coerceAtLeast(0.0)

    /** Время в пути как на фото: «2 ч 03 мин» / «47 мин». */
    val durationText: String get() = formatDuration(durationMs)

    companion object {
        const val VERSION = 2

        /** Известная длительность: ноль — это «0 мин», а не «—» («нет данных»). */
        fun formatKnown(ms: Long): String = if (ms <= 0) "0 мин" else formatDuration(ms)

        fun formatDuration(ms: Long): String {
            if (ms <= 0) return "—"
            val totalMin = ms / 60_000L
            val h = totalMin / 60
            val m = totalMin % 60
            return if (h > 0) "$h ч %02d мин".format(Locale.ROOT, m) else "$m мин"
        }
    }
}
