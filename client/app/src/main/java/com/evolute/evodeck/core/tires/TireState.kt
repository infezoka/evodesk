package com.evolute.evodeck.core.tires

import java.math.BigDecimal
import java.math.RoundingMode

/** Колесо и его сигналы: номера проверенной прошивки, на другой их по имени переводит `CarIds`. */
enum class Wheel(val title: String, val pressureId: String, val tempId: String, val statusId: String) {
    LF("Переднее левое", "0x21600486", "0x21400487", "0x21400485"),
    RF("Переднее правое", "0x21600489", "0x2140048a", "0x21400488"),
    LR("Заднее левое", "0x2160048c", "0x2140048d", "0x2140048b"),
    RR("Заднее правое", "0x2160048f", "0x21400490", "0x2140048e")
}

/**
 * Одно колесо; null — машина не ответила или ответила не тем, что может быть у шины.
 *
 * [pressure] показываем в барах: штатные «Настройки» подписывают это же число «bar» и умножают на 100 для kPa.
 * [status] — коды прошивки, см. [STATUS]. Манометром и на машине не сверено (docs/VEHICLE-SIGNALS.md).
 */
data class Tire(val pressure: Double?, val tempC: Int?, val status: Int?) {

    /** Датчик молчит или неисправен: число от него старое или пустое, штатный экран его тоже прячет. */
    private val dead: Boolean get() = status == NO_DATA || status == SENSOR_FAULT

    /** До сотых и без лишних нулей: 2.2 → «2.2», 2.25 → «2.25»; нет данных — null. */
    val pressureNumber: String?
        get() {
            val v = pressure?.takeUnless { dead || Math.abs(it - NO_PRESSURE) < 0.005 } ?: return null
            val n = BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).toPlainString()
            return if (n.endsWith("0")) n.dropLast(1) else n
        }

    val pressureText: String get() = pressureNumber?.let { "$it $UNIT" } ?: NONE

    val tempText: String
        get() = tempC?.takeUnless { dead }?.let { "${if (it > 0) "+" else ""}$it °C" } ?: NONE

    /** Код 1 не переводим в «норма»: другого кода на машине ещё не видели. */
    val statusText: String
        get() = when (status) {
            null -> "статус: нет данных"
            1 -> "статус 1"
            else -> "статус $status: ${STATUS[status]}"
        }

    companion object {
        const val NONE = "—"
        const val UNIT = "бар"
        const val NO_DATA = 0
        const val SENSOR_FAULT = 2

        /** 0,9 на F515 штатный экран показывает как «-.-»: датчик ещё ничего не прислал. */
        const val NO_PRESSURE = 0.9

        /** Коды `BCM_TPMS_STATUS_*` по прошивке (`StateConstants.TireState`). */
        val STATUS = mapOf(
            NO_DATA to "нет данных от датчика",
            1 to "норма",
            SENSOR_FAULT to "неисправность датчика",
            3 to "садится батарея датчика",
            4 to "высокое давление",
            5 to "высокая температура",
            6 to "быстрая утечка",
            7 to "низкое давление",
            8 to "датчик не найден",
            9 to "медленная утечка"
        )
    }
}

/** Шины из общего потока сигналов. Только чтение: ни порогов, ни предупреждений, ни команд машине. */
data class TireState(val wheels: Map<Wheel, Tire>) {

    operator fun get(w: Wheel): Tire = wheels.getValue(w)

    companion object {
        /** Имена в таблице прошивки: по ним номера находятся на другой раскладке. */
        val NAMES: Map<String, String> = Wheel.entries.flatMap {
            listOf(
                it.pressureId to "BCM_TYREPRESSURE_${it.name}",
                it.tempId to "BCM_TYRETEMPERATURE_${it.name}",
                it.statusId to "BCM_TPMS_STATUS_${it.name}"
            )
        }.toMap()

        /** 7,9 — предел шкалы штатного экрана; у температуры — с запасом за рабочий диапазон датчиков. */
        private val PRESSURE = 0.0..7.9
        private val TEMP = -40..125

        fun of(raw: Map<String, Double>): TireState {
            fun int(id: String) = raw[id]?.takeIf { it == Math.rint(it) && Math.abs(it) < 1e6 }?.toInt()
            return TireState(Wheel.entries.associateWith { w ->
                Tire(
                    pressure = raw[w.pressureId]?.takeIf { it in PRESSURE },
                    tempC = int(w.tempId)?.takeIf { it in TEMP },
                    status = int(w.statusId)?.takeIf { it in Tire.STATUS }
                )
            })
        }
    }
}
