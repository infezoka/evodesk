package com.evolute.evodeck.core.climate

import kotlin.math.abs

/**
 * Пресеты климата: одна кнопка — несколько подтверждённых команд.
 *
 * Ни одной «слепой» записи: команда добавляется, только если соответствующий
 * сигнал уже известен (defrost/fan/ac/targetTemp != null). Пустой список
 * означает «нет доступных команд», а не ошибку.
 *
 * Порядок команд важен: сначала режим, потом уставка/вентилятор. Паузы между
 * записями и проверку подтверждения канала делает [ClimateController].
 */
enum class ClimatePreset(val label: String, val targetC: Double? = null) {
    /** Обдув лобового стекла и максимальный вентилятор. */
    DEFROST("Обдув стекла"),

    /** Комфорт: 22 °C, A/C включён, вентилятор 3. */
    COMFORT("Комфорт", 22.0),

    /** Экономия: 24 °C, A/C включён, вентилятор 2. */
    ECO("Эко", 24.0);

    companion object {

        /**
         * Команды пресета для текущего снимка климата. Только не-null команды:
         * уже выполненное (например, A/C уже включён) и неизвестное (сигнал не
         * пришёл) отбрасываются. Уставка уходит со смещением [tuning]: в HVAC
         * идёт `target + bias`, а человек видит целевое значение пресета.
         */
        fun commands(
            preset: ClimatePreset,
            state: ClimateState,
            tuning: ClimateTuning = ClimateTuning()
        ): List<ClimateCommand> {
            val out = ArrayList<ClimateCommand>(3)
            when (preset) {
                DEFROST -> {
                    // Разморозка — отдельная клавиша-тумблер 0x21400366 (не режим обдува).
                    ClimateCommands.defrost(state, true)?.let(out::add)
                    if (state.fan != null) {
                        ClimateCommands.fan(ClimateLimits.FAN_MAX)?.let(out::add)
                    }
                }
                COMFORT -> {
                    addTemp(out, state, preset.targetC!!, tuning)
                    ClimateCommands.ac(state, true)?.let(out::add)
                    if (state.fan != null) ClimateCommands.fan(3)?.let(out::add)
                }
                ECO -> {
                    addTemp(out, state, preset.targetC!!, tuning)
                    ClimateCommands.ac(state, true)?.let(out::add)
                    if (state.fan != null) ClimateCommands.fan(2)?.let(out::add)
                }
            }
            return out
        }

        /** Есть ли хотя бы одна команда, которую можно отправить. */
        fun available(preset: ClimatePreset, state: ClimateState): Boolean =
            commands(preset, state).isNotEmpty()

        /**
         * Уставка добавляется, только если известна и отличается от целевой **с учётом
         * смещения**: readback машины уже смещённый, поэтому сравниваем с `target + bias`,
         * и мёртвая зона не даёт гонять «почти то же» значение.
         */
        private fun addTemp(
            out: MutableList<ClimateCommand>,
            state: ClimateState,
            target: Double,
            tuning: ClimateTuning
        ) {
            val cur = state.targetTemp ?: return
            val wire = tuning.wire(target) ?: return
            if (abs(cur - wire) < tuning.reachedToleranceC) return
            ClimateCommands.temp(wire)?.let(out::add)
        }
    }
}
