package com.evolute.evodeck.core.brakelight

/**
 * Замедление по скорости: линейная регрессия v(t) в скользящем окне 400–500 мс
 * (docs/BRAKE-LIGHTS.md, 1.3). Положительное значение — торможение, м/с².
 *
 * Поэлементная разность целочисленной скорости непригодна: 1 км/ч = 0.28 м/с, на 10 Гц
 * это ±2.8 м/с² шума. Регрессия по окну сглаживает квант; один шаг 1 км/ч в окне 500 мс
 * даёт не больше ≈0.75 м/с², то есть ниже порога 1.3.
 *
 * При опросе 1 Гц (текущий VehicleGateway) в окно попадает одна точка — оценки нет,
 * и контроллер честно остаётся в «нет данных». Нужна подписка 10–20 Гц.
 */
class DecelEstimator(
    windowMs: Long = 500,
    /** Минимум точек в окне. */
    private val minSamples: Int = 3,
    /** Минимальный охват окна по времени, мс. */
    private val minSpanMs: Long = 300
) {
    val windowMs: Long = windowMs.coerceIn(400L, 500L)

    private val t = ArrayDeque<Long>()
    private val v = ArrayDeque<Double>()

    fun reset() {
        t.clear()
        v.clear()
    }

    /** Добавляет отсчёт. Время назад или нечисловая скорость — окно сбрасывается. */
    fun add(nowMs: Long, speedKmh: Double) {
        if (!speedKmh.isFinite()) {
            reset()
            return
        }
        val last = t.lastOrNull()
        if (last != null) {
            if (nowMs < last) reset()
            else if (nowMs == last) {
                // Повтор того же момента: берём новое значение.
                v.removeLast()
                t.removeLast()
            }
        }
        t.addLast(nowMs)
        v.addLast(speedKmh / 3.6)
        while (t.isNotEmpty() && nowMs - t.first() > this.windowMs) {
            t.removeFirst()
            v.removeFirst()
        }
    }

    val samples: Int get() = t.size

    /** м/с², > 0 — торможение; null — мало точек или окно короче [minSpanMs]. */
    fun decel(): Double? {
        val n = t.size
        if (n < minSamples) return null
        if (t.last() - t.first() < minSpanMs) return null
        val t0 = t.first()
        var mt = 0.0
        var mv = 0.0
        for (i in 0 until n) {
            mt += (t[i] - t0) / 1000.0
            mv += v[i]
        }
        mt /= n
        mv /= n
        var cov = 0.0
        var varT = 0.0
        for (i in 0 until n) {
            val dt = (t[i] - t0) / 1000.0 - mt
            cov += dt * (v[i] - mv)
            varT += dt * dt
        }
        if (varT <= 0.0) return null
        val slope = cov / varT
        return if (slope.isFinite()) -slope else null
    }
}
