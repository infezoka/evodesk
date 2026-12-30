package com.evolute.evodeck.ui.cluster

import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.ui.graphics.asAndroidPath
import com.evolute.evodeck.ui.theme.EvoIcon
import com.evolute.evodeck.ui.theme.EvoIcons

/** Иконка из [EvoIcons] на обычном Canvas: слой приборки рисуется без Compose. На экранах — `LineIcon`. */
class EvoIconPainter {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = EvoIcons.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    /** Квадрат [size]×[size] с левым верхним углом в [x], [y]. */
    fun draw(c: Canvas, icon: EvoIcon, x: Float, y: Float, size: Float, color: Int) {
        c.save()
        c.translate(x, y)
        c.scale(size / EvoIcons.GRID, size / EvoIcons.GRID)
        icon.solidPath?.let { fill.color = color; c.drawPath(it.asAndroidPath(), fill) }
        icon.strokePath?.let { stroke.color = color; c.drawPath(it.asAndroidPath(), stroke) }
        c.restore()
    }
}
