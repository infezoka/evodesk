package com.evolute.evodeck.ui.cluster

import kotlin.math.roundToInt

/**
 * Шкалы, тона и цвета значков приборки. Чистая логика без Android; рисует [ClusterGlyphPainter].
 * Цвета — Int: слой приборки не зависит от Compose. Базовые = EvoTheme/«Космос», в теме — [ClusterPalette].
 */
object ClusterGauge {
    // Базовая палитра (EvoTheme, «Космос»). Тема приборки переводит её в свои роли: ClusterSkin.remap.
    const val COLOR_ACCENT = 0xFF8EA6FF.toInt() // EvoAccent
    const val COLOR_ACCENT2 = 0xFFB79CFF.toInt() // EvoAccent2
    const val COLOR_COOL = 0xFF7FD7FF.toInt()   // «холодный» (вольтаж, климат)
    const val COLOR_OK = 0xFF62E6B0.toInt()     // EvoOk
    const val COLOR_WARN = 0xFFFFC57A.toInt()   // EvoWarn
    const val COLOR_MUTED = 0xFF8E9ABF.toInt()  // EvoMuted
    const val COLOR_LINE = 0xFF252E4E.toInt()   // EvoLine
    const val COLOR_BODY_LIGHT = 0xFF161D38.toInt() // EvoCard2
    const val COLOR_BODY_DARK = 0xFF0B0F1E.toInt()  // низ стекла карточки

    /** Шкалы: без «ложной точности» — обороты шагом 500, остальное как есть. */
    const val TEMP_MIN = -20.0
    const val TEMP_MAX = 60.0
    const val COOLANT_MIN = 0.0
    const val COOLANT_MAX = 120.0
    const val COOLANT_WARN = 105.0
    const val RPM_MAX = 6000.0
    const val RPM_STEPS = 12
    const val SOC_LOW = 15.0

    enum class Tone { ACCENT, OK, WARN, MUTED }

    /** Значение индикатора: [progress] 0..1 или null («нет данных»). */
    data class Gauge(val progress: Float?, val tone: Tone)

    val NO_DATA = Gauge(null, Tone.MUTED)

    /** Цвет типа данных — один для :cluster и Compose-превью. */
    fun kindColor(kind: ClusterWidget.Kind): Int = when (kind) {
        ClusterWidget.Kind.CLOCK, ClusterWidget.Kind.SPEED -> COLOR_ACCENT
        ClusterWidget.Kind.POWER, ClusterWidget.Kind.CONSUMPTION,
        ClusterWidget.Kind.RPM, ClusterWidget.Kind.TACHO, ClusterWidget.Kind.FUEL,
        ClusterWidget.Kind.ENERGY -> COLOR_ACCENT2
        ClusterWidget.Kind.BATTERY, ClusterWidget.Kind.RANGE, ClusterWidget.Kind.GEAR -> COLOR_OK
        ClusterWidget.Kind.TEMP, ClusterWidget.Kind.COOLANT -> COLOR_WARN
        ClusterWidget.Kind.VOLTAGE, ClusterWidget.Kind.CLIMATE -> COLOR_COOL
        ClusterWidget.Kind.BRAKE, ClusterWidget.Kind.DOORS, ClusterWidget.Kind.CAMERA -> COLOR_MUTED
        ClusterWidget.Kind.MEDIA -> COLOR_ACCENT2 // медиа — «фиолетовая» карточка
    }

    /** value в шкале [min, max] → 0..1; steps > 0 — округление до шага; null/NaN → null. */
    fun progress(value: Double?, min: Double, max: Double, steps: Int = 0): Float? {
        if (value == null || value.isNaN() || max <= min) return null
        val p = ((value - min) / (max - min)).coerceIn(0.0, 1.0)
        val q = if (steps > 0) (p * steps).roundToInt().toDouble() / steps else p
        return q.toFloat()
    }

    fun battery(soc: Double?): Gauge {
        val p = progress(soc, 0.0, 100.0) ?: return NO_DATA
        return Gauge(p, if (soc!! < SOC_LOW) Tone.WARN else Tone.OK)
    }

    fun batteryTemp(t: Double?): Gauge {
        val p = progress(t, TEMP_MIN, TEMP_MAX) ?: return NO_DATA
        return Gauge(p, if (t!! < 0.0 || t > 45.0) Tone.WARN else Tone.ACCENT)
    }

    fun coolant(c: Double?): Gauge {
        val p = progress(c, COOLANT_MIN, COOLANT_MAX) ?: return NO_DATA
        return Gauge(p, if (c!! >= COOLANT_WARN) Tone.WARN else Tone.ACCENT)
    }

    /**
     * [rpm] — `engineRpm`, [proven] — его признак: состояние то же, что у текста карточки
     * ([com.evolute.evodeck.core.EngineRpmCard]). Нет данных и «0?» — без шкалы, «выкл» —
     * «покой» (0, приглушено), работа — грубыми шагами.
     */
    fun rpm(rpm: Double?, proven: Boolean? = null): Gauge =
        when (com.evolute.evodeck.core.EngineRpmCard.state(rpm, proven)) {
            com.evolute.evodeck.core.EngineRpmCard.State.NO_DATA,
            com.evolute.evodeck.core.EngineRpmCard.State.UNPROVEN -> NO_DATA
            com.evolute.evodeck.core.EngineRpmCard.State.OFF -> Gauge(0f, Tone.MUTED)
            com.evolute.evodeck.core.EngineRpmCard.State.ON -> Gauge(progress(rpm, 0.0, RPM_MAX, RPM_STEPS), Tone.ACCENT)
        }

    /** Индикатор по виду виджета; null — у вида нет шкалы (CLOCK и прочие). */
    fun gauge(
        kind: ClusterWidget.Kind,
        soc: Double?,
        batteryTemp: Double?,
        coolant: Double?,
        rpm: Double?,
        rpmProven: Boolean? = null
    ): Gauge? = when (kind) {
        ClusterWidget.Kind.BATTERY -> this.battery(soc)
        ClusterWidget.Kind.TEMP -> this.batteryTemp(batteryTemp)
        ClusterWidget.Kind.COOLANT -> this.coolant(coolant)
        ClusterWidget.Kind.RPM -> this.rpm(rpm, rpmProven)
        else -> null
    }

    fun color(tone: Tone): Int = when (tone) {
        Tone.ACCENT -> COLOR_ACCENT
        Tone.OK -> COLOR_OK
        Tone.WARN -> COLOR_WARN
        Tone.MUTED -> COLOR_MUTED
    }

    internal fun withAlpha(color: Int, a: Int): Int = (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

    /** Смешение RGB: f = 0 → [a], f = 1 → [b]; результат непрозрачный. */
    internal fun mix(a: Int, b: Int, f: Float): Int {
        val t = f.coerceIn(0f, 1f)
        fun ch(shift: Int): Int {
            val x = (a shr shift) and 0xFF
            val y = (b shr shift) and 0xFF
            return (x + (y - x) * t).roundToInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
}

/**
 * Палитра значков и шкал из темы приборки [ClusterSkin].
 * Акцент типа данных приходит отдельно ([ClusterSkin.kindColor]).
 *
 * [DEFAULT] — прежние цвета EvoTheme 1:1; «Космос» ([ClusterSkin.COSMOS]) даёт ровно его,
 * поэтому вид по умолчанию не меняется. Чистая модель — покрыта JVM-тестом.
 */
data class ClusterPalette(
    val accent: Int,
    val ok: Int,
    val warn: Int,
    val muted: Int,
    /** Дорожка под полосой топлива. */
    val line: Int,
    /** Непрозрачное стекло карточки: верх и низ; [bodyDark] — вырезы в силуэтах. */
    val bodyLight: Int,
    val bodyDark: Int
) {
    fun color(tone: ClusterGauge.Tone): Int = when (tone) {
        ClusterGauge.Tone.ACCENT -> accent
        ClusterGauge.Tone.OK -> ok
        ClusterGauge.Tone.WARN -> warn
        ClusterGauge.Tone.MUTED -> muted
    }

    companion object {
        val DEFAULT = ClusterPalette(
            accent = ClusterGauge.COLOR_ACCENT,
            ok = ClusterGauge.COLOR_OK,
            warn = ClusterGauge.COLOR_WARN,
            muted = ClusterGauge.COLOR_MUTED,
            line = ClusterGauge.COLOR_LINE,
            bodyLight = ClusterGauge.COLOR_BODY_LIGHT,
            bodyDark = ClusterGauge.COLOR_BODY_DARK
        )

        /** Доля контура темы в дорожке поверх низа стекла (≈ как EvoLine у «Космоса»). */
        internal const val LINE_MIX = 0.16f

        /**
         * Палитра темы. Тона — роли темы (ok/warn у всех тем остаются зелёным/янтарным),
         * тело — непрозрачное стекло карточки, дорожка — контур, приглушённый к низу стекла.
         */
        fun of(s: ClusterSkin): ClusterPalette {
            if (s.id == ClusterSkin.DEFAULT_ID) return DEFAULT
            val top = ClusterGauge.withAlpha(s.cardTop, 0xFF)
            val bottom = ClusterGauge.withAlpha(s.cardBottom, 0xFF)
            return ClusterPalette(
                accent = s.accent,
                ok = s.ok,
                warn = s.warn,
                muted = s.muted,
                line = ClusterGauge.mix(bottom, s.outline, LINE_MIX),
                bodyLight = top,
                bodyDark = bottom
            )
        }
    }
}
