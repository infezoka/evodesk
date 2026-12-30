package com.evolute.evodeck.core.trip

/**
 * Мощность ВВБ из сырого `0x21600101`.
 *
 * На этой прошивке значение — **амперы** (`[Г, сильная]` в docs/TRIP-STATS.md и
 * проверка 12.12.2026): 40 А × 355 В ≈ 14 кВт, разгон 340 А ≈ 120 кВт. Поэтому
 * по умолчанию [PowerUnit.AMP]: кВт = `raw × U / 1000`, U из `0x21600100`.
 */
object BattPower {
    /** Допустимый диапазон напряжения ВВБ, В: вне него значение не используем. */
    val VOLT_RANGE = 150.0..500.0

    fun kw(raw: Double?, volt: Double?, unit: PowerUnit, lastVolt: Double? = null): Double? {
        if (raw == null || raw.isNaN() || raw.isInfinite()) return null
        if (unit == PowerUnit.KW) return raw
        val u = when {
            volt != null && volt in VOLT_RANGE -> volt
            lastVolt != null && lastVolt in VOLT_RANGE -> lastVolt
            else -> return null
        }
        return raw * u / 1000.0
    }

    fun validVolt(volt: Double?): Double? = volt?.takeIf { it in VOLT_RANGE }
}
