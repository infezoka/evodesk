package com.evolute.evodeck.ui.cluster

import android.graphics.Canvas
import android.graphics.CornerPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader

/** Что показывает индикатор тормоза. */
enum class BrakeLampState { UNKNOWN, IDLE, BRAKE, REGEN }

/** Палитра виджета тормоза из текущего скина приборки. */
class BrakePalette(
    val brake: Int,
    val warn: Int,
    val idle: Int,
    val glassTop: Int,
    val glassBottom: Int,
    val glassLine: Int,
    val body: Int
) {
    companion object {
        /** Старые цвета EvoTheme (для превью и вызовов без скина). */
        val DEFAULT = BrakePalette(
            brake = BrakeLamp.COLOR_BRAKE,
            warn = BrakeLamp.COLOR_WARN,
            idle = BrakeLamp.COLOR_IDLE,
            glassTop = 0xE6121830.toInt(),
            glassBottom = 0xE60B0F1E.toInt(),
            glassLine = 0x66252E4E,
            body = 0xCC0B0F1E.toInt()
        )

        /** Стекло и контур — как у соседних карточек темы, поэтому «Космос» отличается от [DEFAULT]. */
        fun of(s: ClusterSkin): BrakePalette = BrakePalette(
            brake = s.danger,
            warn = s.warn,
            idle = s.muted,
            glassTop = s.cardTop,
            glassBottom = s.cardBottom,
            glassLine = ClusterSkin.withAlpha(s.outline, 0x3D),
            body = ClusterSkin.withAlpha(s.cardBottom, 0xCC)
        )
    }
}

/**
 * Логика и палитра индикатора тормоза/рекуперации. Общая для native-слоя
 * (:cluster) и Compose-превью. Цвета совпадают с EvoTheme, но заданы как Int,
 * чтобы View не зависел от Compose.
 */
object BrakeLamp {
    const val COLOR_BRAKE = 0xFFFF7E9B.toInt() // EvoDanger
    const val COLOR_IDLE = 0xFF8E9ABF.toInt()  // EvoMuted

    /** Тормоз важнее рекуперации: при нажатой педали всегда BRAKE. */
    fun state(fresh: Boolean, brake: Boolean?, regen: Boolean): BrakeLampState = when {
        !fresh -> BrakeLampState.UNKNOWN
        brake == true -> BrakeLampState.BRAKE
        regen -> BrakeLampState.REGEN
        brake == false -> BrakeLampState.IDLE
        else -> BrakeLampState.UNKNOWN
    }

    /** Строки и их смысл — в [BrakeCaption]. */
    fun label(s: BrakeLampState): String = BrakeCaption.label(s)

    /**
     * Педаль нажата — акцент «горят». Рекуперация без стопов — предупреждение, но не красный:
     * красный на значке только для педали. Остальное приглушено. Цвета — из палитры скина.
     */
    fun color(s: BrakeLampState, palette: BrakePalette = BrakePalette.DEFAULT): Int = when (s) {
        BrakeLampState.BRAKE -> palette.brake
        BrakeLampState.REGEN -> palette.warn
        BrakeLampState.IDLE, BrakeLampState.UNKNOWN -> palette.idle
    }

    const val COLOR_WARN = 0xFFFFC57A.toInt()  // EvoWarn

    /**
     * Цвет второй строки: сбой и «не горят» при рекуперации — жёлтым, остальное приглушено.
     * Сбой ПТФ-стопа подписан «ПТФ-стоп: ошибка» (FogBrakeStatus), автостопов — «… сбой».
     * Красным не красим никогда: красный на значке — только педаль тормоза.
     */
    fun noteColor(note: String, palette: BrakePalette = BrakePalette.DEFAULT): Int =
        if (note.contains("сбой") || note.contains("ошибка") || note == BrakeCaption.NOT_LIT) palette.warn
        else withAlpha(palette.idle, 0xCC)

    internal fun withAlpha(color: Int, a: Int): Int = (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

    /** Смешивает цвет с белым (0..1), для мягкого блика сверху фары. */
    internal fun lighten(color: Int, f: Float): Int {
        fun ch(shift: Int): Int {
            val c = (color shr shift) and 0xFF
            return (c + (255 - c) * f).toInt().coerceIn(0, 255)
        }
        return (color and 0xFF000000.toInt()) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
}

/**
 * Значок тормоза: стилизованная корма (силуэт, заднее стекло, бампер, колёса) и две задние фары. Все размеры —
 * доли высоты. Без свечения «неоном»: только заливка с лёгким бликом и тонкий ореол.
 */
class BrakeLampPainter {

    /** Палитра скина; по умолчанию — прежние цвета EvoTheme. */
    var palette: BrakePalette = BrakePalette.DEFAULT

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()
    private val rect = RectF()
    private var cachedGradient: LinearGradient? = null
    private var gradientAccent = 0
    private var gradientY0 = 0f
    private var gradientY1 = 0f
    private var corner: CornerPathEffect? = null
    private var cornerRadius = 0f

    /** Корма в прямоугольнике [iw]×[ih] (пропорция [ClusterCardStyle.artRatio]). Фон и подписи — [ClusterCardPainter]. */
    fun drawIcon(c: Canvas, x0: Float, y0: Float, iw: Float, ih: Float, state: BrakeLampState) =
        drawRear(c, x0, y0, iw, ih, state, BrakeLamp.color(state, palette))

    private fun drawRear(
        c: Canvas, x0: Float, y0: Float, iw: Float, ih: Float,
        state: BrakeLampState, accent: Int
    ) {
        fun x(f: Float) = x0 + f * iw
        fun y(f: Float) = y0 + f * ih

        val unknown = state == BrakeLampState.UNKNOWN
        val body = BrakeLamp.withAlpha(palette.idle, if (unknown) 0x55 else 0xB3)
        val sw = maxOf(1f, ih * 0.045f)
        val corner = CornerPathEffect(ih * 0.08f)

        // Колёса (из-под бампера).
        fill.shader = null
        fill.color = BrakeLamp.withAlpha(palette.idle, if (unknown) 0x33 else 0x66)
        val wr = ih * 0.04f
        rect.set(x(0.09f), y(0.84f), x(0.25f), y(1.0f)); c.drawRoundRect(rect, wr, wr, fill)
        rect.set(x(0.75f), y(0.84f), x(0.91f), y(1.0f)); c.drawRoundRect(rect, wr, wr, fill)

        // Силуэт кормы: крыша, стойки, плечи, борт.
        path.reset()
        path.moveTo(x(0.21f), y(0.04f))
        path.lineTo(x(0.79f), y(0.04f))
        path.lineTo(x(0.91f), y(0.40f))
        path.lineTo(x(0.97f), y(0.46f))
        path.lineTo(x(0.97f), y(0.86f))
        path.lineTo(x(0.03f), y(0.86f))
        path.lineTo(x(0.03f), y(0.46f))
        path.lineTo(x(0.09f), y(0.40f))
        path.close()
        fill.color = palette.body
        fill.pathEffect = corner
        c.drawPath(path, fill)
        stroke.pathEffect = corner
        stroke.strokeWidth = sw
        stroke.color = body
        c.drawPath(path, stroke)

        // Заднее стекло.
        path.reset()
        path.moveTo(x(0.26f), y(0.13f))
        path.lineTo(x(0.74f), y(0.13f))
        path.lineTo(x(0.83f), y(0.36f))
        path.lineTo(x(0.17f), y(0.36f))
        path.close()
        fill.color = BrakeLamp.withAlpha(palette.idle, 0x1F)
        c.drawPath(path, fill)
        stroke.strokeWidth = sw * 0.7f
        stroke.color = BrakeLamp.withAlpha(palette.idle, if (unknown) 0x33 else 0x66)
        c.drawPath(path, stroke)
        fill.pathEffect = null
        stroke.pathEffect = null

        // Бампер.
        stroke.strokeWidth = sw * 0.8f
        stroke.color = BrakeLamp.withAlpha(palette.idle, if (unknown) 0x33 else 0x73)
        c.drawLine(x(0.12f), y(0.77f), x(0.88f), y(0.77f), stroke)

        // Номер.
        stroke.strokeWidth = sw * 0.6f
        rect.set(x(0.40f), y(0.62f), x(0.60f), y(0.73f))
        c.drawRoundRect(rect, ih * 0.02f, ih * 0.02f, stroke)

        // Дополнительный стоп-сигнал над стеклом — только при торможении.
        val third = when (state) {
            BrakeLampState.BRAKE -> accent
            BrakeLampState.UNKNOWN -> 0
            else -> BrakeLamp.withAlpha(palette.idle, 0x40)
        }
        if (third != 0) {
            fill.color = third
            val r3 = ih * 0.02f
            rect.set(x(0.38f), y(0.075f), x(0.62f), y(0.105f))
            c.drawRoundRect(rect, r3, r3, fill)
        }

        // Световая полоса между фарами — признак рекуперации (энергия «возвращается»).
        if (state == BrakeLampState.REGEN) {
            fill.color = BrakeLamp.withAlpha(accent, 0xB3)
            val rb = ih * 0.02f
            rect.set(x(0.36f), y(0.530f), x(0.64f), y(0.565f))
            c.drawRoundRect(rect, rb, rb, fill)
        }

        lamp(c, left = true, x0, y0, iw, ih, state, accent, sw)
        lamp(c, left = false, x0, y0, iw, ih, state, accent, sw)
    }

    /** Фара: сужается к центру кормы, внешний край выше внутреннего. */
    private fun lamp(
        c: Canvas, left: Boolean, x0: Float, y0: Float, iw: Float, ih: Float,
        state: BrakeLampState, accent: Int, sw: Float
    ) {
        fun x(f: Float) = x0 + (if (left) f else 1f - f) * iw
        fun y(f: Float) = y0 + f * ih
        path.reset()
        path.moveTo(x(0.06f), y(0.48f))
        path.lineTo(x(0.36f), y(0.52f))
        path.lineTo(x(0.36f), y(0.575f))
        path.lineTo(x(0.06f), y(0.66f))
        path.close()

        val radius = ih * 0.035f
        val corner = this.corner?.takeIf { cornerRadius == radius }
            ?: CornerPathEffect(radius).also { this.corner = it; cornerRadius = radius }
        when (state) {
            BrakeLampState.BRAKE, BrakeLampState.REGEN -> {
                // Тонкий ореол (не неон): полупрозрачная обводка вокруг фары.
                stroke.pathEffect = corner
                stroke.strokeWidth = sw * 2.6f
                stroke.color = BrakeLamp.withAlpha(accent, 0x38)
                c.drawPath(path, stroke)
                fill.pathEffect = corner
                val gy0 = y(0.48f); val gy1 = y(0.66f)
                if (cachedGradient == null || gradientAccent != accent || gradientY0 != gy0 || gradientY1 != gy1) {
                    cachedGradient = LinearGradient(0f, gy0, 0f, gy1,
                        BrakeLamp.lighten(accent, 0.35f), accent, Shader.TileMode.CLAMP)
                    gradientAccent = accent; gradientY0 = gy0; gradientY1 = gy1
                }
                fill.shader = cachedGradient
                c.drawPath(path, fill)
                fill.shader = null
            }
            BrakeLampState.IDLE -> {
                fill.pathEffect = corner
                fill.color = BrakeLamp.withAlpha(palette.idle, 0x59)
                c.drawPath(path, fill)
                stroke.pathEffect = corner
                stroke.strokeWidth = sw * 0.7f
                stroke.color = BrakeLamp.withAlpha(palette.idle, 0x99)
                c.drawPath(path, stroke)
            }
            BrakeLampState.UNKNOWN -> {
                stroke.pathEffect = corner
                stroke.strokeWidth = sw * 0.7f
                stroke.color = BrakeLamp.withAlpha(palette.idle, 0x66)
                c.drawPath(path, stroke)
            }
        }
        fill.pathEffect = null
        stroke.pathEffect = null
    }
}
