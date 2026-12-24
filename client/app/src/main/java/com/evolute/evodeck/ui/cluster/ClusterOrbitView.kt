package com.evolute.evodeck.ui.cluster

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Спокойная «орбитальная» анимация внутри карточек приборки.
 *
 * Чистая логика (без Android) — для unit-тестов: прогресс, тон, угол, фаза, частота кадров.
 * Цвета — Int (View не зависит от Compose): базовые = EvoTheme/«Космос», в теме — [OrbitPalette].
 *
 * Что движется: только маленькая «луна» на тонкой орбите (период 32–40 с).
 * Значение (дуга и планета на её конце) не анимируется: оно меняется только при новых данных,
 * поэтому движение никогда не выглядит как изменение показаний.
 */
object ClusterOrbit {
    // Базовая палитра (EvoTheme, «Космос»). Тема приборки переводит её в свои роли:
    // орбита — ClusterSkin.kindColor (remap этих значений), шкала/тело — OrbitPalette.of(skin).
    const val COLOR_ACCENT = 0xFF8EA6FF.toInt() // EvoAccent
    const val COLOR_ACCENT2 = 0xFFB79CFF.toInt() // EvoAccent2
    const val COLOR_COOL = 0xFF7FD7FF.toInt()   // «холодный» (вольтаж, климат)
    const val COLOR_OK = 0xFF62E6B0.toInt()     // EvoOk
    const val COLOR_WARN = 0xFFFFC57A.toInt()   // EvoWarn
    const val COLOR_MUTED = 0xFF8E9ABF.toInt()  // EvoMuted
    const val COLOR_LINE = 0xFF252E4E.toInt()   // EvoLine
    const val COLOR_BODY_LIGHT = 0xFF161D38.toInt() // EvoCard2
    const val COLOR_BODY_DARK = 0xFF0B0F1E.toInt()  // низ стекла карточки

    /** Период оборота луны вокруг значка (BATTERY, TEMP, COOLANT, RPM). */
    const val PERIOD_ICON_MS = 32_000L
    /** Период тонкой орбиты вокруг времени. */
    const val PERIOD_HALO_MS = 40_000L

    /** Не чаще 30 кадров в секунду (34 мс > 1000/30). */
    const val MIN_FRAME_MS = 34L
    /** Реже 10 кадров в секунду не опускаемся, иначе шаг луны заметен глазу. */
    const val MAX_FRAME_MS = 100L
    /** Сдвиг луны за кадр, px: меньше не видно, поэтому чаще кадры не нужны. */
    const val STEP_PX = 0.5f

    /** Положение луны без движения (reduced motion): справа снизу, перед значком. */
    const val STATIC_PHASE = 0.12f
    /** Дуга прогресса начинается сверху (12 часов) и идёт по часовой стрелке. */
    const val START_DEG = -90f

    /** Шкалы: без «ложной точности» — обороты шагом 500, остальное как есть. */
    const val TEMP_MIN = -20.0
    const val TEMP_MAX = 60.0
    const val COOLANT_MIN = 0.0
    const val COOLANT_MAX = 120.0
    const val COOLANT_WARN = 105.0
    const val RPM_MAX = 6000.0
    const val RPM_STEPS = 12
    const val SOC_LOW = 15.0

    enum class Style { ICON, HALO }
    enum class Tone { ACCENT, OK, WARN, MUTED }

    /** Значение индикатора: [progress] 0..1 или null («нет данных», только кольцо). */
    data class Gauge(val progress: Float?, val tone: Tone)

    val NO_DATA = Gauge(null, Tone.MUTED)

    /**
     * Какие виджеты получают орбиту; остальные карточки не меняются.
     * FUEL и RANGE — тонкая линия по контуру (как у времени), анимация по умолчанию выключена.
     */
    fun styleFor(kind: ClusterWidget.Kind): Style? = when (kind) {
        ClusterWidget.Kind.CLOCK, ClusterWidget.Kind.FUEL, ClusterWidget.Kind.RANGE -> Style.HALO
        ClusterWidget.Kind.BATTERY, ClusterWidget.Kind.TEMP,
        ClusterWidget.Kind.COOLANT, ClusterWidget.Kind.RPM -> Style.ICON
        else -> null
    }

    /** Цвет точки типа данных и орбиты — один для :cluster и Compose-превью. */
    fun kindColor(kind: ClusterWidget.Kind): Int = when (kind) {
        ClusterWidget.Kind.CLOCK, ClusterWidget.Kind.SPEED -> COLOR_ACCENT
        ClusterWidget.Kind.POWER, ClusterWidget.Kind.CONSUMPTION,
        ClusterWidget.Kind.RPM, ClusterWidget.Kind.FUEL,
        ClusterWidget.Kind.ENERGY -> COLOR_ACCENT2
        ClusterWidget.Kind.BATTERY, ClusterWidget.Kind.RANGE, ClusterWidget.Kind.GEAR -> COLOR_OK
        ClusterWidget.Kind.TEMP, ClusterWidget.Kind.COOLANT -> COLOR_WARN
        ClusterWidget.Kind.VOLTAGE, ClusterWidget.Kind.CLIMATE -> COLOR_COOL
        ClusterWidget.Kind.BRAKE, ClusterWidget.Kind.DOORS, ClusterWidget.Kind.CAMERA -> COLOR_MUTED
        ClusterWidget.Kind.MEDIA -> COLOR_ACCENT2 // медиа — «фиолетовая» карточка
    }

    fun periodMs(style: Style): Long = if (style == Style.HALO) PERIOD_HALO_MS else PERIOD_ICON_MS

    /** Разные виджеты в разной фазе, чтобы луны не двигались строем. */
    fun phaseOffsetMs(kind: ClusterWidget.Kind): Long = kind.ordinal * 4_700L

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
     * ([com.evolute.evodeck.core.EngineRpmCard]). Нет данных и «0?» — только кольцо, «выкл» —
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

    fun sweepDeg(progress: Float): Float = progress.coerceIn(0f, 1f) * 360f

    /** Угол планеты-маркера (конец дуги), градусы в системе Canvas. */
    fun endAngleDeg(progress: Float): Float = START_DEG + sweepDeg(progress)

    /** Фаза луны 0..1 по монотонным часам. */
    fun phase(nowMs: Long, periodMs: Long, offsetMs: Long = 0L): Float {
        if (periodMs <= 0) return 0f
        val t = Math.floorMod(nowMs + offsetMs, periodMs)
        return t.toFloat() / periodMs
    }

    /** Угол луны на эллипсе, радианы. */
    fun moonAngleRad(phase: Float): Double = phase.toDouble() * 2.0 * PI

    /** Луна за значком (верхняя половина эллипса) — рисуется раньше и тусклее. */
    fun isBehind(phase: Float): Boolean = sin(moonAngleRad(phase)) < 0.0

    /**
     * Интервал кадров: луна сдвигается не меньше чем на [STEP_PX], но не чаще 30 fps
     * и не реже 10 fps. Маленькие значки получают ~13 fps — CPU почти не тратится.
     */
    fun frameIntervalMs(radiusPx: Float, periodMs: Long): Long {
        if (radiusPx <= 0f || periodMs <= 0) return MAX_FRAME_MS
        val pathPx = 2.0 * PI * radiusPx
        val ms = STEP_PX * periodMs / pathPx
        return ms.toLong().coerceIn(MIN_FRAME_MS, MAX_FRAME_MS)
    }

    /** Большая полуось орбиты для данного размера — для расчёта частоты кадров. */
    fun orbitRadiusPx(style: Style, w: Float, h: Float): Float = when (style) {
        Style.ICON -> min(w, h) * ICON_ORBIT_RX
        Style.HALO -> (w / 2f - haloInset(h)).coerceAtLeast(0f)
    }

    internal const val ICON_ORBIT_RX = 0.39f
    internal fun haloInset(h: Float): Float = maxOf(3f, h * 0.07f)

    /**
     * Точка на скруглённом контуре (отступ [i], радиус [r]) для фазы 0..1: по часовой стрелке от начала верхней
     * стороны, скорость постоянная.
     */
    internal fun haloPoint(phase: Float, w: Float, h: Float, i: Float, r: Float): Pair<Float, Float> {
        val a = w - 2 * (i + r)
        val b = h - 2 * (i + r)
        val q = (PI * r / 2).toFloat()
        var d = (phase - kotlin.math.floor(phase)) * 2 * (a + b + 2 * q)
        fun arc(cx: Float, cy: Float, startDeg: Double): Pair<Float, Float> {
            val t = Math.toRadians(startDeg + 90.0 * d / q)
            return cx + r * cos(t).toFloat() to cy + r * sin(t).toFloat()
        }
        if (d < a) return i + r + d to i
        d -= a
        if (d < q) return arc(w - i - r, i + r, -90.0)
        d -= q
        if (d < b) return w - i to i + r + d
        d -= b
        if (d < q) return arc(w - i - r, h - i - r, 0.0)
        d -= q
        if (d < a) return w - i - r - d to h - i
        d -= a
        if (d < q) return arc(i + r, h - i - r, 90.0)
        d -= q
        if (d < b) return i to h - i - r - d
        d -= b
        return arc(i + r, i + r, 180.0)
    }

    /** Краска под градиент тела: альфа Paint умножается на шейдер, поэтому всегда непрозрачна. */
    internal fun bodyFill(p: OrbitPalette): Int = withAlpha(p.bodyDark, 0xFF)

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

    internal fun lighten(color: Int, f: Float): Int {
        fun ch(shift: Int): Int {
            val c = (color shr shift) and 0xFF
            return (c + (255 - c) * f).toInt().coerceIn(0, 255)
        }
        return (color and 0xFF000000.toInt()) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** На ГУ системная анимация выключена; движением управляет флаг animated у виджета. */
    fun motionEnabled(): Boolean = true
}

/**
 * Палитра орбиты из темы приборки [ClusterSkin]: тона шкалы, кольцо-шкала и тело «планеты».
 * Цвет самой орбиты/луны приходит отдельно (акцент типа данных, [ClusterSkin.kindColor]).
 *
 * [DEFAULT] — прежние цвета EvoTheme 1:1; «Космос» ([ClusterSkin.COSMOS]) даёт ровно его,
 * поэтому вид по умолчанию не меняется. Чистая модель — покрыта JVM-тестом.
 */
data class OrbitPalette(
    val accent: Int,
    val ok: Int,
    val warn: Int,
    val muted: Int,
    /** Кольцо-шкала под дугой прогресса. */
    val line: Int,
    /** Тело планеты: блик сверху-слева → низ; [bodyDark] также ободок маркера. */
    val bodyLight: Int,
    val bodyDark: Int
) {
    fun color(tone: ClusterOrbit.Tone): Int = when (tone) {
        ClusterOrbit.Tone.ACCENT -> accent
        ClusterOrbit.Tone.OK -> ok
        ClusterOrbit.Tone.WARN -> warn
        ClusterOrbit.Tone.MUTED -> muted
    }

    companion object {
        val DEFAULT = OrbitPalette(
            accent = ClusterOrbit.COLOR_ACCENT,
            ok = ClusterOrbit.COLOR_OK,
            warn = ClusterOrbit.COLOR_WARN,
            muted = ClusterOrbit.COLOR_MUTED,
            line = ClusterOrbit.COLOR_LINE,
            bodyLight = ClusterOrbit.COLOR_BODY_LIGHT,
            bodyDark = ClusterOrbit.COLOR_BODY_DARK
        )

        /** Доля контура темы в кольце-шкале поверх низа стекла (≈ как EvoLine у «Космоса»). */
        internal const val LINE_MIX = 0.16f

        /**
         * Палитра темы. Тона — роли темы (ok/warn у всех тем остаются зелёным/янтарным),
         * тело — непрозрачное стекло карточки, кольцо — контур, приглушённый к низу стекла.
         */
        fun of(s: ClusterSkin): OrbitPalette {
            if (s.id == ClusterSkin.DEFAULT_ID) return DEFAULT
            val top = ClusterOrbit.withAlpha(s.cardTop, 0xFF)
            val bottom = ClusterOrbit.withAlpha(s.cardBottom, 0xFF)
            return OrbitPalette(
                accent = s.accent,
                ok = s.ok,
                warn = s.warn,
                muted = s.muted,
                line = ClusterOrbit.mix(bottom, s.outline, LINE_MIX),
                bodyLight = top,
                bodyDark = bottom
            )
        }
    }
}

/**
 * Отрисовка орбиты. Общая для native-слоя (:cluster) и Compose-превью.
 * Без свечения: тонкие линии, заливка планет с мягким бликом (объём, а не glow).
 *
 * ICON — квадратный значок: тело «планеты» с кольцом-шкалой, дуга прогресса,
 *        маркер на конце дуги и наклонная орбита с луной (задняя половина — за телом).
 * HALO — тонкая линия по контуру карточки с луной, в поле между рамкой и текстом.
 */
class ClusterOrbitPainter {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val oval = RectF()

    // Шейдеры кэшируются по размеру/цвету: в кадре нет аллокаций.
    private var bodyShader: Shader? = null
    private var bodyKey = 0f
    private var bodyPalette: OrbitPalette? = null
    private var markerShader: Shader? = null
    private var markerKey = 0L

    /** [palette] — цвета темы ([OrbitPalette.of]); по умолчанию прежние цвета EvoTheme. */
    fun draw(
        c: Canvas,
        w: Float,
        h: Float,
        style: ClusterOrbit.Style,
        phase: Float,
        gauge: ClusterOrbit.Gauge?,
        orbitColor: Int,
        palette: OrbitPalette = OrbitPalette.DEFAULT
    ) {
        if (w <= 0f || h <= 0f) return
        when (style) {
            ClusterOrbit.Style.ICON -> drawIcon(c, w, h, phase, gauge ?: ClusterOrbit.NO_DATA, orbitColor, palette)
            ClusterOrbit.Style.HALO -> drawHalo(c, w, h, phase, orbitColor)
        }
    }

    private fun drawIcon(
        c: Canvas, w: Float, h: Float, phase: Float, gauge: ClusterOrbit.Gauge, orbitColor: Int,
        pal: OrbitPalette
    ) {
        val s = min(w, h)
        val cx = w / 2f
        val cy = h / 2f
        val rx = s * ClusterOrbit.ICON_ORBIT_RX
        val ry = rx * 0.34f
        val tilt = -20f
        val rg = s * 0.29f
        val sw = maxOf(1.5f, s * 0.055f)
        val moonR = maxOf(1.5f, s * 0.035f)
        val behind = ClusterOrbit.isBehind(phase)
        val a = ClusterOrbit.moonAngleRad(phase)
        val mx = cx + rx * cos(a).toFloat()
        val my = cy + ry * sin(a).toFloat()
        oval.set(cx - rx, cy - ry, cx + rx, cy + ry)

        // 1. Задняя половина орбиты и луна за телом.
        c.save()
        c.rotate(tilt, cx, cy)
        stroke.strokeWidth = maxOf(1f, s * 0.014f)
        stroke.color = ClusterOrbit.withAlpha(orbitColor, 0x33)
        c.drawArc(oval, 180f, 180f, false, stroke)
        if (behind) {
            fill.shader = null
            fill.color = ClusterOrbit.withAlpha(orbitColor, 0x73)
            c.drawCircle(mx, my, moonR * 0.85f, fill)
        }
        c.restore()

        // 2. Тело планеты (перекрывает заднюю часть орбиты) и кольцо-шкала.
        val bodyR = rg + sw / 2f
        if (bodyShader == null || bodyKey != bodyR || bodyPalette != pal) {
            bodyShader = RadialGradient(
                cx - bodyR * 0.35f, cy - bodyR * 0.4f, bodyR * 1.5f,
                pal.bodyLight, pal.bodyDark, Shader.TileMode.CLAMP
            )
            bodyKey = bodyR
            bodyPalette = pal
        }
        // От луны в fill оставалась альфа 0x73/0xD9, и тело просвечивало (по-разному в двух фазах).
        fill.color = ClusterOrbit.bodyFill(pal)
        fill.shader = bodyShader
        c.drawCircle(cx, cy, bodyR, fill)
        fill.shader = null

        val tone = pal.color(gauge.tone)
        stroke.strokeWidth = sw
        stroke.color = pal.line
        c.drawCircle(cx, cy, rg, stroke)

        val p = gauge.progress
        if (p != null) {
            val sweep = ClusterOrbit.sweepDeg(p)
            if (sweep > 0f) {
                stroke.color = if (gauge.tone == ClusterOrbit.Tone.MUTED) {
                    ClusterOrbit.withAlpha(tone, 0x80)
                } else ClusterOrbit.withAlpha(tone, 0xE6)
                oval.set(cx - rg, cy - rg, cx + rg, cy + rg)
                c.drawArc(oval, ClusterOrbit.START_DEG, sweep, false, stroke)
            }
            // Планета-маркер на конце дуги, с тёмным ободком, чтобы отделить от дуги.
            val end = Math.toRadians(ClusterOrbit.endAngleDeg(p).toDouble())
            val px = cx + rg * cos(end).toFloat()
            val py = cy + rg * sin(end).toFloat()
            val pr = maxOf(2.5f, s * 0.075f)
            val key = (tone.toLong() shl 32) or java.lang.Float.floatToIntBits(pr).toLong()
            if (markerShader == null || markerKey != key) {
                markerShader = RadialGradient(
                    -pr * 0.35f, -pr * 0.4f, pr * 1.6f,
                    ClusterOrbit.lighten(tone, 0.55f), tone, Shader.TileMode.CLAMP
                )
                markerKey = key
            }
            fill.color = pal.bodyDark
            c.drawCircle(px, py, pr + maxOf(1f, s * 0.025f), fill)
            c.save()
            c.translate(px, py)
            fill.shader = markerShader
            if (gauge.tone == ClusterOrbit.Tone.MUTED) fill.alpha = 0x99
            c.drawCircle(0f, 0f, pr, fill)
            fill.shader = null
            fill.alpha = 0xFF
            c.restore()
        }

        // 3. Передняя половина орбиты (поверх тела, как кольцо) и луна перед телом.
        oval.set(cx - rx, cy - ry, cx + rx, cy + ry)
        c.save()
        c.rotate(tilt, cx, cy)
        stroke.strokeWidth = maxOf(1f, s * 0.014f)
        stroke.color = ClusterOrbit.withAlpha(orbitColor, 0x66)
        c.drawArc(oval, 0f, 180f, false, stroke)
        if (!behind) {
            fill.color = ClusterOrbit.withAlpha(orbitColor, 0xD9)
            c.drawCircle(mx, my, moonR, fill)
        }
        c.restore()
    }

    /** Орбита — скруглённый контур внутри рамки, в поле карточки: текст она не пересекает. */
    private fun drawHalo(c: Canvas, w: Float, h: Float, phase: Float, orbitColor: Int) {
        val i = ClusterCardStyle.HALO_INSET
        val r = ClusterCardStyle.RADIUS - i
        if (w <= 2 * (i + r) || h <= 2 * (i + r)) return
        oval.set(i, i, w - i, h - i)
        stroke.strokeWidth = 1f
        stroke.color = ClusterOrbit.withAlpha(orbitColor, 0x2E)
        c.drawRoundRect(oval, r, r, stroke)
        val (mx, my) = ClusterOrbit.haloPoint(phase, w, h, i, r)
        fill.shader = null
        fill.color = ClusterOrbit.withAlpha(orbitColor, if (ClusterOrbit.isBehind(phase)) 0x80 else 0xCC)
        c.drawCircle(mx, my, 2f, fill)
    }
}

/**
 * Native-вид для карточки в окне приборки (процесс :cluster). Новых окон не создаёт:
 * живёт внутри карточки виджета и не выходит за её прямоугольник.
 *
 * Кадры — через Choreographer ([postOnAnimationDelayed]), не чаще 30 fps, обычно ~13 fps
 * для значка. Цикл останавливается, когда вид откреплён/невидим или анимации
 * отключены в системе (ANIMATOR_DURATION_SCALE = 0) — тогда рисуется статичный кадр.
 *
 * [animated] = false (флаг виджета в редакторе) — тот же вид, статичный кадр;
 * Choreographer не используется вовсе, перерисовка только при смене значения.
 */
class ClusterOrbitView(
    context: Context,
    val style: ClusterOrbit.Style,
    private val orbitColor: Int,
    private val phaseOffsetMs: Long = 0L,
    private val animated: Boolean = true,
    /** Цвета темы слоя: передавать [OrbitPalette.of] (текущий скин); дефолт — «Космос». */
    private val palette: OrbitPalette = OrbitPalette.DEFAULT
) : View(context) {

    private val painter = ClusterOrbitPainter()
    private val period = ClusterOrbit.periodMs(style)
    private var frameMs = ClusterOrbit.MAX_FRAME_MS
    private var attached = false
    private var visibleNow = false
    private var running = false

    private val tick = Runnable { onTick() }

    /** Значение шкалы; ставится раз в секунду из updateFromVehicle. */
    var gauge: ClusterOrbit.Gauge? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
            // Заодно проверяем, не включили ли анимацию обратно в настройках.
            updateLoop()
        }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        frameMs = ClusterOrbit.frameIntervalMs(
            ClusterOrbit.orbitRadiusPx(style, w.toFloat(), h.toFloat()), period
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        updateLoop()
    }

    override fun onDetachedFromWindow() {
        attached = false
        updateLoop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visibleNow = isVisible
        updateLoop()
    }

    private fun updateLoop() {
        val want = animated && attached && visibleNow && ClusterOrbit.motionEnabled()
        if (want && !running) {
            running = true
            postOnAnimation(tick)
        } else if (!want && running) {
            running = false
            removeCallbacks(tick)
            invalidate() // статичный кадр
        }
    }

    private fun onTick() {
        if (!running) return
        if (!ClusterOrbit.motionEnabled()) {
            running = false
            invalidate()
            return
        }
        invalidate()
        postOnAnimationDelayed(tick, frameMs)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val phase = if (running) {
            ClusterOrbit.phase(SystemClock.uptimeMillis(), period, phaseOffsetMs)
        } else ClusterOrbit.STATIC_PHASE
        painter.draw(canvas, width.toFloat(), height.toFloat(), style, phase, gauge, orbitColor, palette)
    }
}
