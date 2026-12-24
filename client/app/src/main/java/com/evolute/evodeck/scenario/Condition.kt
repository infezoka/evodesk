package com.evolute.evodeck.scenario

import java.time.LocalTime

/**
 * Условие правила, проверяется в момент срабатывания триггера.
 *
 * Дерево может быть любой глубины: [All] (И), [Any] (ИЛИ), [Not] (НЕ).
 * Сравнения адресуют сигнал коротким ключом ([Compare], как в [SignalCatalog])
 * или propId из `VehicleGateway` ([Signal], например `0x21400248`).
 */
sealed interface Condition {

    /** Вычислить условие без гистерезиса. Отсутствующий сигнал делает сравнение ложным. */
    fun eval(values: Map<String, Double>): Boolean

    /** Все вложенные условия истинны (пустой список — истина). */
    data class All(val items: List<Condition>) : Condition {
        override fun eval(values: Map<String, Double>) = items.all { it.eval(values) }
    }

    /** Хотя бы одно вложенное условие истинно (пустой список — ложь). */
    data class Any(val items: List<Condition>) : Condition {
        override fun eval(values: Map<String, Double>) = items.any { it.eval(values) }
    }

    /** Отрицание. */
    data class Not(val item: Condition) : Condition {
        override fun eval(values: Map<String, Double>) = !item.eval(values)
    }

    /** Сравнение `signal op value` по короткому ключу каталога (`speed`, `batteryTemp`). */
    data class Compare(val signal: String, val op: CmpOp, val value: Double) : Condition {
        override fun eval(values: Map<String, Double>): Boolean {
            val v = readSignal(values, signal) ?: return false
            return op.test(v, value)
        }
    }

    /**
     * Сравнение по propId (`0x21400248` — масса сиденья водителя, `0x216004b0` — температура
     * салона, `0x2140045a` — замок). Короткий ключ тоже принимается: lookup идёт по каталогу.
     */
    data class Signal(val id: String, val op: CmpOp, val value: Double) : Condition {
        override fun eval(values: Map<String, Double>): Boolean {
            val v = readSignal(values, id) ?: return false
            return op.test(v, value)
        }
    }

    /**
     * Время суток `[from, to]` включительно, формат `HH:mm`.
     * Если `from > to`, диапазон переходит через полночь (22:00…06:00).
     * `from == to` — весь день.
     */
    data class TimeRange(val from: String, val to: String) : Condition {

        init {
            minutes(from)
            minutes(to)
        }

        fun contains(time: LocalTime): Boolean {
            val x = time.hour * 60 + time.minute
            val a = minutes(from)
            val b = minutes(to)
            return if (a == b) true else if (a < b) x in a..b else x >= a || x <= b
        }

        override fun eval(values: Map<String, Double>) = contains(LocalTime.now())

        private companion object {
            fun minutes(hhmm: String): Int {
                val m = Regex("^(\\d{1,2}):(\\d{2})$").find(hhmm.trim())
                    ?: throw IllegalArgumentException("timeRange: '$hhmm', ожидалось HH:mm")
                val h = m.groupValues[1].toInt()
                val min = m.groupValues[2].toInt()
                require(h in 0..23 && min in 0..59) { "timeRange: '$hhmm'" }
                return h * 60 + min
            }
        }
    }

    /**
     * Селектор передач в P. `0x21400149` (VCU_GEAR): P=15, R=13, N=0, D=14 — подтверждено
     * на машине (docs/VEHICLE-SIGNALS.md).
     */
    data class GearP(val parkValue: Double = 15.0) : Condition {
        override fun eval(values: Map<String, Double>): Boolean {
            val v = readSignal(values, SignalCatalog.GEAR_SELECTOR_ID) ?: return false
            return CmpOp.EQ.test(v, parkValue)
        }
    }
}

/** Все сигналы, упомянутые в условии (для валидации). */
internal fun Condition.signals(): List<String> = when (this) {
    is Condition.All -> items.flatMap { it.signals() }
    is Condition.Any -> items.flatMap { it.signals() }
    is Condition.Not -> item.signals()
    is Condition.Compare -> listOf(signal)
    is Condition.Signal -> listOf(id)
    is Condition.TimeRange -> emptyList()
    is Condition.GearP -> listOf(SignalCatalog.GEAR_SELECTOR_ID)
}

/**
 * Значение сигнала по ключу или propId. Карта движка содержит и короткие ключи,
 * и сырые propId из `VehicleGateway.state.raw`.
 */
internal fun readSignal(values: Map<String, Double>, token: String): Double? {
    values[token]?.let { return it }
    val lower = token.lowercase()
    values[lower]?.let { return it }
    val spec = SignalCatalog.byKey(token)
        ?: SignalCatalog.byKey(lower)
        ?: SignalCatalog.byId(token)
        ?: return null
    return values[spec.id] ?: values[spec.key]
}

/**
 * Вычисление дерева условий с правилом гистерезиса [hysteresis].
 *
 * Гистерезис применяется только к сигналам с единицей «°C» (температура салона):
 * состояние сравнения защёлкивается, пока значение не выйдет из полосы `value ± hysteresis`.
 * Для остальных сигналов (0/1, передачи) сравнение обычное — иначе «масса сиденья > 0,5»
 * оставалась бы истинной при нуле.
 *
 * Состояние защёлки живёт в экземпляре: движок держит один evaluator на правило
 * и сбрасывает его вместе с правилом. Пропадание сигнала сбрасывает защёлку.
 */
class ConditionEvaluator(private val hysteresis: Double = 0.0) {

    private val latched = HashMap<String, Boolean>()

    fun eval(
        condition: Condition,
        values: Map<String, Double>,
        time: LocalTime = LocalTime.now()
    ): Boolean = eval(condition, values, time, "")

    private fun eval(
        c: Condition,
        values: Map<String, Double>,
        time: LocalTime,
        path: String
    ): Boolean = when (c) {
        is Condition.All -> c.items.withIndex().all { (i, x) -> eval(x, values, time, "$path/$i") }
        is Condition.Any -> c.items.withIndex().any { (i, x) -> eval(x, values, time, "$path/$i") }
        is Condition.Not -> !eval(c.item, values, time, "$path/n")
        is Condition.Compare -> compare(c.signal, c.op, c.value, values, "$path/c:${c.signal}")
        is Condition.Signal -> compare(c.id, c.op, c.value, values, "$path/s:${c.id}")
        is Condition.TimeRange -> c.contains(time)
        is Condition.GearP -> c.eval(values)
    }

    private fun compare(
        token: String,
        op: CmpOp,
        ref: Double,
        values: Map<String, Double>,
        path: String
    ): Boolean {
        val v = readSignal(values, token)
        if (v == null) {
            latched.remove(path)
            return false
        }
        val h = hysteresisFor(token)
        if (h <= 0.0) return op.test(v, ref)
        val prev = latched[path] ?: false
        val next = if (prev) op.held(v, ref, h) else op.test(v, ref)
        latched[path] = next
        return next
    }

    /** Гистерезис имеет смысл только для температурных сигналов. */
    private fun hysteresisFor(token: String): Double {
        if (hysteresis <= 0.0) return 0.0
        val spec = SignalCatalog.byKey(token)
            ?: SignalCatalog.byKey(token.lowercase())
            ?: SignalCatalog.byId(token)
        return if (spec?.unit == "°C") hysteresis else 0.0
    }
}
