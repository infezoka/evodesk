package com.evolute.evodeck.core.charge

import com.evolute.evodeck.core.VehicleGateway
import java.util.Locale

/** Что подключено к порту: код `BMS_ONCCONST`. На машине видели 0 и 2, остальное — по штатному адаптеру. */
enum class Cable(val title: String) {
    NONE("не подключён"),
    CHARGER("зарядный"),
    LOAD("для питания приборов (V2L)"),
    FAULT("подключён не полностью")
}

enum class ChargePhase(val title: String) {
    OFF("не заряжается"),
    PREPARING("подготовка"),
    SCHEDULED("ждёт времени по расписанию"),
    HEATING("греет батарею"),
    CHARGING("заряжается"),
    DONE("зарядка завершена"),
    ERROR("зарядка прекращена из-за ошибки"),
    NEED_PARK("не начнётся: нужна передача P"),
    SUPPLYING("отдаёт энергию"),
    SUPPLY_ERROR("ошибка отдачи энергии")
}

/**
 * Зарядка ВВБ из общего потока сигналов. Только чтение: команд, порогов и предупреждений здесь нет.
 *
 * Разбор кодов повторяет штатный адаптер F515 и «Настройки» (docs/CHARGE-SYSTEM.md). null — машина не ответила или
 * ответила тем, чего быть не может; ноль вместо молчания не подставляем.
 */
data class ChargeState(
    val cable: Cable? = null,
    val phase: ChargePhase? = null,
    /** Быстрая зарядка: `BMS_MODE` = 4. На машине её ещё не видели. */
    val dc: Boolean = false,
    val gridV: Double? = null,
    val gridA: Double? = null,
    val packV: Double? = null,
    /** Ток ВВБ, плюс — расход, минус — заряд. */
    val packA: Double? = null,
    val soc: Double? = null,
    val energyKwh: Double? = null,
    /** Принято батареей за этот сеанс зарядки. */
    val addedKwh: Double? = null,
    val remainMin: Int? = null,
    val cellMinC: Int? = null,
    val cellMaxC: Int? = null,
    val soh: Int? = null,
    val lockFault: Boolean = false
) {
    val active: Boolean get() = phase == ChargePhase.CHARGING || phase == ChargePhase.HEATING

    /** Из розетки, кВт: произведение напряжения и тока, коэффициент мощности не учтён. */
    val gridKw: Double? get() = if (gridV != null && gridA != null) gridV * gridA / 1000 else null

    /** В батарею, кВт; меньше нуля — расход (обогрев салона) больше того, что даёт сеть. */
    val packKw: Double? get() = if (packV != null && packA != null) 0.0 - packV * packA / 1000 else null

    /** «3 ч 5 мин» до полной; null — машина не прислала или ещё не посчитала. */
    val remainText: String? get() = remainMin?.let(::duration)

    /** «В батарею 1.2 кВт» или «Из батареи 1.0 кВт». */
    val packText: String? get() = packKw?.let { "${packWay(it)} ${one(Math.abs(it))} кВт" }

    /** Строки «название — значение» для диагностики. */
    fun rows(): List<Pair<String, String>> = buildList {
        add("Кабель" to (cable?.title ?: NO_DATA))
        add("Состояние" to (phase?.let { if (dc && active) "${it.title}, быстрая (DC)" else it.title } ?: NO_DATA))
        if (lockFault) add("Замок разъёма" to "не закрылся")
        if (active) add("До полной" to (remainText ?: NO_DATA))
        if (cable != Cable.NONE && !dc && (gridA ?: 0.0) > 0) {
            add("Из розетки" to listOfNotNull(gridKw?.let { "${one(it)} кВт" }, gridV?.let { "${it.toInt()} В" }, "${one(gridA!!)} А").joinToString(" · "))
        }
        packKw?.let { kw ->
            val amps = "${one(packV!!)} В · ${one(Math.abs(packA!!))} А"
            add(packWay(kw) to "${one(Math.abs(kw))} кВт · $amps")
        } ?: add("Батарея" to NO_DATA)
        if (cable == Cable.CHARGER && addedKwh != null) add("Принято за сеанс" to "${one(addedKwh)} кВт·ч")
        add("Заряд" to (listOfNotNull(soc?.let { "${one(it)} %" }, energyKwh?.let { "${one(it)} кВт·ч" }).joinToString(" · ").ifEmpty { NO_DATA }))
        add("Ячейки" to if (cellMinC != null && cellMaxC != null) "$cellMinC…$cellMaxC °C" else NO_DATA)
        add("Состояние батареи (SOH)" to (soh?.let { "$it %" } ?: NO_DATA))
    }

    companion object {
        const val NO_DATA = "нет данных"

        const val CABLE_ID = "0x21400108"
        const val AC_PHASE_ID = "0x2140011d"
        const val SUPPLY_ID = "0x2140011f"
        const val MODE_ID = "0x21400105"
        const val DC_PHASE_ID = "0x21400106"
        const val SOH_ID = "0x21400109"
        const val CELL_MAX_ID = "0x2140010a"
        const val CELL_MIN_ID = "0x2140010b"
        const val REMAIN_H_ID = "0x21400116"
        const val REMAIN_MIN_ID = "0x21400117"
        const val LOCK_FAULT_ID = "0x2140011b"
        const val HEAT_ID = "0x21400121"
        const val GRID_V_ID = "0x21400124"
        const val NEED_PARK_ID = "0x21400139"
        const val SCHEDULE_ID = "0x21400152"
        const val ADDED_ID = "0x2160010d"
        const val ENERGY_ID = "0x21600122"
        const val PACK_A_ID = "0x21600101"
        const val SOC_ID = "0x21600102"

        /** Номера, которых до зарядки в потоке не было, и их имена: по имени номер находится на другой раскладке. */
        val NAMES: Map<String, String> = mapOf(
            MODE_ID to "BMS_MODE",
            DC_PHASE_ID to "BMS_DCCHARGESTATE",
            SOH_ID to "BMS_SOH",
            CELL_MIN_ID to "BMS_MINCELLTEMP",
            REMAIN_H_ID to "BMS_CHGFINISHREMAINHOURTIME",
            REMAIN_MIN_ID to "BMS_CHGFINISHREMAINMINUTETIME",
            LOCK_FAULT_ID to "BMS_AC_CHGLOCK_FAULT",
            HEAT_ID to "BMS_HEAT_DISP",
            GRID_V_ID to "OBC_AC_VOLTAGE",
            NEED_PARK_ID to "VCU_PARKINGCHARGEREMINDER",
            SCHEDULE_ID to "VCU_CHARGECONTROLSTU",
            ADDED_ID to "BMS_CHGAMOUNT",
            ENERGY_ID to "BMS_NOW_SOE"
        )

        fun of(raw: Map<String, Double>): ChargeState {
            fun int(id: String, range: IntRange) = raw[id]?.takeIf { it == Math.rint(it) && it >= range.first && it <= range.last }?.toInt()
            fun num(id: String, from: Double, to: Double) = raw[id]?.takeIf { it in from..to }

            val dc = int(MODE_ID, 0..15) == 4
            val cable = when (int(CABLE_ID, 0..4)) {
                0 -> Cable.NONE
                2 -> Cable.CHARGER
                3 -> Cable.LOAD
                1, 4 -> Cable.FAULT
                else -> null
            }
            // SOH = 0 приходит вместе с ячейками по 60 °C при +4 на улице (260717): это пустой кадр, а не батарея.
            val soh = int(SOH_ID, 1..100)
            val cellMin = int(CELL_MIN_ID, -40..125)?.takeIf { soh != null }
            val cellMax = int(CELL_MAX_ID, -40..125)?.takeIf { soh != null }
            val hours = int(REMAIN_H_ID, 0..25)
            val minutes = int(REMAIN_MIN_ID, 0..59)
            return ChargeState(
                cable = cable,
                phase = phase(::int, dc, cable),
                dc = dc,
                gridV = num(GRID_V_ID, 1.0, 1000.0),
                gridA = num(VehicleGateway.MOTOR_CURRENT_ID, 0.0, 500.0),
                packV = num(VehicleGateway.VOLTAGE_ID, 150.0, 500.0),
                packA = num(PACK_A_ID, -1000.0, 1000.0),
                soc = num(SOC_ID, 0.0, 100.0),
                energyKwh = num(ENERGY_ID, 0.0, 100.0),
                addedKwh = num(ADDED_ID, 0.0, 59.9),
                // 0:00 посреди зарядки — машина ещё не посчитала.
                remainMin = if (hours != null && minutes != null) (hours * 60 + minutes).takeIf { it > 0 } else null,
                cellMinC = cellMin,
                cellMaxC = cellMax,
                soh = soh,
                lockFault = int(LOCK_FAULT_ID, 0..1) == 1
            )
        }

        private fun phase(int: (String, IntRange) -> Int?, dc: Boolean, cable: Cable?): ChargePhase? {
            when (int(SUPPLY_ID, 0..4)) {
                2 -> return ChargePhase.SUPPLYING
                4 -> return ChargePhase.SUPPLY_ERROR
            }
            if (dc) return when (int(DC_PHASE_ID, 0..7)) {
                0 -> ChargePhase.OFF
                1 -> ChargePhase.PREPARING
                3 -> ChargePhase.CHARGING
                4 -> ChargePhase.DONE
                5 -> ChargePhase.HEATING
                else -> null
            }
            if ((int(NEED_PARK_ID, 0..15) ?: 0) != 0) return ChargePhase.NEED_PARK
            return when (int(AC_PHASE_ID, 0..4)) {
                0 -> ChargePhase.OFF
                1 -> if (cable == Cable.CHARGER && int(SCHEDULE_ID, 0..3) == 1) ChargePhase.SCHEDULED else ChargePhase.PREPARING
                2 -> if (int(HEAT_ID, 0..7) == 2) ChargePhase.HEATING else ChargePhase.CHARGING
                3 -> ChargePhase.DONE
                4 -> ChargePhase.ERROR
                else -> null
            }
        }

        private fun packWay(kw: Double): String = if (kw >= 0.05) "В батарею" else "Из батареи"

        fun one(v: Double): String = String.format(Locale.US, "%.1f", v)

        private fun duration(min: Int): String =
            listOfNotNull((min / 60).takeIf { it > 0 }?.let { "$it ч" }, (min % 60).takeIf { it > 0 }?.let { "$it мин" }).joinToString(" ")
    }
}
