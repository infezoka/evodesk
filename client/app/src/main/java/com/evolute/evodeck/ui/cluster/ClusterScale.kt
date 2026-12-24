package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.layout.Zone
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Масштаб виджетов приборки: хранимые rect остаются базовыми (валидация/перетаскивание),
 * а при отрисовке в редакторе и в слое :cluster прямоугольник масштабируется от центра.
 *
 * Два множителя:
 * - общий («Размер: N%» в сайдбаре, prefs `cluster_overlay/scale`) — [DEFAULT] 85%,
 *   как в 1.80, чтобы старые раскладки выглядели по-прежнему;
 * - свой у каждого виджета ([ClusterWidget.scale], ключ `"s"` в `cluster_layouts.json`),
 *   [WIDGET_DEFAULT] 100%, диапазон [WIDGET_MIN]…[WIDGET_MAX].
 *
 * Итоговый размер = базовый rect × общий × свой ([effective]). Увеличенный виджет может
 * выйти за свой rect, но не за экран: [effective] сдвигает его внутрь 1280×480.
 */
object ClusterScale {
    const val DEFAULT = 0.85f
    const val MIN = 0.5f
    const val MAX = 1.2f
    val CHOICES = listOf(0.6f, 0.7f, 0.8f, 0.85f, 0.9f, 1.0f)

    const val WIDGET_DEFAULT = 1.0f
    const val WIDGET_MIN = 0.5f
    const val WIDGET_MAX = 1.5f
    val WIDGET_CHOICES = listOf(0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1.0f, 1.1f, 1.2f, 1.3f, 1.4f, 1.5f)

    private const val SCREEN_W = 1280
    private const val SCREEN_H = 480

    fun normalize(v: Float): Float = if (v.isFinite() && v in MIN..MAX) v else DEFAULT

    fun percent(v: Float): Int = (normalize(v) * 100).roundToInt()

    fun next(cur: Float): Float {
        val c = normalize(cur)
        val i = CHOICES.indexOfFirst { abs(it - c) < 0.005f }
        return if (i < 0) CHOICES.firstOrNull { it > c } ?: CHOICES.first() else CHOICES[(i + 1) % CHOICES.size]
    }

    /** Свой масштаб виджета: вне диапазона/NaN → 100%. */
    fun normalizeWidget(v: Float): Float = if (v.isFinite() && v in WIDGET_MIN..WIDGET_MAX) v else WIDGET_DEFAULT

    fun widgetPercent(v: Float): Int = (normalizeWidget(v) * 100).roundToInt()

    /** Значение для ключа `"s"` в JSON: шаг 1%, без хвостов float (0.9, а не 0.8999…). */
    fun storedWidget(v: Float): Double = widgetPercent(v) / 100.0

    /** Следующий шаг своего размера: [step] = +1 больше, −1 меньше; на краях стоит. */
    fun stepWidget(cur: Float, step: Int): Float {
        val c = normalizeWidget(cur)
        val i = WIDGET_CHOICES.indexOfFirst { abs(it - c) < 0.005f }
        if (i < 0) {
            return if (step > 0) WIDGET_CHOICES.firstOrNull { it > c } ?: WIDGET_CHOICES.last()
            else WIDGET_CHOICES.lastOrNull { it < c } ?: WIDGET_CHOICES.first()
        }
        return WIDGET_CHOICES[(i + step).coerceIn(0, WIDGET_CHOICES.size - 1)]
    }

    /** Только уменьшение от центра (общий масштаб 1.80): не больше исходного rect. */
    fun scaled(rect: Zone, scale: Float, minW: Int = 64, minH: Int = 40): Zone {
        val s = normalize(scale)
        val w = (rect.width * s).roundToInt().coerceIn(minOf(minW, rect.width), rect.width)
        val h = (rect.height * s).roundToInt().coerceIn(minOf(minH, rect.height), rect.height)
        val cx = (rect.left + rect.right) / 2
        val cy = (rect.top + rect.bottom) / 2
        val l = cx - w / 2
        val t = cy - h / 2
        return Zone(l, t, l + w, t + h)
    }

    /**
     * Итоговый прямоугольник окна: rect × общий × свой, от центра rect. Не меньше
     * [minW]×[minH] (или самого rect, если он меньше), не больше экрана; если увеличенный
     * виджет вылез за край — сдвигается внутрь [screenW]×[screenH]. Чистая функция.
     */
    fun effective(
        rect: Zone,
        global: Float,
        widget: Float,
        minW: Int = 64,
        minH: Int = 40,
        screenW: Int = SCREEN_W,
        screenH: Int = SCREEN_H
    ): Zone {
        val s = normalize(global) * normalizeWidget(widget)
        val w = (rect.width * s).roundToInt()
            .coerceAtLeast(minOf(minW, rect.width)).coerceAtMost(screenW)
        val h = (rect.height * s).roundToInt()
            .coerceAtLeast(minOf(minH, rect.height)).coerceAtMost(screenH)
        val cx = (rect.left + rect.right) / 2
        val cy = (rect.top + rect.bottom) / 2
        val l = (cx - w / 2).coerceIn(0, screenW - w)
        val t = (cy - h / 2).coerceIn(0, screenH - h)
        return Zone(l, t, l + w, t + h)
    }
}
