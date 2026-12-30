package com.evolute.evodeck.core.brakelight

/**
 * Политика рынка (docs/BRAKE-LIGHTS.md, 4.4).
 * STRICT — удержание только пока замедление ≥ 0.7 м/с² (проверенная редакция R13-H).
 * ANTI_FLICKER — полные [BrakeLightSettings.holdMs] даже ниже 0.7 (новая редакция, нужна юр. проверка).
 */
enum class MarketPolicy { R13H_STRICT, R13H_ANTI_FLICKER }

/**
 * Настройки контроллера. Мастер-выключатель по умолчанию OFF, актуатор по умолчанию
 * недоступен (dryRun=false → [UnavailableActuator]). Реального актуатора в сборке нет.
 */
data class BrakeLightSettings(
    val master: Boolean = false,
    /** true — [DryRunActuator] (только журнал); false — [UnavailableActuator]. */
    val dryRun: Boolean = false,
    val policy: MarketPolicy = MarketPolicy.R13H_STRICT,
    /** Порог включения, м/с² (R13-H «должен» > 1.3). */
    val decelOn: Double = 1.3,
    /** ACTIVE → HOLD при decel < decelOn − hysteresis. */
    val hysteresis: Double = 0.3,
    /** Удержание после окончания сильной рекуперации. */
    val holdMs: Long = 3_000,
    /** Ниже — немедленный OFF; ON недостижим. */
    val minSpeedKmh: Double = 10.0,
    /** Окно оценки замедления (400–500 мс). */
    val windowMs: Long = 500,
    /** decel ≥ decelOn должно держаться столько, прежде чем ACTIVE. */
    val debounceOnMs: Long = 150,
    /** После отпускания не включать раньше (против мигания). */
    val minOffMs: Long = 300,
    /** Старше — немедленный OFF. */
    val staleMs: Long = 300,
    /** Данные пропали во время включения и не вернулись за это время — FAULT. */
    val faultStaleMs: Long = 2_000,
    /** Длинный спуск: дольше не держим, повтор только после decel < 0.7. */
    val maxOnMs: Long = 10_000,
    /** Больше включений за минуту — FAULT (скорее всего шум). */
    val maxActivationsPerMin: Int = 20,
    /** Реальный актуатор: обратная связь должна подтвердить ON за это время. */
    val feedbackTimeoutMs: Long = 200,
    /** Как часто повторять set(true) (продление аренды у реального актуатора). */
    val renewMs: Long = 100,
    /**
     * Участвует ли мощность в решении. По поездке 06.12 знак подтверждён (минус = заряд),
     * но единица под вопросом (вероятно ток, А), и обогрев добавляет +10…+17 на стоянке.
     * Поэтому по умолчанию — нет.
     */
    val usePower: Boolean = false,
    /** При usePower: ON только если powerKw ≤ −regenOnKw. */
    val regenOnKw: Double = 1.0
) {
    /** Клампы из раздела 4.5. NaN и мусор — к значениям по умолчанию. */
    fun validated(): BrakeLightSettings {
        val d = BrakeLightSettings()
        fun dbl(x: Double, def: Double) = if (x.isFinite()) x else def
        val on = dbl(decelOn, d.decelOn).coerceIn(1.0, 2.5)
        val hyst = dbl(hysteresis, d.hysteresis).coerceIn(0.1, 0.5).coerceAtMost(on - DECEL_MAY)
        return copy(
            decelOn = on,
            hysteresis = hyst,
            holdMs = holdMs.coerceIn(0L, 3_000L),
            minSpeedKmh = dbl(minSpeedKmh, d.minSpeedKmh).coerceIn(10.0, 30.0),
            windowMs = windowMs.coerceIn(400L, 500L),
            debounceOnMs = debounceOnMs.coerceIn(100L, 300L),
            minOffMs = minOffMs.coerceIn(200L, 2_000L),
            staleMs = staleMs.coerceIn(100L, 500L),
            faultStaleMs = faultStaleMs.coerceIn(1_000L, 5_000L),
            maxOnMs = maxOnMs.coerceIn(1_000L, 15_000L),
            maxActivationsPerMin = maxActivationsPerMin.coerceIn(1, 20),
            feedbackTimeoutMs = feedbackTimeoutMs.coerceIn(50L, 500L),
            renewMs = renewMs.coerceIn(50L, 200L),
            regenOnKw = dbl(regenOnKw, d.regenOnKw).coerceIn(0.5, 50.0)
        )
    }

    companion object {
        /** R13-H: ≤ 0.7 м/с² стоп включаться не должен. */
        const val DECEL_MAY = 0.7
        /** Ускорение сильнее — немедленный OFF. */
        const val ACCEL_CANCEL = -0.3

        /** Хранится только то, что меняется в UI; пороги — константы этой версии. */
        fun encode(s: BrakeLightSettings): String =
            "master=${s.master};dryRun=${s.dryRun};policy=${s.policy.name}"

        fun decode(raw: String?): BrakeLightSettings {
            val kv = raw.orEmpty().split(';').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
            }.toMap()
            return BrakeLightSettings(
                master = kv["master"] == "true",
                dryRun = kv["dryRun"] == "true",
                policy = MarketPolicy.values().firstOrNull { it.name == kv["policy"] }
                    ?: MarketPolicy.R13H_STRICT
            )
        }
    }
}
