package com.evolute.evodeck.core.climate

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Настройка уставки карточки климата: смещение отправки и гистерезис подтверждения.
 *
 * Зачем смещение: у климата F515 есть мёртвая зона, и уставка «22,0» может
 * остаться незамеченной. Смещение [biasC] прибавляется **только к тому, что
 * уходит в HVAC** (`ID_HVAC_TEMP_FL`), а человек на карточке продолжает видеть
 * выбранную им уставку. Это чистая логика, тестируется на JVM.
 *
 * [loopC] — компенсация ошибки датчика салона ([ClimateCalibration.loopCompensationC]). Здесь она не хранится:
 * её подставляет [ClimateSetpoint]. Обе прибавки складываются один раз, в [wire].
 */
data class ClimateTuning(
    /** Прибавка к уставке при отправке, °C: −10,0…+10,0 шаг 0,5 (итог клампится в 17…32). */
    val biasC: Double = 0.0,
    /** Мёртвая зона подтверждения/показа уставки, °C: одна из [DEADBANDS_C]. */
    val deadbandC: Double = DEFAULT_DEADBAND_C,
    /** Компенсация ошибки датчика, °C; 0 — выключена. */
    val loopC: Double = 0.0,
    /** Почему [loopC] такая — для подписи и журнала. */
    val loopReason: LoopCompensation.Reason = LoopCompensation.Reason.OFF,
    /** Последняя отправленная уставка и компенсация внутри неё ([ClimateLive]); null — неизвестно. */
    val sentWireC: Double? = null,
    val sentLoopC: Double = 0.0
) {
    /** Полный сдвиг между выбранной уставкой и тем, что уходит в HVAC. */
    val shiftC: Double get() = biasC + loopC

    /** Нужное значение вне 17…32: машина получит только границу. */
    fun limited(target: Double): Boolean = !ClimateMath.inRange(target + shiftC)

    /**
     * Что реально уйдёт в HVAC для выбранной человеком уставки [target].
     * Результат на сетке 0,5 °C и в пределах 17…32; null — уставки нет.
     */
    fun wire(target: Double?): Double? {
        if (target == null || target.isNaN()) return null
        return ClimateMath.snap((target + shiftC).coerceIn(ClimateLimits.TEMP_MIN, ClimateLimits.TEMP_MAX))
    }

    /**
     * Обратное преобразование: значение из HVAC → то, что человек выбирал. Если в машине стоит уставка, которую
     * отправили мы, вычитается компенсация, ушедшая тогда: иначе смена вентилятора в AUTO меняла бы выбранную цифру.
     */
    fun display(wire: Double): Double {
        val sent = sentWireC != null && abs(sentWireC - ClimateMath.snap(wire)) < 1e-6
        return ClimateMath.snap(
            (wire - biasC - if (sent) sentLoopC else loopC).coerceIn(ClimateLimits.TEMP_MIN, ClimateLimits.TEMP_MAX)
        )
    }

    /**
     * То же, но с учётом показанной уставки [shown]. У границы [wire] необратим: при смещении +2 и выбор 31, и
     * выбор 30 уходят как 32. Если машина держит ровно то, что ушло бы для [shown], уставка не менялась —
     * иначе через 5 с цифра прыгала с 31 на 30.
     */
    fun display(wire: Double, shown: Double?): Double =
        if (shown != null && wire(shown)?.let { abs(it - ClimateMath.snap(wire)) < 1e-6 } == true) shown
        else display(wire)

    /** Подпись смещения для UI: «0,0 °C», «+0,5 °C», «−1,0 °C». */
    val biasLabel: String get() = "%+.1f °C".format(java.util.Locale.ROOT, biasC)

    /** Подпись гистерезиса: «0,5 °C». */
    val deadbandLabel: String get() = "%.1f °C".format(java.util.Locale.ROOT, deadbandC)

    /**
     * Допуск «уставка уже достигнута» для пресетов: как подтверждение в
     * `ClimateTargetSync` — min(мёртвая зона, полшага). Иначе при мёртвой зоне
     * 5–10 °C пресет «22» не отправлялся бы с машины на 30.
     */
    val reachedToleranceC: Double get() = kotlin.math.min(deadbandC, STEP_C / 2)

    fun withBias(next: Double): ClimateTuning =
        copy(biasC = next.coerceIn(MIN_BIAS_C, MAX_BIAS_C)).validated()

    fun withDeadband(next: Double): ClimateTuning = copy(deadbandC = next).validated()

    /** Шаг смещения ±0,5 °C в пределах [MIN_BIAS_C]…[MAX_BIAS_C]. */
    fun stepBias(steps: Int): ClimateTuning =
        withBias(ClimateMath.snap(biasC) + steps * STEP_C)

    fun canStepBias(steps: Int): Boolean {
        val next = ClimateMath.snap(biasC) + steps * STEP_C
        return abs(next.coerceIn(MIN_BIAS_C, MAX_BIAS_C) - climateSnap(biasC)) > 1e-6
    }

    /** Приведение к допустимым значениям: смещение по сетке 0,5, гистерезис — из [DEADBANDS_C]. */
    fun validated(): ClimateTuning = copy(
        biasC = ((biasC / STEP_C).roundToInt().toDouble() * STEP_C).coerceIn(MIN_BIAS_C, MAX_BIAS_C),
        deadbandC = DEADBANDS_C.minByOrNull { abs(it - deadbandC) } ?: DEFAULT_DEADBAND_C,
        loopC = if (loopC.isFinite()) loopC else 0.0
    )

    companion object {
        const val MIN_BIAS_C = -10.0
        const val MAX_BIAS_C = 10.0
        const val STEP_C = 0.5

        /**
         * Допустимые мёртвые зоны. Подтверждение уставки всё равно не шире
         * полшага (см. `ClimateTargetSync.confirmToleranceC`), большие значения
         * только гасят движение показанной цифры при чужом readback.
         */
        val DEADBANDS_C: List<Double> = listOf(0.2, 0.5, 1.0, 2.0, 5.0, 10.0)

        /** По умолчанию 0,5 °C: шире джиттера датчика (0,1–0,2), но не «залипает». */
        const val DEFAULT_DEADBAND_C = 0.5

        fun encode(t: ClimateTuning): String {
            val v = t.validated()
            return "bias=${v.biasC};deadband=${v.deadbandC}"
        }

        fun decode(raw: String?): ClimateTuning {
            val kv = raw.orEmpty().split(';').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
            }.toMap()
            return ClimateTuning(
                biasC = kv["bias"]?.toDoubleOrNull() ?: 0.0,
                deadbandC = kv["deadband"]?.toDoubleOrNull() ?: DEFAULT_DEADBAND_C
            ).validated()
        }
    }

    /** Приватный снап для границ смещения (сетка 0,5 от нуля, не от 17). */
    private fun climateSnap(v: Double): Double =
        ((v / STEP_C).roundToInt().toDouble() * STEP_C)
}

/** Хранилище настройки в SharedPreferences (`evodeck_climate`, как флаг разрешения). */
class ClimateTuningStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(): ClimateTuning = ClimateTuning.decode(prefs.getString(KEY, null))

    fun set(t: ClimateTuning) {
        prefs.edit().putString(KEY, ClimateTuning.encode(t)).apply()
    }

    companion object {
        const val PREFS = "evodeck_climate"
        const val KEY = "climate_tuning"
    }
}

/**
 * Общий runtime настройки: диалог карточки пишет, карточка и `ClimateTargetSync`
 * читают текущее значение через [tuning].
 */
object ClimateTuningRuntime {
    private val _tuning = MutableStateFlow(ClimateTuning())
    val tuning: StateFlow<ClimateTuning> = _tuning

    private var store: ClimateTuningStore? = null

    fun configure(context: Context) {
        val s = ClimateTuningStore(context)
        store = s
        _tuning.value = s.get()
    }

    /** Компенсация датчика живёт в калибровке: здесь её не храним, иначе она прибавилась бы дважды. */
    fun set(t: ClimateTuning) {
        val v = ClimateTuning(t.biasC, t.deadbandC).validated()
        store?.set(v)
        _tuning.value = v
    }
}
