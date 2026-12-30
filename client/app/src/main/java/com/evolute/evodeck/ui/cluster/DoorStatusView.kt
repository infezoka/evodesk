package com.evolute.evodeck.ui.cluster

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.evolute.evodeck.core.DoorState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Логика и палитра виджета дверей. Общая для native-слоя (:cluster) и Compose-превью.
 * Цвета совпадают с EvoTheme, но заданы как Int, чтобы View не зависел от Compose.
 */
object DoorStatus {
    const val COLOR_OPEN = 0xFFFFC57A.toInt()   // EvoWarn — мягкий акцент «открыто»
    const val COLOR_MOVING = 0xFFFF7E9B.toInt() // EvoDanger — открыто на ходу
    const val COLOR_IDLE = 0xFF8E9ABF.toInt()   // EvoMuted
    const val COLOR_FG = 0xFFEEF2FF.toInt()     // EvoFg

    /** Скорость, с которой открытая дверь считается «на ходу», км/ч. */
    const val MOVING_KMH = 3

    /** Период пульсации подсветки открытой части. */
    const val PULSE_MS = 2_400L
    const val PULSE_MIN = 0.55f
    /** 20 кадров в секунду только пока что-то открыто и анимация включена. */
    const val FRAME_MS = 50L

    /** Подпись: «—» без данных, «Всё закрыто», «Закрыто» (не все известны), иначе что открыто. */
    fun label(s: DoorState?): String {
        if (s == null || !s.hasData) return "—"
        val parts = buildList {
            when (s.openDoors) {
                0 -> Unit
                1 -> add("Дверь")
                else -> add("Двери")
            }
            if (s.trunk == true) add(if (isEmpty()) "Багажник" else "багажник")
            if (s.frunk == true) add(if (isEmpty()) "Капот" else "капот")
        }
        return when {
            parts.isNotEmpty() -> parts.joinToString(" · ")
            s.allClosed -> "Всё закрыто"
            else -> "Закрыто"
        }
    }

    /** Вторая строка: замок, если известен. Без данных — ничего. */
    fun note(s: DoorState?): String? = when (s?.locked) {
        true -> "заперто"
        false -> "не заперто"
        null -> null
    }

    fun moving(speedKmh: Int?): Boolean = speedKmh != null && speedKmh >= MOVING_KMH

    fun accent(s: DoorState?, moving: Boolean, palette: DoorPalette = DoorPalette.DEFAULT): Int = when {
        s == null || !s.anyOpen -> palette.idle
        moving -> palette.moving
        else -> palette.open
    }

    /** Нужна ли пульсация: что-то открыто и флаг animated у виджета. */
    fun pulses(s: DoorState?, animated: Boolean): Boolean = animated && s?.anyOpen == true

    /** Яркость подсветки 0.55..1 по монотонным часам; плавно, без рывков. */
    fun pulse(nowMs: Long, periodMs: Long = PULSE_MS): Float {
        if (periodMs <= 0) return 1f
        val ph = Math.floorMod(nowMs, periodMs).toDouble() / periodMs
        val k = 0.5 + 0.5 * cos(ph * 2.0 * PI)
        return (PULSE_MIN + (1f - PULSE_MIN) * k.toFloat()).coerceIn(PULSE_MIN, 1f)
    }

    internal fun withAlpha(color: Int, a: Int): Int = (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
    internal fun alphaOf(base: Int, k: Float): Int = (base * k).toInt().coerceIn(0, 255)
}

/** Палитра виджета дверей из темы приборки. */
class DoorPalette(
    /** Открыто. */
    val open: Int,
    /** Открыто на ходу. */
    val moving: Int,
    val idle: Int,
    val glassTop: Int,
    val glassBottom: Int,
    val glassLine: Int,
    val body: Int
) {
    companion object {
        /** Исходные цвета EvoTheme. */
        val DEFAULT = DoorPalette(
            open = DoorStatus.COLOR_OPEN,
            moving = DoorStatus.COLOR_MOVING,
            idle = DoorStatus.COLOR_IDLE,
            glassTop = 0xE6121830.toInt(),
            glassBottom = 0xE60B0F1E.toInt(),
            glassLine = 0x66252E4E,
            body = 0xCC0B0F1E.toInt()
        )

        /** «Космос» — ровно прежние цвета; остальные темы красят виджет целиком. */
        fun of(s: ClusterSkin): DoorPalette = if (s.id == ClusterSkin.DEFAULT_ID) DEFAULT else DoorPalette(
            open = s.warn,
            moving = s.danger,
            idle = s.muted,
            glassTop = s.cardTop,
            glassBottom = s.cardBottom,
            glassLine = ClusterSkin.withAlpha(s.outline, 0x3D),
            body = ClusterSkin.withAlpha(s.cardBottom, 0xCC)
        )
    }
}

/**
 * Отрисовка: машина сверху (нос вверх, левый борт слева), справа подпись.
 * Закрытые части — тонкий контур, открытые — створка откинута наружу и мягко подсвечена,
 * неизвестные — пунктир и приглушённый цвет. Все размеры — доли высоты, поэтому одна и та
 * же картинка рисуется в окне 242x48 и в превью редактора. Без «неона»: заливка и тонкий ореол.
 */
class DoorStatusPainter(
    private val palette: DoorPalette = DoorPalette.DEFAULT,
    /** Кузов, когда данные есть. На приборке — белый, как соседние значки и штатная графика. */
    private val silhouette: Int = palette.idle
) {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }
    private val path = Path()
    private val rect = RectF()
    private var dash: DashPathEffect? = null
    private var dashSw = 0f

    /** Пунктир «нет данных» зависит только от толщины линии — кэшируем на неё. */
    private fun dashFor(sw: Float): DashPathEffect =
        dash?.takeIf { dashSw == sw }
            ?: DashPathEffect(floatArrayOf(sw * 1.4f, sw * 1.6f), 0f).also { dash = it; dashSw = sw }

    /**
     * @param state null — данные устарели или не пришли.
     * @param pulse 0.55..1 — яркость подсветки открытых частей (1 — без анимации).
     */
    fun draw(
        c: Canvas,
        w: Float,
        h: Float,
        state: DoorState?,
        moving: Boolean,
        pulse: Float,
        label: String = DoorStatus.label(state),
        note: String? = DoorStatus.note(state)
    ) {
        if (w <= 0f || h <= 0f) return
        val accent = DoorStatus.accent(state, moving, palette)
        val open = state?.anyOpen == true
        val k = if (open) pulse.coerceIn(DoorStatus.PULSE_MIN, 1f) else 1f

        val pad = h * 0.12f
        val ih = h - 2 * pad
        // Компактный кузов: больше места подпись/значение, чем под значок.
        val cw = ih * CAR_W
        // Слева и справа от кузова — место под откинутые двери.
        val swing = cw * SWING
        val x0 = pad + swing
        val y0 = pad
        drawCar(c, x0, y0, cw, ih, state, accent, k)

        val tx = x0 + cw + swing + pad * 0.9f
        val avail = w - tx - pad
        if (avail <= 0f) return
        val withNote = !note.isNullOrBlank()
        var size = h * (if (withNote) 0.34f else 0.40f)
        val minSize = h * (if (withNote) 0.18f else 0.20f)
        text.textSize = size
        while (text.measureText(label) > avail && size > minSize) {
            size -= 0.5f
            text.textSize = size
        }
        text.color = when {
            state == null || !state.hasData -> DoorStatus.withAlpha(palette.idle, 0x99)
            open -> accent
            // Спокойное состояние не должно привлекать взгляд: приглушённо, как тормоз в покое.
            state.allClosed -> palette.idle
            else -> DoorStatus.withAlpha(palette.idle, 0xB3)
        }
        val fm = text.fontMetrics
        if (!withNote) {
            c.drawText(label, tx, h / 2f - (fm.ascent + fm.descent) / 2f, text)
            return
        }
        c.drawText(label, tx, h * 0.47f - fm.descent * 0.3f, text)
        val n = note!!
        var ns = h * 0.24f
        text.textSize = ns
        while (text.measureText(n) > avail && ns > h * 0.14f) {
            ns -= 0.5f
            text.textSize = ns
        }
        text.color = DoorStatus.withAlpha(palette.idle, 0xCC)
        c.drawText(n, tx, h * 0.47f - text.fontMetrics.ascent + h * 0.04f, text)
    }

    /** Машина высотой [ih] с местом под открытые двери; левый край места — [x0]. Фон и подписи — [ClusterCardPainter]. */
    fun drawIcon(c: Canvas, x0: Float, y0: Float, ih: Float, state: DoorState?, moving: Boolean, pulse: Float) {
        val cw = ih * CAR_W
        val k = if (state?.anyOpen == true) pulse.coerceIn(DoorStatus.PULSE_MIN, 1f) else 1f
        drawCar(c, x0 + cw * SWING, y0, cw, ih, state, DoorStatus.accent(state, moving, palette), k)
    }

    private fun drawCar(
        c: Canvas, x0: Float, y0: Float, cw: Float, ih: Float,
        s: DoorState?, accent: Int, k: Float
    ) {
        fun x(f: Float) = x0 + f * cw
        fun y(f: Float) = y0 + f * ih
        val noData = s == null || !s.hasData
        val sw = maxOf(1.2f, ih * 0.05f)
        val line = if (noData) DoorStatus.withAlpha(palette.idle, 0x66) else DoorStatus.withAlpha(silhouette, 0xF0)
        val dim = if (noData) DoorStatus.withAlpha(palette.idle, 0x33) else DoorStatus.withAlpha(silhouette, 0x80)

        // Кузов: покатый нос, прямые борта, корма чуть круглее — тот же силуэт, что у [EvoIcons.doorsClosed].
        path.reset()
        path.moveTo(x(0.5f), y(0.02f))
        path.cubicTo(x(0.80f), y(0.02f), x(0.93f), y(0.07f), x(0.96f), y(0.19f))
        path.lineTo(x(1.0f), y(0.36f))
        path.lineTo(x(1.0f), y(0.80f))
        path.cubicTo(x(1.0f), y(0.94f), x(0.86f), y(0.98f), x(0.5f), y(0.98f))
        path.cubicTo(x(0.14f), y(0.98f), x(0.0f), y(0.94f), x(0.0f), y(0.80f))
        path.lineTo(x(0.0f), y(0.36f))
        path.lineTo(x(0.04f), y(0.19f))
        path.cubicTo(x(0.07f), y(0.07f), x(0.20f), y(0.02f), x(0.5f), y(0.02f))
        path.close()
        fill.shader = null
        fill.color = palette.body
        c.drawPath(path, fill)

        // Капот и багажник: подсветка отсека, если открыт.
        zone(c, s?.frunk, x(0.16f), y(0.07f), x(0.84f), y(0.25f), ih, accent, k)
        zone(c, s?.trunk, x(0.14f), y(0.83f), x(0.86f), y(0.94f), ih, accent, k)

        stroke.pathEffect = null
        stroke.strokeWidth = sw
        stroke.color = line
        c.drawPath(path, stroke)

        // Лобовое и заднее стекло — одной дугой.
        stroke.strokeWidth = sw * 0.8f
        stroke.color = dim
        path.reset()
        path.moveTo(x(0.17f), y(0.36f)); path.quadTo(x(0.5f), y(0.28f), x(0.83f), y(0.36f))
        path.moveTo(x(0.19f), y(0.76f)); path.quadTo(x(0.5f), y(0.81f), x(0.81f), y(0.76f))
        c.drawPath(path, stroke)

        // Двери: передние 0.36–0.54, задние 0.55–0.73 по длине кузова. Петли спереди.
        door(c, left = true, top = 0.36f, len = 0.18f, v = s?.fl, x0, y0, cw, ih, accent, k, sw, noData)
        door(c, left = false, top = 0.36f, len = 0.18f, v = s?.fr, x0, y0, cw, ih, accent, k, sw, noData)
        door(c, left = true, top = 0.555f, len = 0.175f, v = s?.rl, x0, y0, cw, ih, accent, k, sw, noData)
        door(c, left = false, top = 0.555f, len = 0.175f, v = s?.rr, x0, y0, cw, ih, accent, k, sw, noData)
    }

    /** Отсек (капот/багажник): открыт — мягкая заливка и контур акцентом; иначе ничего. */
    private fun zone(
        c: Canvas, v: Boolean?, l: Float, t: Float, r: Float, b: Float, ih: Float, accent: Int, k: Float
    ) {
        if (v != true) return
        val rr = ih * 0.05f
        rect.set(l, t, r, b)
        fill.color = DoorStatus.withAlpha(accent, DoorStatus.alphaOf(0x59, k))
        c.drawRoundRect(rect, rr, rr, fill)
        stroke.pathEffect = null
        stroke.strokeWidth = maxOf(1f, ih * 0.03f)
        stroke.color = DoorStatus.withAlpha(accent, DoorStatus.alphaOf(0xE6, k))
        c.drawRoundRect(rect, rr, rr, stroke)
    }

    /**
     * Дверь — отрезок вдоль борта. Закрыта: тонкая линия. Неизвестно: пунктир, приглушённо.
     * Открыта: створка повёрнута наружу на 40° вокруг передней петли, с тонким ореолом.
     */
    private fun door(
        c: Canvas, left: Boolean, top: Float, len: Float, v: Boolean?,
        x0: Float, y0: Float, cw: Float, ih: Float, accent: Int, k: Float, sw: Float, noData: Boolean
    ) {
        val hx = if (left) x0 else x0 + cw
        val hy = y0 + top * ih
        val l = len * ih
        stroke.pathEffect = null
        when (v) {
            true -> {
                val a = Math.toRadians(40.0)
                val dir = if (left) -1f else 1f
                val ex = hx + dir * l * sin(a).toFloat()
                val ey = hy + l * cos(a).toFloat()
                // Проём в борту — приглушённо, чтобы было видно, откуда открыта дверь.
                stroke.strokeWidth = sw * 0.8f
                stroke.color = DoorStatus.withAlpha(accent, DoorStatus.alphaOf(0x4D, k))
                c.drawLine(hx, hy, hx, hy + l, stroke)
                // Ореол и створка.
                stroke.strokeWidth = sw * 2.4f
                stroke.color = DoorStatus.withAlpha(accent, DoorStatus.alphaOf(0x33, k))
                c.drawLine(hx, hy, ex, ey, stroke)
                stroke.strokeWidth = sw * 1.2f
                stroke.color = DoorStatus.withAlpha(accent, DoorStatus.alphaOf(0xFF, k))
                c.drawLine(hx, hy, ex, ey, stroke)
            }
            false -> {
                // Закрыта: стык двери на борту — короткие засечки, борт уже нарисован контуром.
                stroke.strokeWidth = sw * 0.8f
                stroke.color = DoorStatus.withAlpha(silhouette, 0x80)
                val inward = if (left) cw * 0.14f else -cw * 0.14f
                c.drawLine(hx, hy + l, hx + inward, hy + l, stroke)
            }
            null -> {
                stroke.strokeWidth = sw * 1.2f
                stroke.pathEffect = dashFor(sw)
                stroke.color = DoorStatus.withAlpha(palette.body, 0xFF)
                c.drawLine(hx, hy, hx, hy + l, stroke)
                stroke.color = DoorStatus.withAlpha(palette.idle, if (noData) 0x40 else 0x66)
                c.drawLine(hx, hy, hx, hy + l, stroke)
                stroke.pathEffect = null
            }
        }
    }

    private companion object {
        /** Ширина кузова к высоте и вылет открытой двери к ширине: вместе — [ClusterCardStyle.artRatio] для дверей. */
        const val CAR_W = 0.45f
        const val SWING = 0.366f
    }
}
