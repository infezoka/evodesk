package com.evolute.evodeck.core.trip

import kotlin.math.abs
import kotlin.math.roundToInt

/** Производные показатели для UI: без деления на ноль и без отрицательных «расходов». */
object TripMetrics {
    fun per100(kwh: Double?, km: Double): Double? =
        if (kwh == null || km < 0.5) null else kwh / km * 100.0

    fun avgKmh(km: Double, ms: Long): Double? =
        if (ms < 60_000L) null else km / (ms / 3_600_000.0)

    fun regenPct(s: TripStats): Int? =
        if (s.battOutKwh < 0.05) null
        else ((s.regenKwh / s.battOutKwh) * 100.0).coerceIn(0.0, 100.0).roundToInt()

    fun liters(pct: Double, tankLiters: Double?): Double? {
        val tank = tankLiters?.takeIf { it > 0 } ?: return null
        return pct * tank / 100.0
    }

    fun lPer100(liters: Double?, km: Double): Double? =
        if (liters == null || km < 0.5) null else liters / km * 100.0

    /**
     * Падение запаса хода на топливе за запись, км (`rng_s − rng_e`). Рост (заправка,
     * пересчёт) — 0. Нет обоих концов — null.
     */
    fun fuelRangeDropKm(s: TripStats): Int? {
        val a = s.rangeFuelStartKm ?: return null
        val b = s.rangeFuelEndKm ?: return null
        if (a <= 0 || b < 0) return null
        return (a - b).coerceAtLeast(0)
    }

    /**
     * Уровень не сдвинулся, хотя ДВС ехал или запас на топливе упал: «0.0 %» — ложь. Так было со всеми
     * поездками до 1.118 (вместо уровня читалась температура стекла) и бывает при шаге датчика 1 %.
     */
    fun fuelLevelStuck(s: TripStats): Boolean {
        if (s.fuelStartPct == null || s.fuelUsedPct > 0.0 || s.refuels > 0) return false
        val drop = fuelRangeDropKm(s) ?: 0
        return drop >= MIN_RANGE_DROP_KM || s.distanceIceKm >= MIN_ICE_KM
    }

    /**
     * Оценка расхода в % бака по запасу хода: `drop / (rng_s / level_s)`, т. е. по
     * «км на 1 %», которые сама машина заложила в начале записи. Это оценка (≈):
     * оценщик запаса хода машины учитывает стиль езды.
     */
    fun fuelPctByRange(s: TripStats): Double? {
        val drop = fuelRangeDropKm(s)?.takeIf { it > 0 } ?: return null
        val level = s.fuelStartPct?.takeIf { it > 0.0 } ?: return null
        val range = s.rangeFuelStartKm?.takeIf { it > 0 } ?: return null
        // drop ≤ range (rng_e ≥ 0), поэтому оценка не превышает уровень в начале.
        return drop / (range / level)
    }

    /** Израсходовано топлива для UI: по датчику уровня или (≈) по запасу хода. */
    data class FuelUse(val pct: Double, val estimated: Boolean, val rangeDropKm: Int?)

    fun fuelUse(s: TripStats): FuelUse? {
        if (s.fuelStartPct == null && fuelRangeDropKm(s) == null) return null
        val drop = fuelRangeDropKm(s)
        if (s.fuelUsedPct > 0.0 || s.refuels > 0) return FuelUse(s.fuelUsedPct, false, drop)
        val est = fuelPctByRange(s)
        if (est != null) return FuelUse(est, true, drop)
        return if (s.fuelStartPct != null) FuelUse(0.0, false, drop) else null
    }

    /**
     * Машина без датчика уровня (сигнала нет в CarService): процентов не посчитать,
     * но запас хода на топливе приходит — показываем его убыль. null — уровень есть или запаса нет.
     */
    fun fuelRangeOnlyKm(s: TripStats): Int? = if (s.fuelStartPct != null) null else fuelRangeDropKm(s)

    /**
     * Почему «ДВС не работал» может быть неправдой; null — сомневаться не в чем. [rpmProven] — ID оборотов
     * хоть раз показал на этой машине цикл пуска ([com.evolute.evodeck.core.EngineRpmProof]).
     */
    fun engineDoubt(s: TripStats, rpmProven: Boolean): String? {
        if (rpmProven || s.engineKnownMs <= 0L || s.engineMs > 0L) return null
        val drop = fuelRangeDropKm(s) ?: 0
        return if (drop >= MIN_RANGE_DROP_KM) {
            "запас на топливе упал на $drop км, а обороты пуска не показали: ДВС мог работать"
        } else {
            "сигнал оборотов на этой машине ещё не проверен пуском ДВС"
        }
    }

    const val MIN_RANGE_DROP_KM = 3
    const val MIN_ICE_KM = 5.0

    /**
     * Доли в процентах методом наибольшего остатка: сумма всегда ровно 100 (если
     * есть хоть один ненулевой сегмент). `[81, 19, 0]`, `[33,33,34]`.
     */
    fun shares(vararg parts: Double): IntArray {
        val sum = parts.sumOf { it.coerceAtLeast(0.0) }
        if (sum <= 0.0) return IntArray(parts.size)
        val raw = parts.map { it.coerceAtLeast(0.0) / sum * 100.0 }
        val base = raw.map { it.toInt() }.toMutableList()
        var left = 100 - base.sum()
        val order = raw.indices.sortedByDescending { raw[it] - base[it] }
        var i = 0
        while (left > 0 && order.isNotEmpty()) {
            base[order[i % order.size]] += 1
            left--
            i++
        }
        return base.toIntArray()
    }

    /** Точность для расхода: 0,1; для энергии — 0,01. */
    fun one(v: Double?): String = v?.let { "%.1f".format(java.util.Locale.ROOT, it) } ?: "—"

    fun two(v: Double?): String = v?.let { "%.2f".format(java.util.Locale.ROOT, it) } ?: "—"

    fun int(v: Double?): String = v?.let { abs(it).roundToInt().toString() } ?: "—"
}
