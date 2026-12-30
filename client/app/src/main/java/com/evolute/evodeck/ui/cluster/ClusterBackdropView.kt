package com.evolute.evodeck.ui.cluster

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/**
 * Чистые параметры фона приборки EvoDeck (без Android) — для тестов.
 * Фон рисует [ClusterBackdropView] на дисплее приборки 1280×480.
 */
object ClusterBackdropSpec {
    const val STARS = 64
    const val TOP = 0xFF05070E.toInt()
    const val BOTTOM = 0xFF0E1430.toInt()
    const val AURORA_A = 0x337A4FC8
    const val AURORA_B = 0x2260C8FF

    /**
     * Прозрачные «окна» фона: карта навигатора и медиа/звонок штатной приборки
     * (`LayoutSpec.STOCK_MAP`, `STOCK_CALL` — он охватывает и медиа). Без них
     * полноэкранный фон закрывал карту (жалоба 1.81: «запуск приборки скрывает карту»).
     */
    val HOLES: List<com.evolute.evodeck.layout.Zone> = listOf(
        com.evolute.evodeck.layout.LayoutSpec.STOCK_MAP,
        com.evolute.evodeck.layout.LayoutSpec.STOCK_CALL
    )

    /** Детерминированные координаты звёзд 0..1 (x,y,яркость), по 3 на звезду. */
    fun stars(): FloatArray = FloatArray(STARS * 3).also { out ->
        var seed = 20261219L
        for (i in 0 until STARS) {
            seed = seed * 6364136223846793005L + 1442695040888963407L
            out[i * 3] = ((seed ushr 33) % 1000L) / 1000f
            seed = seed * 6364136223846793005L + 1442695040888963407L
            out[i * 3 + 1] = ((seed ushr 33) % 1000L) / 1000f
            seed = seed * 6364136223846793005L + 1442695040888963407L
            out[i * 3 + 2] = 0.25f + ((seed ushr 33) % 750L) / 1000f
        }
    }
}

/**
 * Фон приборки EvoDeck: тёмный градиент, звёзды и мягкие авроры. Это
 * статический View, который лежит ниже карточек в окне дисплея 1; не заменяет
 * QNX-спидометр/передачу/лампы (они выше Android-слоя).
 */
class ClusterBackdropView(
    context: Context,
    /** Палитра фона (см. [ClusterSkin]); по умолчанию — исходный «Космос». */
    private val skin: ClusterSkin = ClusterSkin.DEFAULT,
    /**
     * «Окна» в фоне в координатах 1280×480: там фон не рисуется (окно TRANSLUCENT,
     * пиксели прозрачны), и видно штатные Android-окна приборки под слоем — карту
     * навигатора и медиа/звонок. См. [ClusterBackdropSpec.HOLES].
     */
    private val holes: List<com.evolute.evodeck.layout.Zone> = ClusterBackdropSpec.HOLES
) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stars = ClusterBackdropSpec.stars()
    private val rect = RectF()

    /**
     * Закрывать штатную зону звонка/медиа (STOCK_CALL) фоном EvoDeck. На звонке
     * выключается из ClusterOverlayService, чтобы не закрыть экран звонка.
     */
    var coverCallZone: Boolean = true

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
        isClickable = false
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Дыры — под карту и звонок. Медиа-зону оставлять прозрачной нельзя:
        // под окном media.listen (2039) QNX-приборка рисует свою серую плашку
        // (весь квадрат STOCK_CALL, а не только окно 240×232), и она видна как
        // «рамка» вокруг музыки. Закрашиваем весь STOCK_CALL фоном EvoDeck —
        // окно media.listen выше и рисует трек поверх. На звонке coverCallZone=false.
        val save = canvas.save()
        val kx = w / com.evolute.evodeck.layout.LayoutSpec.CLUSTER.width
        val ky = h / com.evolute.evodeck.layout.LayoutSpec.CLUSTER.height
        for (z in holes) {
            canvas.clipOutRect(z.left * kx, z.top * ky, z.right * kx, z.bottom * ky)
        }
        drawBackdrop(canvas, w, h)
        canvas.restoreToCount(save)

        if (coverCallZone) {
            val call = com.evolute.evodeck.layout.LayoutSpec.STOCK_CALL
            val saveCall = canvas.save()
            canvas.clipRect(call.left * kx, call.top * ky, call.right * kx, call.bottom * ky)
            drawBackdrop(canvas, w, h)
            canvas.restoreToCount(saveCall)
        }
    }

    private fun drawBackdrop(canvas: Canvas, w: Float, h: Float) {
        // После первого прохода в fill.alpha остаётся альфа орбит (0x1E); без сброса
        // второй проход (закраска STOCK_CALL) рисовал фон полупрозрачным и темнее.
        fill.alpha = 255
        fill.style = Paint.Style.FILL
        fill.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(skin.bgTop, skin.bgBottom),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = null

        // Две мягкие авроры — как в основном интерфейсе, но статично (без тиков).
        glow.shader = RadialGradient(
            w * 0.22f, h * 0.18f, w * 0.48f,
            intArrayOf(skin.auroraA, 0x00000000),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glow)
        glow.shader = RadialGradient(
            w * 0.86f, h * 0.88f, w * 0.42f,
            intArrayOf(skin.auroraB, 0x00000000),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glow)
        glow.shader = null

        // Звёзды.
        fill.color = ClusterSkin.withAlpha(skin.star, 0xFF)
        val d = resources.displayMetrics.density
        for (i in 0 until ClusterBackdropSpec.STARS) {
            val x = stars[i * 3] * w
            val y = stars[i * 3 + 1] * h
            val a = stars[i * 3 + 2]
            fill.alpha = (a * 130f).toInt().coerceIn(20, 150)
            canvas.drawCircle(x, y, (if (i % 9 == 0) 1.5f else 0.9f) * d, fill)
        }
        fill.alpha = 255

        // Тонкие орбиты в правом нижнем углу.
        fill.style = Paint.Style.STROKE
        fill.strokeWidth = 1.2f * d
        fill.color = ClusterSkin.withAlpha(skin.orbit, 0x2E)
        rect.set(w * 0.55f, h * 0.58f, w * 1.06f, h * 1.55f)
        canvas.drawOval(rect, fill)
        fill.color = ClusterSkin.withAlpha(skin.orbit2, 0x1E)
        rect.set(w * 0.38f, h * 0.86f, w * 0.98f, h * 1.95f)
        canvas.drawOval(rect, fill)
    }
}
