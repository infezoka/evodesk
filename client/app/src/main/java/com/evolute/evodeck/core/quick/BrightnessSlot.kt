package com.evolute.evodeck.core.quick

import kotlin.math.abs
import kotlin.math.roundToInt

/** Итог записи: [percent] — что стоит на самом деле (null — неизвестно), [error] — текст для карточки. */
data class BrightnessWrite(val percent: Int?, val error: String?) {
    companion object {
        /** Сверка записанного с прочитанным: успех только по факту, а не по коду возврата. */
        fun confirm(name: String, target: Int, actual: Int?, tolerance: Int = 0): BrightnessWrite = when {
            actual == null -> BrightnessWrite(target, "$name: отправлено, но не подтверждено")
            abs(actual - target) <= tolerance -> BrightnessWrite(actual, null)
            else -> BrightnessWrite(actual, "$name: не принято, осталось $actual%")
        }
    }
}

/**
 * Состояние одного регулятора яркости (приборка и ГУ — два независимых). Чистая модель:
 * запись идёт одна за раз, во время неё запоминается только последнее выбранное значение,
 * поэтому поздний ответ старой команды не перебивает новый выбор.
 */
data class BrightnessSlot(
    val min: Int = 0,
    val max: Int = 100,
    /** Прочитано с устройства. */
    val actual: Int? = null,
    /** Под пальцем, ещё не отправлено. */
    val draft: Int? = null,
    /** Пишется сейчас. */
    val writing: Int? = null,
    /** Выбрано, пока шла запись. */
    val queued: Int? = null,
    val error: String? = null
) {
    val busy: Boolean get() = writing != null
    val shown: Int? get() = draft ?: queued ?: writing ?: actual

    /** Доля заливки 0..1. */
    val fraction: Float
        get() = shown?.let { ((it - min).toFloat() / (max - min)).coerceIn(0f, 1f) } ?: 0f

    /** Процент под точкой касания. */
    fun percentAt(x: Float, width: Float): Int =
        if (!(width > 0f)) min else if (x.isNaN()) shown ?: min else (min + (x / width).coerceIn(0f, 1f) * (max - min)).roundToInt()

    /** Значение от специальных возможностей; NaN — null, такую команду пропускаем. */
    fun fromProgress(value: Float): Int? = if (value.isNaN()) null else value.roundToInt().coerceIn(min, max)

    fun read(percent: Int?): BrightnessSlot = if (percent == null) this else copy(actual = percent)

    fun drag(percent: Int): BrightnessSlot = copy(draft = percent.coerceIn(min, max))

    fun cancel(): BrightnessSlot = copy(draft = null)

    /** Палец отпущен. Если запись уже идёт, значение встаёт в очередь (прежнее в ней заменяется). */
    fun commit(percent: Int): BrightnessSlot {
        val p = percent.coerceIn(min, max)
        return if (busy) copy(draft = null, queued = p) else copy(draft = null, writing = p, error = null)
    }

    /** Запись закончилась; следующее значение, если есть, — в [writing]. */
    fun finished(result: BrightnessWrite): BrightnessSlot = copy(
        actual = result.percent ?: actual,
        writing = queued,
        queued = null,
        error = if (queued != null) null else result.error
    )
}
