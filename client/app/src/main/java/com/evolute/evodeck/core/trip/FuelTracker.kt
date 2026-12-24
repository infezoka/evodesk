package com.evolute.evodeck.core.trip

/**
 * Расход топлива по проценту `FUEL_REMAINING`: медиана окна 60 с гасит плеск в баке,
 * изменение принимается, только если держится 30 с. Шаг датчика на машине не
 * подтверждён, поэтому литры считаются только при заданном объёме бака.
 */
class FuelTracker(
    private val windowMs: Long = 60_000L,
    private val settleMs: Long = 30_000L,
    private val refuelPct: Double = 3.0
) {
    private data class Point(val ts: Long, val pct: Double)

    private val window = ArrayDeque<Point>()
    private var stable: Double? = null
    private var candidate: Double? = null
    private var candidateSince = 0L

    var usedPct: Double = 0.0
        private set
    var refuels: Int = 0
        private set

    fun feed(tsMs: Long, pct: Double?) {
        if (pct == null || pct.isNaN() || pct !in 0.0..100.0) return
        val last = window.lastOrNull()?.ts
        if (last != null && tsMs < last) {
            if (tsMs < last - 5_000L) {
                // Часы ушли назад: окно недействительно, начинаем заново.
                window.clear()
                candidate = null
                candidateSince = 0L
            } else {
                return
            }
        }
        window.addLast(Point(tsMs, pct))
        while (window.isNotEmpty() && tsMs - window.first().ts > windowMs) window.removeFirst()
        val median = median()
        val s = stable
        if (s == null) {
            stable = median
            candidate = null
            return
        }
        if (candidate == null) {
            if (median < s - 0.1 || median > s + 0.1) {
                candidate = median
                candidateSince = tsMs
            }
            return
        }
        if (kotlin.math.abs(median - candidate!!) < 0.1) {
            if (tsMs - candidateSince >= settleMs) {
                val next = candidate!!
                if (next > s + refuelPct) {
                    refuels++
                } else if (next > s) {
                    // Небольшой рост (наклон/плеск) уменьшает уже начисленный расход.
                    usedPct = (usedPct - (next - s)).coerceAtLeast(0.0)
                } else if (next < s) {
                    usedPct += s - next
                }
                stable = next
                candidate = null
            }
        } else {
            candidate = median
            candidateSince = tsMs
        }
    }

    private fun median(): Double {
        val sorted = window.map { it.pct }.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
    }

    fun liters(tankLiters: Double?): Double? {
        val tank = tankLiters?.takeIf { it > 0 } ?: return null
        return usedPct * tank / 100.0
    }

    fun reset() {
        window.clear()
        stable = null
        candidate = null
        candidateSince = 0L
        usedPct = 0.0
        refuels = 0
    }

    /** Продолжение после сна: сохраняем уже израсходованное и число заправок. */
    fun restore(used: Double, refuelCount: Int) {
        usedPct = used
        refuels = refuelCount
    }
}
