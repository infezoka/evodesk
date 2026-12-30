package com.evolute.evodeck.ui.home

import kotlin.math.roundToInt

/**
 * Класс карточки по её меньшей стороне (dp). Порог класса — только для выбора
 * раскладки: содержимое внутри класса считается непрерывной формулой.
 *
 * N < 200 (1×1, 2×1) · C 200…330 (2×2, 3×2, 6×2) · R 330…700 (6×3) · W ≥ 700.
 */
internal enum class CardClass {
    NARROW, COMPACT, REGULAR, WIDE;

    companion object {
        fun of(minSideDp: Float): CardClass = when {
            minSideDp < 200f -> NARROW
            minSideDp < 330f -> COMPACT
            minSideDp < 700f -> REGULAR
            else -> WIDE
        }
    }
}

/**
 * Единый масштаб карточки: все кегли и dp-размеры считаются от её фактической
 * меньшей стороны, поэтому 1×1, 2×2 и 6×3 выглядят как одна система, а не как
 * три разных виджета.
 *
 * Формула: `s = ((minSide − 113) / 250)`, зажато в 0…1; значение = lerp(min, max, s).
 * Кегли округляются до целого sp и никогда не опускаются ниже 13 sp.
 */
internal data class CardSizes(
    val cardClass: CardClass,
    val minSide: Float,
    /** s из формулы: 0 — мелкая карточка, 1 — крупная. */
    val scale: Float,
    /** 1×1 / 2×1: плитка без меты и статистики. */
    val compact: Boolean,
    val pad: Float,
    val gap: Float,
    val radius: Float,
    val titleSp: Float,
    val labelSp: Float,
    val heroSp: Float,
    val unitSp: Float,
    val statKeySp: Float,
    val statValueSp: Float,
    /** Линейная иконка в плитке обычной карточки. */
    val iconTileDp: Float,
    /** Иконка плитки 1×1. */
    val icon1x1Dp: Float,
    /** Иконка приложения (папка / быстрый запуск). */
    val appIconDp: Float,
    /** Минимальная сторона кнопки действия. */
    val actionMinDp: Float,
    /** Высота строки шапки карточки. */
    val headerRowDp: Float,
    /** Толщина шкалы (Meter). */
    val meterDp: Float
) {
    /** Обложка медиа: `min(ch, 0.42·cw)`, 88…200 dp. */
    fun coverDp(cardWidth: Float, cardHeight: Float): Float =
        minOf(cardHeight, cardWidth * 0.42f).coerceIn(88f, 200f)
}

internal object CardScale {
    const val FORMULA_MIN = 113f
    const val FORMULA_SPAN = 250f

    /** Радиус скругления один на все карточки. */
    const val RADIUS_DP = 22f

    /** Иконка плитки 1×1 — фиксированная: на такой карточке важнее читаемость. */
    const val ICON_1X1_DP = 44f

    /** 2×1 — «широкая строка»: иконка, заголовок с подписью слева, значение справа. */
    const val WIDE_ROW_ICON_DP = 48f
    const val WIDE_ROW_TITLE_SP = 18f
    const val WIDE_ROW_VALUE_SP = 32f

    /** Минимальный кегль любого текста на карточке. */
    const val MIN_TEXT_SP = 13f

    /** Доля от меньшей стороны → 0…1. */
    fun share(minSideDp: Float): Float =
        ((minSideDp - FORMULA_MIN) / FORMULA_SPAN).coerceIn(0f, 1f)

    fun of(widthDp: Float, heightDp: Float): CardSizes =
        of(minOf(widthDp, heightDp))

    fun of(minSideDp: Float): CardSizes {
        val side = minSideDp.coerceAtLeast(1f)
        val s = share(side)
        fun dp(min: Float, max: Float): Float = min + (max - min) * s
        fun sp(min: Float, max: Float): Float =
            (min + (max - min) * s).roundToInt().toFloat().coerceAtLeast(MIN_TEXT_SP)
        val hero = dp(32f, 80f)
        return CardSizes(
            cardClass = CardClass.of(side),
            minSide = side,
            scale = s,
            compact = CardClass.of(side) == CardClass.NARROW,
            pad = dp(12f, 24f),
            gap = dp(8f, 16f),
            radius = RADIUS_DP,
            titleSp = sp(16f, 26f),
            labelSp = sp(13f, 17f),
            heroSp = (hero.roundToInt().toFloat()).coerceAtLeast(MIN_TEXT_SP),
            unitSp = (hero * 0.45f).roundToInt().toFloat().coerceAtLeast(MIN_TEXT_SP),
            statKeySp = sp(13f, 15f),
            statValueSp = sp(16f, 24f),
            iconTileDp = dp(32f, 56f).roundToInt().toFloat(),
            icon1x1Dp = ICON_1X1_DP,
            appIconDp = dp(56f, 96f).roundToInt().toFloat(),
            actionMinDp = dp(88f, 112f).roundToInt().toFloat(),
            headerRowDp = (sp(16f, 26f) * 1.6f).roundToInt().toFloat(),
            meterDp = dp(4f, 8f)
        )
    }
}

/** Сдвиг карточки для FLIP: насколько она ещё «стоит» на старой клетке (px). */
internal data class FlipShift(val dx: Float, val dy: Float)

/**
 * FLIP-смещение при перестановке: сетка уже поставила карточку в новую клетку,
 * а рисуем её ещё на старой, затем анимируем смещение к нулю.
 */
internal fun flipShift(
    oldCol: Int,
    oldRow: Int,
    newCol: Int,
    newRow: Int,
    stepX: Float,
    stepY: Float
): FlipShift = FlipShift((oldCol - newCol) * stepX, (oldRow - newRow) * stepY)
