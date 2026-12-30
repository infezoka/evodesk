package com.evolute.evodeck.ui.cluster

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

class TachometerPainter(private val skin: ClusterSkin) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private val pointer = Path()
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val bold = Typeface.DEFAULT_BOLD

    private val arcColor = 0xFF2CA6C4.toInt()
    private val fg = 0xFFEEF2FF.toInt()
    private val redlineColor = 0xFFFF6B3D.toInt()
    private val brakeColor: Int get() = skin.danger

    fun draw(c: Canvas, w: Float, h: Float, frame: TachometerFrame) {
        if (w <= 0f || h <= 0f) return
        val r = min(w, h) * 0.46f
        val cx = w / 2f
        val cy = h / 2f
        val arcR = r * 0.86f

        fill.color = ClusterSkin.withAlpha(skin.cardBottom, 0xF2)
        c.drawCircle(cx, cy, r * 1.04f, fill)
        stroke.strokeWidth = r * 0.012f
        stroke.color = ClusterSkin.withAlpha(skin.outline, 0x80)
        c.drawCircle(cx, cy, r * 1.04f, stroke)

        val strokeW = r * 0.085f
        stroke.strokeWidth = strokeW
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.color = ClusterSkin.withAlpha(skin.outline, 0x55)
        drawArc(c, cx, cy, arcR, Tachometer.START_ANGLE, Tachometer.SWEEP_ANGLE)

        val redSweep = Tachometer.SWEEP_ANGLE * ((Tachometer.MAX_RPM - Tachometer.REDLINE_RPM) / Tachometer.MAX_RPM).toFloat()
        val redStart = Tachometer.START_ANGLE + Tachometer.SWEEP_ANGLE - redSweep
        stroke.color = ClusterSkin.withAlpha(redlineColor, 0x99)
        drawArc(c, cx, cy, arcR, redStart, redSweep)

        val rpm = frame.rpm?.takeIf { !it.isNaN() && it >= 0.0 }?.coerceAtMost(Tachometer.MAX_RPM)
        if (rpm != null) {
            val valueSweep = Tachometer.SWEEP_ANGLE * (rpm / Tachometer.MAX_RPM).toFloat()
            val toRed = Tachometer.SWEEP_ANGLE * (Tachometer.REDLINE_RPM / Tachometer.MAX_RPM).toFloat()
            stroke.strokeWidth = strokeW * 1.9f
            stroke.color = ClusterSkin.withAlpha(
                if (rpm <= Tachometer.REDLINE_RPM) arcColor else redlineColor, 0x30
            )
            drawArc(c, cx, cy, arcR, Tachometer.START_ANGLE, valueSweep)
            stroke.strokeWidth = strokeW
            if (rpm <= Tachometer.REDLINE_RPM) {
                stroke.color = arcColor
                drawArc(c, cx, cy, arcR, Tachometer.START_ANGLE, valueSweep)
            } else {
                stroke.color = arcColor
                drawArc(c, cx, cy, arcR, Tachometer.START_ANGLE, toRed)
                stroke.color = redlineColor
                drawArc(c, cx, cy, arcR, Tachometer.START_ANGLE + toRed, valueSweep - toRed)
            }
            stroke.strokeWidth = strokeW
        }

        drawTicks(c, cx, cy, r, arcR)
        if (rpm != null) drawPointer(c, cx, cy, r, arcR, Tachometer.angleFor(rpm), Tachometer.isRedline(rpm))

        drawReadout(c, cx, cy, r, frame)
    }

    private fun drawArc(c: Canvas, cx: Float, cy: Float, radius: Float, start: Float, sweep: Float) {
        if (sweep <= 0f) return
        rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        c.drawArc(rect, start, sweep, false, stroke)
    }

    private fun drawTicks(c: Canvas, cx: Float, cy: Float, r: Float, arcR: Float) {
        val count = (Tachometer.MAX_RPM / Tachometer.MINOR_RPM).toInt()
        for (i in 0..count) {
            val value = i * Tachometer.MINOR_RPM
            val angle = Tachometer.angleFor(value)
            val major = i % 4 == 0
            val len = r * if (major) 0.085f else 0.045f
            val rad = Math.toRadians(angle.toDouble())
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            val inner = arcR - len
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.strokeWidth = if (major) r * 0.022f else r * 0.012f
            stroke.color = if (value >= Tachometer.REDLINE_RPM) redlineColor
            else ClusterSkin.withAlpha(skin.muted, if (major) 0xDD else 0x88)
            c.drawLine(
                cx + cosA * inner, cy + sinA * inner,
                cx + cosA * arcR, cy + sinA * arcR,
                stroke
            )
            if (major && r * 0.09f >= 9f) {
                val labelR = arcR - r * 0.25f
                textPaint.typeface = medium
                textPaint.textSize = r * 0.09f
                textPaint.color = if (value >= Tachometer.REDLINE_RPM) redlineColor
                else ClusterSkin.withAlpha(skin.muted, 0xDD)
                val x = cx + cosA * labelR
                val y = cy + sinA * labelR + textPaint.textSize * 0.34f
                c.drawText((value / 1000).toInt().toString(), x, y, textPaint)
            }
        }
        stroke.strokeCap = Paint.Cap.BUTT
    }

    private fun drawPointer(c: Canvas, cx: Float, cy: Float, r: Float, arcR: Float, angle: Float, redline: Boolean) {
        c.save()
        c.rotate(angle, cx, cy)
        pointer.reset()
        pointer.moveTo(cx + arcR + r * 0.025f, cy)
        pointer.lineTo(cx + arcR - r * 0.18f, cy - r * 0.055f)
        pointer.lineTo(cx + arcR - r * 0.18f, cy + r * 0.055f)
        pointer.close()
        fill.color = if (redline) redlineColor else arcColor
        c.drawPath(pointer, fill)
        stroke.strokeWidth = r * 0.012f
        stroke.color = ClusterSkin.withAlpha(fg, 0xCC)
        c.drawPath(pointer, stroke)
        c.restore()
    }

    private fun drawReadout(c: Canvas, cx: Float, cy: Float, r: Float, frame: TachometerFrame) {
        val hasRpm = frame.rpm != null && frame.rpmText != "—"
        textPaint.typeface = bold
        textPaint.fontFeatureSettings = "tnum"
        textPaint.textSize = if (r < 42f) r * 0.44f else r * 0.31f
        textPaint.color = if (hasRpm) fg else ClusterSkin.withAlpha(skin.muted, 0xCC)
        c.drawText(frame.rpmText, cx, cy + textPaint.textSize * 0.24f, textPaint)
        if (r < 60f) return

        textPaint.typeface = medium
        textPaint.fontFeatureSettings = null
        textPaint.textSize = r * 0.095f
        textPaint.color = ClusterSkin.withAlpha(skin.muted, 0xEE)
        c.drawText(Tachometer.engineLabel(frame.engine), cx, cy + r * 0.31f, textPaint)

        val coolant = frame.coolant
        textPaint.textSize = r * 0.135f
        textPaint.color = when {
            coolant == null -> ClusterSkin.withAlpha(skin.muted, 0xCC)
            coolant < 60 -> skin.cool
            coolant > 105 -> redlineColor
            else -> skin.ok
        }
        c.drawText(coolant?.let { "$it°C" } ?: "—", cx, cy + r * 0.54f, textPaint)
        if (r < 72f) return

        drawBrake(c, cx, cy, r, frame.brake)
    }

    private fun drawBrake(c: Canvas, cx: Float, cy: Float, r: Float, brake: Boolean?) {
        val pillW = r * 0.64f
        val pillH = r * 0.17f
        val left = cx - pillW / 2f
        val top = cy + r * 0.68f
        val right = left + pillW
        val bottom = top + pillH
        rect.set(left, top, right, bottom)
        val active = brake == true
        fill.color = if (active) ClusterSkin.withAlpha(brakeColor, 0x33) else ClusterSkin.withAlpha(skin.cardBottom, 0)
        c.drawRoundRect(rect, pillH / 2f, pillH / 2f, fill)
        stroke.strokeWidth = r * 0.012f
        stroke.color = when {
            active -> brakeColor
            brake == null -> ClusterSkin.withAlpha(skin.muted, 0x55)
            else -> ClusterSkin.withAlpha(skin.outline, 0x66)
        }
        c.drawRoundRect(rect, pillH / 2f, pillH / 2f, stroke)
        textPaint.typeface = medium
        textPaint.textSize = r * 0.075f
        textPaint.color = when {
            active -> brakeColor
            brake == null -> ClusterSkin.withAlpha(skin.muted, 0xAA)
            else -> ClusterSkin.withAlpha(skin.muted, 0xCC)
        }
        val label = if (brake == null) "—" else "ТОРМОЗ"
        c.drawText(label, cx, top + pillH * 0.68f, textPaint)
    }
}
