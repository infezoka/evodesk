package com.evolute.evodeck.core.trip

import com.evolute.evodeck.core.VehicleGateway

/**
 * Один кадр для интегратора: только то, что нужно статистике. Отдельный тип, чтобы
 * тесты и разбор CSV не зависели от Android/`VehicleGateway`.
 */
data class TripSample(
    val tsMs: Long,
    val speedKmh: Double?,
    /** Сырой `0x21600101`, **амперы** ВВБ (имя `powerKw` в гейтвее — историческое). */
    val battRaw: Double?,
    /** Напряжение ВВБ `0x21600100`, В. */
    val hvVolt: Double?,
    /** Ток зарядки от сети `0x21600123`, А (на ходу 0). */
    val chargeA: Double?,
    /** Обороты `0x2140016c`; сигнала может не быть — null. */
    val rpm: Double?,
    val fuelPct: Double?,
    val rangeFuelKm: Int?,
    val soc: Double?
) {
    companion object {
        fun of(s: VehicleGateway.State): TripSample = TripSample(
            tsMs = s.ts,
            speedKmh = s.speedKmh?.toDouble(),
            battRaw = s.powerKw,
            hvVolt = s.raw[VehicleGateway.VOLTAGE_ID],
            chargeA = s.raw[VehicleGateway.MOTOR_CURRENT_ID],
            rpm = s.raw[VehicleGateway.ENGINE_RPM_ID],
            fuelPct = s.fuel,
            rangeFuelKm = s.rangeFuel,
            soc = s.soc
        )
    }
}
