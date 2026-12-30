package com.evolute.evodeck.core.units

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * Единицы измерения интерфейса. Метрическая — км, °C, кВт·ч/100 км;
 * имперская — мили, °F, мили/кВт·ч. Выбор хранится в SharedPreferences
 * `units`, по умолчанию метрическая.
 *
 * Все преобразования — чистые функции (тестируются без Android), чтение и
 * запись настройки — [Units.mode] и [Units.set].
 */

/** Режим единиц. [id] — значение в SharedPreferences. */
enum class UnitsMode(val id: String, val label: String) {
    METRIC("metric", "Метрическая"),
    IMPERIAL("imperial", "Имперская");

    companion object {
        /** Неизвестное значение (старый формат, мусор) — метрическая. */
        fun parse(raw: String?): UnitsMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: METRIC
    }
}

object Units {

    const val PREFS = "units"
    private const val KEY = "mode"

    /** 1 миля = 1,609344 км (международная). */
    const val KM_PER_MILE = 1.609344

    /** 100 км в милях — для пересчёта расхода в мили/кВт·ч. */
    private val MILES_PER_100_KM = 100.0 / KM_PER_MILE

    private val _mode = MutableStateFlow(UnitsMode.METRIC)
    /** Текущий выбор для UI; обновляется [mode] и [set]. */
    val modeFlow: StateFlow<UnitsMode> = _mode

    /** Прочитать настройку из SharedPreferences (по умолчанию — метрическая). */
    fun mode(ctx: Context): UnitsMode {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val m = UnitsMode.parse(p.getString(KEY, null))
        _mode.value = m
        return m
    }

    /** Сохранить настройку и сразу обновить [modeFlow]. */
    fun set(ctx: Context, mode: UnitsMode) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, mode.id).apply()
        _mode.value = mode
    }

    // ------------------------------------------------------------ конверсии

    fun kmToMiles(km: Double): Double = km / KM_PER_MILE

    fun milesToKm(miles: Double): Double = miles * KM_PER_MILE

    fun celsiusToFahrenheit(c: Double): Double = c * 9.0 / 5.0 + 32.0

    fun fahrenheitToCelsius(f: Double): Double = (f - 32.0) * 5.0 / 9.0

    /**
     * кВт·ч/100 км → мили/кВт·ч (чем больше, тем эффективнее).
     * Ноль, отрицательное и NaN — «нет данных» (null).
     */
    fun kwhPer100ToMilesPerKwh(kwhPer100: Double): Double? {
        if (kwhPer100.isNaN() || kwhPer100 <= 0.0) return null
        return MILES_PER_100_KM / kwhPer100
    }

    // ------------------------------------------------------------ отображение

    /**
     * Пробег/запас: «12.3 км» или «7.6 миль». До 100 — один знак после точки,
     * дальше — целые (как на приборке).
     */
    fun distance(km: Double, mode: UnitsMode = UnitsMode.METRIC): String {
        val parts = distanceParts(km, mode)
        return "${parts.value} ${parts.unit}"
    }

    /** Значение и единица отдельно — для крупных цифр в карточках. */
    fun distanceParts(km: Double, mode: UnitsMode = UnitsMode.METRIC): DistanceParts {
        val v = if (mode == UnitsMode.IMPERIAL) kmToMiles(km) else km
        val unit = if (mode == UnitsMode.IMPERIAL) "миль" else "км"
        val text = if (abs(v) < 100.0) {
            String.format(Locale.ROOT, "%.1f", v)
        } else {
            String.format(Locale.ROOT, "%.0f", v)
        }
        return DistanceParts(text, unit)
    }

    /** Температура: «21.5 °C» или «70.7 °F». */
    fun temp(c: Double, mode: UnitsMode = UnitsMode.METRIC): String {
        val v = if (mode == UnitsMode.IMPERIAL) celsiusToFahrenheit(c) else c
        val unit = if (mode == UnitsMode.IMPERIAL) "°F" else "°C"
        return "${String.format(Locale.ROOT, "%.1f", v)} $unit"
    }

    /** Расход: «18.4 кВт·ч/100 км» или «3.38 миль/кВт·ч». Нет данных — «—». */
    fun consumption(kwhPer100: Double, mode: UnitsMode = UnitsMode.METRIC): String {
        if (kwhPer100.isNaN() || kwhPer100 <= 0.0) return "—"
        if (mode == UnitsMode.IMPERIAL) {
            val mi = kwhPer100ToMilesPerKwh(kwhPer100) ?: return "—"
            return "${String.format(Locale.ROOT, "%.2f", mi)} миль/кВт·ч"
        }
        return "${String.format(Locale.ROOT, "%.1f", kwhPer100)} кВт·ч/100 км"
    }

    /** Скорость: «100 км/ч» или «62 миль/ч». */
    fun speed(kmh: Int, mode: UnitsMode = UnitsMode.METRIC): String =
        if (mode == UnitsMode.IMPERIAL) {
            "${(kmh / KM_PER_MILE).roundToInt()} миль/ч"
        } else {
            "$kmh км/ч"
        }

    /** Разобранное на части значение расстояния для крупной цифры. */
    data class DistanceParts(val value: String, val unit: String)
}
