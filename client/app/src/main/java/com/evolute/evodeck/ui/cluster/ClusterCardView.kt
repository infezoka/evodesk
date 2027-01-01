package com.evolute.evodeck.ui.cluster

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.widget.FrameLayout
import com.evolute.evodeck.ui.cluster.ClusterWidget.Kind
import kotlin.math.roundToInt

/**
 * Рисует карточку целиком, кроме значка ([ClusterGlyphPainter]): он движется отдельно от текста. Один на слой `:cluster` и превью:
 * размеры — [ClusterCardStyle], тексты — [ClusterCardText].
 */
class ClusterCardPainter(private val skin: ClusterSkin = ClusterSkin.DEFAULT) {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val rect = RectF()
    private val brakePalette = BrakePalette.of(skin)
    private val doorPalette = DoorPalette.of(skin)
    private val door by lazy { DoorStatusPainter(doorPalette, FG) }
    private val tach = TachometerPainter(skin)

    fun drawTach(c: Canvas, w: Float, h: Float, frame: TachometerFrame) {
        tach.draw(c, w, h, frame)
    }
    private var glass: Shader? = null
    private var edge: Shader? = null
    private var shaderW = 0f
    private var shaderH = 0f
    private var shaderAccent = 0

    /** [pulse] — яркость открытых дверей, 1 — без пульсации. */
    fun draw(c: Canvas, w: Float, h: Float, d: ClusterCardContent, pulse: Float = 1f) {
        if (w <= 0f || h <= 0f) return
        if (d.kind == Kind.TACHO) {
            tach.draw(c, w, h, d.tach?.let(Tachometer::staticFrame) ?: TachometerFrame())
            return
        }
        val l = ClusterCardStyle.layout(d, w, h)
        val accent = skin.kindColor(d.kind)
        // Цвет события: педаль, рекуперация, открытая дверь.
        val event = when {
            d.kind == Kind.BRAKE && (d.brake == BrakeLampState.BRAKE || d.brake == BrakeLampState.REGEN) ->
                BrakeLamp.color(d.brake, brakePalette)
            d.kind == Kind.DOORS && d.doors?.anyOpen == true -> DoorStatus.accent(d.doors, d.moving, doorPalette)
            else -> null
        }
        drawGlass(c, w, h, accent, event, pulse)
        l.art?.let { a ->
            if (d.kind == Kind.DOORS) door.drawIcon(c, a.left, a.top, a.height, d.doors, d.moving, pulse)
        }
        // Состояние автостопов — вместо слова «Тормоз»: значок понятен и без него.
        if (l.featureSize > 0f) drawFeature(c, l, d) else if (l.labelSize > 0f) drawLabel(c, l, d, accent)
        drawValue(c, l, d, event)
        l.bar?.let { drawBar(c, it, d.bar, accent) }
    }

    private fun drawGlass(c: Canvas, w: Float, h: Float, accent: Int, event: Int?, pulse: Float) {
        if (glass == null || shaderW != w || shaderH != h || shaderAccent != accent) {
            glass = LinearGradient(0f, 0f, 0f, h, skin.cardTop, skin.cardBottom, Shader.TileMode.CLAMP)
            edge = LinearGradient(
                0f, 0f, w, 0f,
                intArrayOf(ClusterSkin.withAlpha(accent, 0), ClusterSkin.withAlpha(accent, 0x66), ClusterSkin.withAlpha(accent, 0)),
                null, Shader.TileMode.CLAMP
            )
            shaderW = w; shaderH = h; shaderAccent = accent
        }
        val r = ClusterCardStyle.RADIUS
        rect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f)
        // Альфа краски умножается на шейдер — держим непрозрачной.
        fill.color = 0xFF000000.toInt()
        fill.shader = glass
        c.drawRoundRect(rect, r, r, fill)
        fill.shader = null
        if (event != null) {
            fill.color = ClusterSkin.withAlpha(event, (0x18 * pulse).roundToInt())
            c.drawRoundRect(rect, r, r, fill)
        }
        stroke.strokeWidth = ClusterCardStyle.BORDER
        stroke.color = if (event != null) ClusterSkin.withAlpha(event, (0x70 * pulse).roundToInt())
        else ClusterSkin.withAlpha(skin.outline, 0x3D)
        c.drawRoundRect(rect, r, r, stroke)
        // Мягкий блик верхней кромки цветом типа данных.
        stroke.color = 0xFF000000.toInt()
        stroke.shader = edge
        c.drawLine(r, 1.5f, w - r, 1.5f, stroke)
        stroke.shader = null
    }

    private fun drawLabel(c: Canvas, l: ClusterCardStyle.Layout, d: ClusterCardContent, accent: Int) {
        // Значок рядом уже говорит о типе данных: вторая метка лишняя.
        val tick = l.art == null
        val left = if (tick) l.textLeft + ClusterCardStyle.TICK_W + ClusterCardStyle.TICK_GAP else l.labelLeft
        val avail = l.textRight - left
        if (tick) {
            fill.color = accent
            val cap = l.labelSize * 0.72f
            rect.set(l.textLeft, l.labelBaseline - cap, l.textLeft + ClusterCardStyle.TICK_W, l.labelBaseline)
            c.drawRoundRect(rect, 1.5f, 1.5f, fill)
        }
        text.typeface = medium
        text.fontFeatureSettings = null
        text.letterSpacing = 0.05f
        text.textSize = l.labelSize
        text.color = skin.muted
        val variants = d.labels.map { it.uppercase() }
        val s = variants.firstOrNull { text.measureText(it) <= avail } ?: variants.last()
        // Не помещается — сначала убираем разрядку, потом уменьшаем кегль.
        if (text.measureText(s) > avail) text.letterSpacing = 0f
        val wide = text.measureText(s)
        if (wide > avail) text.textSize = l.labelSize * avail / wide
        c.drawText(s, left, l.labelBaseline, text)
        text.letterSpacing = 0f
    }

    private fun drawFeature(c: Canvas, l: ClusterCardStyle.Layout, d: ClusterCardContent) {
        subPaint(l.featureSize)
        val s = d.feature.firstOrNull { text.measureText(it) <= l.textWidth } ?: d.feature.last()
        text.color = BrakeLamp.noteColor(s, brakePalette)
        val wide = text.measureText(s)
        if (wide > l.textWidth) text.textSize = l.featureSize * l.textWidth / wide
        c.drawText(s, if (l.centered) l.textLeft + (l.textWidth - text.measureText(s)) / 2f else l.textLeft, l.featureBaseline, text)
    }

    /** Низкая карточка без своей строки для автостопов: дописываем их к состоянию стопов, если помещаются. Стопы важнее. */
    private fun subText(l: ClusterCardStyle.Layout, d: ClusterCardContent): String? {
        val sub = d.sub ?: return null
        if (l.featureSize > 0f || l.centered || l.subInline || l.subSize <= 0f || d.feature.isEmpty()) return sub
        subPaint(l.subSize)
        return d.feature.map { "$sub · $it" }.firstOrNull { text.measureText(it) <= l.textWidth } ?: sub
    }

    private fun main(size: Float) {
        text.typeface = Typeface.DEFAULT_BOLD
        text.fontFeatureSettings = "tnum"
        text.textSize = size
    }

    private fun unit(size: Float) {
        text.typeface = medium
        text.textSize = size * ClusterCardStyle.UNIT_K
    }

    /** Ширина «число + единица» при кегле 100. */
    private fun width100(raw: String): Float {
        val v = ClusterCardText.split(raw)
        main(100f)
        val m = text.measureText(v.main)
        if (v.unit.isEmpty()) return m
        unit(100f)
        return m + 100f * ClusterCardStyle.UNIT_GAP_K + text.measureText(v.unit)
    }

    private fun drawValue(c: Canvas, l: ClusterCardStyle.Layout, d: ClusterCardContent, event: Int?) {
        // Узкие «Тормоз»/«Двери»: одна строка, коротко — главное (состояние стопов, замок не нужен).
        val brakeNote = d.sub.takeIf { d.kind == Kind.BRAKE }
        val variants = if (l.centered && brakeNote != null) listOf("${d.values.first()} · $brakeNote", brakeNote) else d.values
        var subW = 0f
        if (l.subInline && d.sub != null) {
            subPaint(l.subSize)
            subW = text.measureText(d.sub) + 16f
        }
        // Для картинок строка фиксирована, место под вторую не зависит от числа.
        val avail = (l.textWidth - subW).coerceAtLeast(l.textWidth * 0.4f)
        val sample = width100(ClusterCardText.sample(d.kind))
        fun sizeOf(s: String) = minOf(l.valueSize, 100f * avail / maxOf(sample, width100(s), 1f))
        val enough = minOf(ClusterCardStyle.READABLE_VALUE, l.valueSize)
        val s = variants.firstOrNull { sizeOf(it) >= enough - 0.01f } ?: variants.maxByOrNull { sizeOf(it) }!!
        val size = sizeOf(s)
        val v = ClusterCardText.split(s)
        val color = when {
            event != null -> event
            d.muted -> skin.muted
            else -> FG
        }
        // Меньший кегль остаётся на середине строки, а не прилипает к низу.
        val y = l.valueBaseline - (l.valueSize - size) * 0.355f
        val x = if (l.centered) l.textLeft + (l.textWidth - width100(s) * size / 100f) / 2f else l.textLeft
        main(size)
        text.color = color
        c.drawText(v.main, x, y, text)
        if (v.unit.isNotEmpty()) {
            val ux = x + text.measureText(v.main) + size * ClusterCardStyle.UNIT_GAP_K
            unit(size)
            text.color = skin.muted
            c.drawText(v.unit, ux, y, text)
        }
        val sub = subText(l, d)
        if (l.subSize <= 0f || sub == null) return
        subPaint(l.subSize)
        text.color = if (d.kind == Kind.BRAKE) BrakeLamp.noteColor(sub, brakePalette) else skin.muted
        val sw = text.measureText(sub)
        val room = if (l.subInline) subW else l.textWidth
        if (sw > room) text.textSize = l.subSize * room / sw
        c.drawText(sub, if (l.subInline) l.textRight - text.measureText(sub) else l.textLeft, l.subBaseline, text)
    }

    private fun subPaint(size: Float) {
        text.typeface = medium
        text.fontFeatureSettings = "tnum"
        text.textSize = size
    }

    private fun drawBar(c: Canvas, b: ClusterCardStyle.Box, fraction: Float?, color: Int) {
        val r = b.height / 2f
        fill.color = ClusterPalette.of(skin).line
        rect.set(b.left, b.top, b.right, b.bottom)
        c.drawRoundRect(rect, r, r, fill)
        val f = fraction ?: return
        if (f <= 0f) return
        fill.color = ClusterGauge.withAlpha(color, 0xD9)
        rect.right = b.left + (b.width * f.coerceAtMost(1f)).coerceAtLeast(b.height)
        c.drawRoundRect(rect, r, r, fill)
    }

    private companion object {
        const val FG = 0xFFEEF2FF.toInt()
    }
}

/**
 * Карточка в окне приборки (`:cluster`). Значок — дочерний [ClusterGlyphView]: его кадры не перерисовывают текст.
 * Двери пульсируют, только пока что-то открыто и [animated]. Касаний не принимает.
 */
class ClusterCardView(
    context: Context,
    private val kind: Kind,
    private val animated: Boolean,
    skin: ClusterSkin
) : FrameLayout(context) {

    private val painter = ClusterCardPainter(skin)
    private val glyph: ClusterGlyphView? = if (ClusterGlyph.has(kind)) ClusterGlyphView(context, kind, animated, skin) else null
    private val tachFilter: TachometerFilter? = if (kind == Kind.TACHO || kind == Kind.RPM) TachometerFilter() else null
    private val smoother: WidgetSmoother? = WidgetSmoothing.create(kind)
    private var lastSmoothDisplay: ClusterCardContent? = null
    private var lastTachFrame: TachometerFrame? = null
    private var attached = false
    private var visibleNow = false
    private var pulsing = false
    private var tachTicking = false
    private val tick = Runnable { onTick() }
    private val tachTick: Runnable = Runnable { onTachTick() }

    var content: ClusterCardContent = ClusterCardContent(kind)
        set(value) {
            val sm = smoother
            if (sm != null) {
                val now = SystemClock.uptimeMillis()
                sm.update(value.smooth, now)
                val display = WidgetSmoothing.apply(kind, value, sm.value(now))
                val changed = lastSmoothDisplay != display
                field = value
                lastSmoothDisplay = display
                glyph?.state = display.glyph
                contentDescription = value.description
                if (changed) {
                    placeGlyph(width, height)
                    invalidate()
                }
                return
            }
            val filter = tachFilter
            if (filter != null) {
                val snap = if (kind == Kind.RPM) value.engine ?: TachometerSnapshot() else value.tach ?: TachometerSnapshot()
                val now = SystemClock.uptimeMillis()
                filter.update(snap, now)
                val nextFrame = filter.step(now, resumeCap = animated)
                val prevFrame = lastTachFrame
                val visualChanged = prevFrame == null || !Tachometer.sameFrame(nextFrame, prevFrame)
                if (field == value) {
                    if (visualChanged) {
                        lastTachFrame = nextFrame
                        removeCallbacks(tachTick)
                        tachTicking = false
                        updateLoop()
                        invalidate()
                    }
                    return
                }
                lastTachFrame = nextFrame
                removeCallbacks(tachTick)
                tachTicking = false
            } else if (field == value) {
                return
            }
            field = value
            glyph?.state = value.glyph
            // Вторая строка появляется с данными и сдвигает значок.
            placeGlyph(width, height)
            contentDescription = value.description
            invalidate()
            updateLoop()
        }

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        contentDescription = content.description
        glyph?.let { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        placeGlyph(right - left, bottom - top)
    }

    private fun placeGlyph(w: Int, h: Int) {
        val g = glyph ?: return
        if (w <= 0 || h <= 0) return
        // Нет места под значок — его нет вовсе: значение важнее.
        val a = ClusterCardStyle.layout(content, w.toFloat(), h.toFloat()).art
        if (a == null) g.layout(0, 0, 0, 0)
        else g.layout(a.left.roundToInt(), a.top.roundToInt(), a.right.roundToInt(), a.bottom.roundToInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val sm = smoother
        if (sm != null) {
            val display = lastSmoothDisplay ?: WidgetSmoothing.apply(
                kind, content, sm.value(SystemClock.uptimeMillis())
            ).also { lastSmoothDisplay = it }
            glyph?.let { if (it.state != display.glyph) it.state = display.glyph }
            painter.draw(canvas, width.toFloat(), height.toFloat(), display, 1f)
            return
        }
        val filter = tachFilter
        if (filter != null) {
            val frame = lastTachFrame ?: filter.step(
                SystemClock.uptimeMillis(), resumeCap = animated
            ).also { lastTachFrame = it }
            if (kind == Kind.TACHO) {
                painter.drawTach(canvas, width.toFloat(), height.toFloat(), frame)
            } else {
                val display = Tachometer.rpmContent(content, frame, content.engine)
                glyph?.let { if (it.state != display.glyph) it.state = display.glyph }
                painter.draw(canvas, width.toFloat(), height.toFloat(), display, 1f)
            }
            return
        }
        painter.draw(
            canvas, width.toFloat(), height.toFloat(), content,
            if (pulsing) DoorStatus.pulse(SystemClock.uptimeMillis()) else 1f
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
        val want = attached && visibleNow && content.kind == Kind.DOORS && DoorStatus.pulses(content.doors, animated)
        if (want != pulsing) {
            pulsing = want
            if (want) postOnAnimation(tick) else {
                removeCallbacks(tick)
                invalidate()
            }
        }
        val wantTach = tachFilter != null && attached && visibleNow
        if (wantTach != tachTicking) {
            tachTicking = wantTach
            if (wantTach) postOnAnimationDelayed(tachTick, TACH_FRAME_MS)
            else removeCallbacks(tachTick)
        }
    }

    private fun onTick() {
        if (!pulsing) return
        invalidate()
        postOnAnimationDelayed(tick, DoorStatus.FRAME_MS)
    }

    private fun onTachTick() {
        if (!tachTicking) return
        val filter = tachFilter ?: return
        val now = SystemClock.uptimeMillis()
        val frame = filter.step(now, resumeCap = animated)
        val prev = lastTachFrame
        if (prev == null || !Tachometer.sameFrame(frame, prev)) {
            lastTachFrame = frame
            invalidate()
        }
        if (animated && !filter.isSettled()) {
            postOnAnimationDelayed(tachTick, TACH_FRAME_MS)
            return
        }
        val deadline = filter.nextDeadline(now)
        if (deadline != null) {
            postOnAnimationDelayed(tachTick, (deadline - now).coerceAtLeast(TACH_FRAME_MS))
            return
        }
        tachTicking = false
    }

    private companion object {
        const val TACH_FRAME_MS = 33L
    }
}
