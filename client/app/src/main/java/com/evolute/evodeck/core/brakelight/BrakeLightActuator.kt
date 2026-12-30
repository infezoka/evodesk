package com.evolute.evodeck.core.brakelight

/** Результат команды актуатору. Исключения контроллер тоже ловит и считает сбоем. */
sealed interface ActuatorResult {
    object Ok : ActuatorResult
    /** Актуатор не ответил в срок (реальная реализация обязана сама ограничивать ожидание). */
    object Timeout : ActuatorResult
    data class Failed(val reason: String) : ActuatorResult
}

/**
 * Стоп-сигналы при рекуперации (docs/BRAKE-LIGHTS.md, 2.3 и 5.2).
 *
 * Контракт: актуатор может только ЗАПРОСИТЬ лампу (`set(true)`, повтор продлевает запрос)
 * или ОТПУСТИТЬ запрос (`set(false)`, идемпотентно). Погасить штатный стоп он не может.
 *
 * В сборке нет ни одной реализации, которая пишет в машину: реального актуатора нет,
 * ID для записи не найден (раздел 2). Есть только [UnavailableActuator] (по умолчанию)
 * и [DryRunActuator].
 */
interface BrakeLightActuator {
    /** Короткое имя для журнала и UI. */
    val id: String

    /** false — контроллер не вызывает [set] вообще и остаётся в FAULT «недоступно». */
    val isAvailable: Boolean

    /** true — команда реально уходит в машину. Для dry-run и недоступного — false. */
    val isReal: Boolean

    /**
     * Есть ли независимый источник обратной связи «лампы горят» (п. 2.3.3).
     * Реальный актуатор без обратной связи контроллер считает недоступным.
     */
    val hasFeedback: Boolean

    /** Запросить лампу (true) или отпустить запрос (false). */
    fun set(on: Boolean): ActuatorResult

    /**
     * Обратная связь: true/false — лампы горят/не горят по сигналу машины,
     * null — источника нет или данные устарели. Это НЕ readback команды EvoDeck.
     */
    val feedback: Boolean?
}

/**
 * По умолчанию. Актуатор не найден и не подтверждён на машине: [set] никогда не вызывается
 * контроллером, а если вызвать вручную — ничего не делает и возвращает Failed.
 */
class UnavailableActuator(
    /** Причина уточняется, когда прочитана таблица свойств этой машины ([StopLampCommand]). */
    private val why: () -> String = { StopLampCommand.BASE }
) : BrakeLightActuator {
    val reason: String get() = why()
    override val id = "unavailable"
    override val isAvailable = false
    override val isReal = false
    override val hasFeedback = false
    override fun set(on: Boolean): ActuatorResult = ActuatorResult.Failed(reason)
    override val feedback: Boolean? get() = null
}

/**
 * Проверка логики без ламп: запоминает, что контроллер «попросил бы», и больше ничего.
 * Ни CarProperty, ни адаптера, ни ADB — только поле в памяти.
 */
class DryRunActuator : BrakeLightActuator {
    override val id = "dry-run"
    override val isAvailable = true
    override val isReal = false
    override val hasFeedback = false

    /** Что запросил бы контроллер (в машине ничего не меняется). */
    @Volatile var wouldLight: Boolean = false
        private set

    @Volatile var calls: Int = 0
        private set

    override fun set(on: Boolean): ActuatorResult {
        wouldLight = on
        calls++
        return ActuatorResult.Ok
    }

    override val feedback: Boolean? get() = null
}
