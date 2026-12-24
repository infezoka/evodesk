package com.evolute.evodeck.scenario

/** Допуск сравнения значений с плавающей точкой. */
internal const val EPS = 1e-6

/** Оператор сравнения. */
enum class CmpOp(val symbol: String) {
    GT(">"), GE(">="), LT("<"), LE("<="), EQ("=="), NE("!=");

    fun test(v: Double, ref: Double): Boolean = when (this) {
        GT -> v > ref
        GE -> v >= ref - EPS
        LT -> v < ref
        LE -> v <= ref + EPS
        EQ -> Math.abs(v - ref) <= EPS
        NE -> Math.abs(v - ref) > EPS
    }

    /**
     * Значение ушло из условия с запасом [h] — триггер можно взвести снова.
     * Для EQ/NE гистерезис трактуется как полуширина окна вокруг [ref].
     */
    fun rearmed(v: Double, ref: Double, h: Double): Boolean = when (this) {
        GT, GE -> v < ref - h || (h == 0.0 && !test(v, ref))
        LT, LE -> v > ref + h || (h == 0.0 && !test(v, ref))
        EQ -> Math.abs(v - ref) > maxOf(h, EPS)
        NE -> Math.abs(v - ref) <= maxOf(h, EPS)
    }

    /**
     * Условие остаётся истинным при защёлке: значение ещё внутри полосы [h].
     * Для NE полоса не расширяется — «не равно» не должно залипать вблизи [ref].
     */
    fun held(v: Double, ref: Double, h: Double): Boolean = when (this) {
        GT, GE -> v >= ref - h
        LT, LE -> v <= ref + h
        EQ -> Math.abs(v - ref) <= maxOf(h, EPS)
        NE -> Math.abs(v - ref) > EPS
    }

    companion object {
        fun parse(s: String): CmpOp =
            values().firstOrNull { it.name == s || it.symbol == s }
                ?: throw IllegalArgumentException("op: $s")
    }
}

/**
 * Системные события. Обвязка ([ScenarioRuntime]) выпускает только [RUNTIME];
 * READY и APP_FOREGROUND остаются в enum ради совместимости сохранённых правил,
 * но источника у них нет — редактор их не предлагает и не сохраняет.
 */
enum class SystemEvent {
    BOOT_READY, ACC_ON, READY, APP_FOREGROUND, TIME;

    companion object {
        /**
         * События, которые реально выпускает ScenarioRuntime:
         * BOOT_READY — раз за загрузку ГУ, ACC_ON — пробуждение ГУ (PowerGate.awake false→true),
         * TIME — смена минуты.
         */
        val RUNTIME: List<SystemEvent> = listOf(BOOT_READY, ACC_ON, TIME)
    }
}

/** Событие от обвязки. Для TIME [arg] — время "HH:mm", для APP_FOREGROUND — пакет. */
data class EngineEvent(val kind: SystemEvent, val arg: String? = null)

/** Триггер правила: что запускает проверку условий и выполнение действий. */
sealed interface Trigger {

    /** Сигнал, за которым следит триггер, или null для событий. */
    val signalKey: String? get() = null

    /**
     * Переход значения сигнала в [to] (и, если задано, из [from]).
     * Первое увиденное значение переходом не считается.
     */
    data class Change(val signal: String, val to: Double, val from: Double? = null) : Trigger {
        override val signalKey: String get() = signal
    }

    /**
     * Пересечение порога: условие `signal op value` должно держаться [debounceMs],
     * повторное срабатывание — только после выхода из условия на [hysteresis].
     * Если условие истинно уже на первом значении, триггер не сработает,
     * пока значение хотя бы раз не выйдет из условия.
     */
    data class Threshold(
        val signal: String,
        val op: CmpOp,
        val value: Double,
        val hysteresis: Double = 0.0,
        val debounceMs: Long = 0L
    ) : Trigger {
        override val signalKey: String get() = signal
    }

    /** Системное событие; [arg] = null совпадает с любым аргументом. */
    data class Event(val kind: SystemEvent, val arg: String? = null) : Trigger {
        fun matches(e: EngineEvent): Boolean = e.kind == kind && (arg == null || arg == e.arg)
    }
}
