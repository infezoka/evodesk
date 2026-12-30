package com.evolute.evodeck.core.trip

enum class ChargeSource { REGEN, GENERATOR, GRID, OTHER }

/**
 * Каждую порцию энергии, принятую ВВБ, относим ровно к одному источнику — так
 * сумма в UI сходится по построению (без двойного счёта, который был при
 * `motor_current × U`, где `0x21600123` — ток зарядки от сети).
 */
object EnergySplit {
    fun source(speedKmh: Double?, engine: EngineState, chargeA: Double?): ChargeSource {
        val v = speedKmh ?: 0.0
        return when {
            chargeA != null && chargeA > 1.0 && v < 1.0 -> ChargeSource.GRID
            engine == EngineState.ON -> ChargeSource.GENERATOR
            engine == EngineState.OFF && v >= 1.0 -> ChargeSource.REGEN
            engine == EngineState.UNKNOWN && v >= 1.0 -> ChargeSource.REGEN
            else -> ChargeSource.OTHER
        }
    }
}
