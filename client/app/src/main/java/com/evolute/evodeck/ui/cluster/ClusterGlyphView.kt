package com.evolute.evodeck.ui.cluster

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import com.evolute.evodeck.ui.cluster.ClusterWidget.Kind
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Рисует значки карточек на сетке 24×24. Общий для слоя `:cluster` и превью. Кадр без аллокаций: контуры собраны
 * заранее, меняющиеся — в одном переиспользуемом [Path].
 */
class ClusterGlyphPainter(
    skin: ClusterSkin = ClusterSkin.DEFAULT,
    private val palette: ClusterPalette = ClusterPalette.of(skin),
    private val brakePalette: BrakePalette = BrakePalette.of(skin)
) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private val tmp = Path()
    private val brake by lazy { BrakeLampPainter().apply { palette = brakePalette; idle = ClusterGauge.withAlpha(FG, 0xF0) } }

    private var body = FG
    private var soft = 0
    private var live = 0

    /** [base] — цвет типа данных ([ClusterSkin.kindColor]), [phase] — [ClusterGlyph.phase] или STATIC_PHASE. */
    fun draw(c: Canvas, kind: Kind, x: Float, y: Float, size: Float, s: ClusterGlyph.State, phase: Float, base: Int, moving: Boolean) {
        if (size <= 0f) return
        if (kind == Kind.BRAKE) {
            c.save()
            if (moving) c.rotate(phase * 360f, x + size / 2f, y + size / 2f)
            brake.drawIcon(c, x, y, size, size, s.brake)
            c.restore()
            return
        }
        live = ClusterGlyph.liveColor(kind, s, base, palette)
        // Нет данных — весь значок приглушён: белый силуэт обещал бы живое показание.
        body = if (s.known) a(FG, 0xF0) else a(palette.muted, 0x99)
        soft = if (s.known) a(FG, 0x38) else a(palette.muted, 0x40)
        c.save()
        c.translate(x, y)
        c.scale(size / GRID, size / GRID)
        when (kind) {
            Kind.CLOCK -> clock(c, s, phase, moving)
            Kind.SPEED -> speed(c, s)
            Kind.POWER, Kind.CONSUMPTION -> power(c, s, phase, moving)
            Kind.BATTERY -> battery(c, s, phase, moving)
            Kind.TEMP -> thermometer(c, s, phase)
            Kind.COOLANT -> coolant(c, s, phase)
            Kind.VOLTAGE -> voltage(c, s, phase, moving)
            Kind.CLIMATE -> fan(c, if (moving) phase else 0f)
            Kind.RANGE -> road(c, s, phase)
            Kind.RPM -> piston(c, s, phase)
            Kind.GEAR -> gear(c, s)
            Kind.FUEL -> fuel(c, s, phase)
            Kind.ENERGY -> energy(c, s, phase, moving)
            Kind.CAMERA -> camera(c, s, phase, moving)
            else -> Unit
        }
        c.restore()
    }

    // --- примитивы ---

    private fun a(color: Int, alpha: Int) = ClusterGauge.withAlpha(color, alpha)

    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, w: Float, color: Int) {
        stroke.strokeWidth = w; stroke.color = color
        c.drawLine(x1, y1, x2, y2, stroke)
    }

    private fun ring(c: Canvas, x: Float, y: Float, r: Float, w: Float, color: Int) {
        stroke.strokeWidth = w; stroke.color = color
        c.drawCircle(x, y, r, stroke)
    }

    private fun arc(c: Canvas, x: Float, y: Float, r: Float, from: Float, sweep: Float, w: Float, color: Int) {
        rect.set(x - r, y - r, x + r, y + r)
        stroke.strokeWidth = w; stroke.color = color
        c.drawArc(rect, from, sweep, false, stroke)
    }

    private fun dot(c: Canvas, x: Float, y: Float, r: Float, color: Int) {
        fill.color = color
        c.drawCircle(x, y, r, fill)
    }

    private fun box(c: Canvas, l: Float, t: Float, r: Float, b: Float, rad: Float, color: Int) {
        rect.set(l, t, r, b)
        fill.color = color
        c.drawRoundRect(rect, rad, rad, fill)
    }

    private fun frame(c: Canvas, l: Float, t: Float, r: Float, b: Float, rad: Float, color: Int) {
        rect.set(l, t, r, b)
        stroke.strokeWidth = W; stroke.color = color
        c.drawRoundRect(rect, rad, rad, stroke)
    }

    private fun shape(c: Canvas, p: Path, color: Int) {
        fill.color = color
        c.drawPath(p, fill)
    }

    private fun outline(c: Canvas, p: Path, w: Float, color: Int) {
        stroke.strokeWidth = w; stroke.color = color
        c.drawPath(p, stroke)
    }

    /** Жидкость в сосуде [vessel] с границами [l]…[b]: две волны, средняя высота — ровно [level]. */
    private fun liquid(c: Canvas, vessel: Path, l: Float, t: Float, r: Float, b: Float, level: Float, phase: Float) {
        if (level <= 0f) return
        // Заметная кромка даже у почти пустого.
        val y = b - (b - t) * level.coerceIn(0.07f, 1f)
        val amp = if (level >= 0.97f) 0f else WAVE_AMP
        c.save()
        c.clipPath(vessel)
        wave(l, y, r, b, amp, phase + 0.45f)
        shape(c, tmp, a(live, 0x70))
        wave(l, y + amp * 0.5f, r, b, amp, -phase)
        shape(c, tmp, live)
        c.restore()
    }

    private fun wave(l: Float, y: Float, r: Float, b: Float, amp: Float, phase: Float) {
        tmp.rewind()
        tmp.moveTo(l, b)
        for (i in 0..WAVE_STEPS) {
            val f = i / WAVE_STEPS.toFloat()
            tmp.lineTo(l + (r - l) * f, y + amp * sin((f + phase) * TAU))
        }
        tmp.lineTo(r, b)
        tmp.close()
    }

    /** Плавное появление и уход: 0 на краях, 1 в середине. */
    private fun bell(f: Float): Float = sin(f.coerceIn(0f, 1f) * PI.toFloat())

    private fun frac(f: Float): Float = f - kotlin.math.floor(f)

    // --- значки ---

    private fun clock(c: Canvas, s: ClusterGlyph.State, phase: Float, moving: Boolean) {
        dot(c, 12f, 12f, 9.6f, soft)
        ring(c, 12f, 12f, 9.3f, W, body)
        if (s.minutes >= 0) {
            hand(c, s.minutes / 720f, 4.5f, 2.2f)
            hand(c, (s.minutes % 60) / 60f, 6.6f, 1.7f)
        }
        dot(c, 12f, 12f, 1.25f, body)
        if (moving) {
            val t = phase * TAU
            val x = 12f + 9.3f * sin(t)
            val y = 12f - 9.3f * cos(t)
            dot(c, x, y, 2.9f, palette.bodyDark)
            dot(c, x, y, 1.9f, live)
        }
    }

    private fun hand(c: Canvas, turn: Float, len: Float, w: Float) {
        val t = turn * TAU
        line(c, 12f, 12f, 12f + len * sin(t), 12f - len * cos(t), w, body)
    }

    private fun speed(c: Canvas, s: ClusterGlyph.State) {
        val p = s.level ?: 0f
        arc(c, 12f, 13.6f, 9.2f, 150f, 240f, 2.6f, soft)
        if (p > 0.01f) arc(c, 12f, 13.6f, 9.2f, 150f, 240f * p, 2.6f, live)
        c.save()
        c.rotate(-120f + 240f * p, 12f, 13.6f)
        shape(c, NEEDLE, body)
        c.restore()
        dot(c, 12f, 13.6f, 2.3f, body)
    }

    /** Ноль вверху: вправо — расход, влево — возврат в батарею. */
    private fun power(c: Canvas, s: ClusterGlyph.State, phase: Float, moving: Boolean) {
        val r = 9.6f
        arc(c, 12f, 12.4f, r, -90f - POWER_SWEEP, POWER_SWEEP * 2, 2.4f, soft)
        shape(c, BOLT, body)
        if (s.flow == 0) return
        val sweep = POWER_SWEEP * (s.level ?: 0f) * s.flow
        arc(c, 12f, 12.4f, r, -90f, sweep, 2.4f, live)
        if (moving) {
            val t = Math.toRadians((-90f + sweep * phase).toDouble())
            dot(c, 12f + r * cos(t).toFloat(), 12.4f + r * sin(t).toFloat(), 1.2f, a(FG, (0xFF * bell(phase)).toInt()))
        }
    }

    private fun battery(c: Canvas, s: ClusterGlyph.State, phase: Float, moving: Boolean) {
        box(c, 9.2f, 1.2f, 14.8f, 4.4f, 1.2f, body)
        frame(c, 5.4f, 4.2f, 18.6f, 22.2f, 3f, body)
        s.level?.let { liquid(c, CELL, 6.9f, 5.7f, 17.1f, 20.7f, it, phase) }
        if (s.flow < 0) {
            // Заряд: стрелки поднимаются по корпусу. Без движения — одна стрелка в середине.
            if (moving) for (i in 0..1) {
                val f = frac(phase * 3f + i * 0.5f)
                chevronUp(c, 12f, 18.4f - 9.4f * f, a(FG, (0xFF * bell(f)).toInt()))
            } else chevronUp(c, 12f, 13.2f, FG)
        }
    }

    private fun chevronUp(c: Canvas, x: Float, y: Float, color: Int) {
        line(c, x - 2.7f, y + 1.35f, x, y - 1.35f, 1.8f, color)
        line(c, x + 2.7f, y + 1.35f, x, y - 1.35f, 1.8f, color)
    }

    private fun thermometer(c: Canvas, s: ClusterGlyph.State, phase: Float) {
        c.save()
        c.translate(-3.4f, 0f)
        mercury(c, s, THERMO, 17.4f, 2.5f, 5.2f)
        c.restore()
        // Воздух поднимается: линия плывёт вверх, не меняя длины.
        val col = if (s.known) live else body
        updraft(c, 16.2f, phase, a(col, 0xD8))
        updraft(c, 20.4f, phase + 0.4f, a(col, 0x80))
    }

    private fun mercury(c: Canvas, s: ClusterGlyph.State, glass: Path, bulbY: Float, bulbR: Float, top: Float) {
        outline(c, glass, W, body)
        val p = s.level ?: return
        dot(c, 12f, bulbY, bulbR, live)
        val y = bulbY - (bulbY - top) * p.coerceIn(0.08f, 1f)
        line(c, 12f, bulbY, 12f, y, 2.2f, live)
    }

    private fun updraft(c: Canvas, x: Float, phase: Float, color: Int) {
        tmp.rewind()
        for (i in 0..WAVE_STEPS) {
            val f = i / WAVE_STEPS.toFloat()
            val px = x + 1.15f * sin((f * 1.15f + phase) * TAU)
            val py = 6f + 11.6f * f
            if (i == 0) tmp.moveTo(px, py) else tmp.lineTo(px, py)
        }
        outline(c, tmp, W, color)
    }

    private fun coolant(c: Canvas, s: ClusterGlyph.State, phase: Float) {
        mercury(c, s, THERMO_SHORT, 11.6f, 1.9f, 3.6f)
        line(c, 16.6f, 3.6f, 19f, 3.6f, W, body)
        line(c, 16.6f, 7.2f, 19f, 7.2f, W, body)
        ripple(c, 18.4f, phase, body)
        ripple(c, 22f, phase + 0.5f, if (s.known) a(live, 0xE0) else soft)
    }

    private fun ripple(c: Canvas, y: Float, phase: Float, color: Int) {
        tmp.rewind()
        for (i in 0..WAVE_STEPS * 2) {
            val f = i / (WAVE_STEPS * 2f)
            val px = 2.4f + 19.2f * f
            val py = y + 0.95f * sin((f * 2.2f + phase) * TAU)
            if (i == 0) tmp.moveTo(px, py) else tmp.lineTo(px, py)
        }
        outline(c, tmp, W, color)
    }

    private fun voltage(c: Canvas, s: ClusterGlyph.State, phase: Float, moving: Boolean) {
        box(c, 4.8f, 3f, 9f, 6f, 1f, body)
        box(c, 15f, 3f, 19.2f, 6f, 1f, body)
        frame(c, 2.2f, 5.8f, 21.8f, 20.6f, 2.6f, body)
        if (!s.known) return
        outline(c, PULSE, 1.8f, if (moving) a(live, 0x59) else live)
        if (!moving) return
        val head = phase * 1.45f
        tmp.rewind()
        PULSE_LEN.getSegment(PULSE_LEN.length * (head - 0.45f).coerceAtLeast(0f), PULSE_LEN.length * head.coerceAtMost(1f), tmp, true)
        outline(c, tmp, 1.8f, live)
    }

    private fun fan(c: Canvas, turn: Float) {
        c.save()
        c.rotate(turn * 360f, 12f, 12f)
        for (i in 0..3) {
            shape(c, BLADE, body)
            c.rotate(90f, 12f, 12f)
        }
        c.restore()
        dot(c, 12f, 12f, 3f, palette.bodyDark)
        dot(c, 12f, 12f, 1.9f, live)
    }

    /** Полотно в той же перспективе, что и штатная разметка в середине приборки. */
    private fun road(c: Canvas, s: ClusterGlyph.State, phase: Float) {
        shape(c, ROAD, soft)
        line(c, 9.3f, 11.6f, 3f, 22f, W, body)
        line(c, 14.7f, 11.6f, 21f, 22f, W, body)
        if (s.known) for (i in 0..2) {
            val f = frac(i / 3f + if (s.active) phase else 0.12f)
            // Ближе к водителю штрих длиннее и толще.
            val y1 = 12f + 10f * f * f
            val y2 = (y1 + 0.6f + 2.8f * f).coerceAtMost(22.4f)
            line(c, 12f, y1, 12f, y2, 0.9f + 1.5f * f, a(live, (0xFF * (f * 5f).coerceAtMost(1f) * ((1f - f) * 6f).coerceAtMost(1f)).toInt()))
        }
        shape(c, PIN, body)
        dot(c, 12f, 4.6f, 1.45f, palette.bodyDark)
    }

    private fun piston(c: Canvas, s: ClusterGlyph.State, phase: Float) {
        val t = (if (s.active) phase else 0.12f) * TAU
        val cy = 17.4f
        val px = 12f + 2.7f * sin(t)
        val py = cy - 2.7f * cos(t)
        val dx = px - 12f
        val head = py - sqrt(ROD * ROD - dx * dx)
        ring(c, 12f, cy, 4.9f, 2f, soft)
        s.level?.takeIf { it > 0f }?.let { arc(c, 12f, cy, 4.9f, -90f, 360f * it, 2f, live) }
        outline(c, CYLINDER, W, body)
        line(c, 12f, head, px, py, 1.9f, body)
        box(c, 8f, head - 2.3f, 16f, head + 1.9f, 1.1f, body)
        box(c, 8f, head - 0.75f, 16f, head - 0.05f, 0f, palette.bodyDark)
        dot(c, px, py, 1.7f, if (s.known) live else body)
    }

    /** Кулиса P–R–N–D: видно место селектора, буква — в значении. */
    private fun gear(c: Canvas, s: ClusterGlyph.State) {
        box(c, 7.5f, 0.6f, 16.5f, 23.4f, 4.5f, soft)
        for (i in 0..3) if (i != s.gear) dot(c, 12f, gearY(i), 1.15f, a(body, 0x99))
        if (s.gear < 0) return
        dot(c, 12f, gearY(s.gear), 3.3f, body)
        dot(c, 12f, gearY(s.gear), 1.6f, live)
    }

    private fun gearY(i: Int) = 4.95f + 4.7f * i

    private fun fuel(c: Canvas, s: ClusterGlyph.State, phase: Float) {
        s.level?.let { liquid(c, TANK, 5.1f, 4.2f, 12.7f, 19.6f, it, phase) }
        frame(c, 3.6f, 2.7f, 14.2f, 21.1f, 2.2f, body)
        line(c, 2.4f, 21.4f, 15.4f, 21.4f, W, body)
        outline(c, HOSE, W, body)
    }

    private fun energy(c: Canvas, s: ClusterGlyph.State, phase: Float, moving: Boolean) {
        box(c, 5f, 2.4f, 8.8f, 5f, 0.9f, body)
        frame(c, 2.4f, 4.8f, 11.4f, 21f, 2.4f, body)
        s.level?.let {
            val h = 13.4f * it.coerceIn(0.07f, 1f)
            box(c, 3.8f, 19.6f - h, 10f, 19.6f, 1.1f, a(body, 0x8C))
        }
        for (i in 0..1) {
            // Волна яркости идёт туда же, куда энергия.
            val order = if (s.flow < 0) 1 - i else i
            val k = if (moving) 0.3f + 0.7f * bell(frac(phase - order * 0.22f)) else 1f
            val color = if (s.flow == 0) soft else a(live, (0xFF * k).toInt())
            val x = 15.4f + 4.6f * i
            val d = if (s.flow < 0) -1.4f else 1.4f
            line(c, x - d, 9.1f, x + d, 12.9f, 2.1f, color)
            line(c, x - d, 16.7f, x + d, 12.9f, 2.1f, color)
        }
    }

    private fun camera(c: Canvas, s: ClusterGlyph.State, phase: Float, moving: Boolean) {
        line(c, 17.6f, 12f, 17.6f, 21.6f, 2.1f, body)
        line(c, 14.4f, 21.8f, 20.8f, 21.8f, W, body)
        box(c, 9.4f, 3f, 22f, 13f, 2.6f, body)
        dot(c, 14.2f, 8f, 3.3f, palette.bodyDark)
        dot(c, 14.2f, 8f, 1.8f, live)
        for (i in 0..1) {
            val k = if (!s.active) 0.3f else if (moving) 0.25f + 0.75f * bell(frac(phase - i * 0.2f)) else 0.9f - 0.35f * i
            arc(c, 14.2f, 8f, 8f + 3.4f * i, 152f, 56f, W, a(live, (0xFF * k).toInt()))
        }
    }

    private companion object {
        const val GRID = 24f
        const val FG = 0xFFEEF2FF.toInt()
        /** Толщина линий: на штатной графике рядом контуров тоньше нет. */
        const val W = 1.7f
        const val TAU = (2.0 * PI).toFloat()
        const val WAVE_STEPS = 14
        const val WAVE_AMP = 0.6f
        const val POWER_SWEEP = 135f
        const val ROD = 7.6f

        fun path(build: Path.() -> Unit) = Path().apply(build)

        val CELL = path { addRoundRect(RectF(6.9f, 5.7f, 17.1f, 20.7f), 1.7f, 1.7f, Path.Direction.CW) }
        val TANK = path { addRoundRect(RectF(5.1f, 4.2f, 12.7f, 19.6f), 0.9f, 0.9f, Path.Direction.CW) }
        val NEEDLE = path {
            moveTo(10.9f, 13.6f); lineTo(11.6f, 6.6f); quadTo(12f, 5.8f, 12.4f, 6.6f); lineTo(13.1f, 13.6f); close()
        }
        val BOLT = path {
            moveTo(13.5f, 5.4f); lineTo(7.7f, 13.4f); lineTo(11.3f, 13.4f); lineTo(10.4f, 19.4f)
            lineTo(16.3f, 11.2f); lineTo(12.6f, 11.2f); close()
        }
        val THERMO = path {
            moveTo(9.3f, 14f); lineTo(9.3f, 4.9f)
            arcTo(RectF(9.3f, 2.2f, 14.7f, 7.6f), 180f, 180f)
            lineTo(14.7f, 14f)
            arcTo(RectF(7.65f, 13.05f, 16.35f, 21.75f), -51.7f, 283.4f)
            close()
        }
        val THERMO_SHORT = path {
            moveTo(9.7f, 8.9f); lineTo(9.7f, 3.4f)
            arcTo(RectF(9.7f, 1.1f, 14.3f, 5.7f), 180f, 180f)
            lineTo(14.3f, 8.9f)
            arcTo(RectF(8.45f, 8.05f, 15.55f, 15.15f), -49.6f, 279.2f)
            close()
        }
        val PULSE = path {
            moveTo(5.4f, 13.4f); lineTo(8.4f, 13.4f); lineTo(10.4f, 9.6f); lineTo(13.2f, 17.2f)
            lineTo(15.1f, 13.4f); lineTo(18.6f, 13.4f)
        }
        val PULSE_LEN = PathMeasure(PULSE, false)
        val BLADE = path {
            moveTo(12f, 12f); cubicTo(8.6f, 9.4f, 7.6f, 2f, 12.6f, 1.6f)
            cubicTo(17.6f, 1.5f, 16.4f, 7.2f, 12f, 12f); close()
        }
        val ROAD = path { moveTo(9.3f, 11.6f); lineTo(14.7f, 11.6f); lineTo(21f, 22f); lineTo(3f, 22f); close() }
        val PIN = path {
            moveTo(12f, 10.8f); cubicTo(9.6f, 8.2f, 8.4f, 6.4f, 8.4f, 4.6f)
            arcTo(RectF(8.4f, 1f, 15.6f, 8.2f), 180f, 180f)
            cubicTo(15.6f, 6.4f, 14.4f, 8.2f, 12f, 10.8f); close()
        }
        val CYLINDER = path {
            moveTo(5.9f, 11.4f); lineTo(5.9f, 4f); quadTo(5.9f, 1.8f, 8.1f, 1.8f)
            lineTo(15.9f, 1.8f); quadTo(18.1f, 1.8f, 18.1f, 4f); lineTo(18.1f, 11.4f)
        }
        val HOSE = path {
            moveTo(14.2f, 11.4f); lineTo(15.6f, 11.4f); quadTo(17.2f, 11.4f, 17.2f, 13f); lineTo(17.2f, 17.2f)
            quadTo(17.2f, 18.9f, 18.9f, 18.9f); quadTo(20.7f, 18.9f, 20.7f, 17.2f)
            lineTo(20.7f, 9.2f); lineTo(17f, 5.2f)
        }
    }
}

/**
 * Значок в карточке приборки: отдельный дочерний вид, чтобы его кадры не перерисовывали текст. Новых окон нет.
 *
 * Цикл ([postOnAnimationDelayed], не чаще 25 кадров в секунду) идёт, только пока вид показан, [animated] включён и в
 * данных есть процесс ([ClusterGlyph.moves]). Иначе — один статичный кадр.
 */
class ClusterGlyphView(
    context: Context,
    private val kind: Kind,
    private val animated: Boolean,
    skin: ClusterSkin
) : View(context) {

    private val painter = ClusterGlyphPainter(skin)
    private val base = skin.kindColor(kind)
    private var attached = false
    private var visibleNow = false
    private var running = false
    private val tick = Runnable { onTick() }

    var state: ClusterGlyph.State = ClusterGlyph.NO_DATA
        set(value) {
            if (field == value) return
            field = value
            invalidate()
            updateLoop()
        }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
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
        val want = animated && attached && visibleNow && ClusterGlyph.moves(kind, state)
        if (want == running) return
        running = want
        if (want) postOnAnimation(tick) else {
            removeCallbacks(tick)
            invalidate()
        }
    }

    private fun onTick() {
        if (!running) return
        invalidate()
        postOnAnimationDelayed(tick, ClusterGlyph.motionOf(kind)?.frameMs ?: return)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        val phase = if (running) ClusterGlyph.phase(kind, SystemClock.uptimeMillis(), System.currentTimeMillis())
        else ClusterGlyph.STATIC_PHASE
        painter.draw(canvas, kind, (width - size) / 2f, (height - size) / 2f, size, state, phase, base, running)
    }
}
