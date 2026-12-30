package com.evolute.evodeck.core.quick

import android.content.Context

/**
 * Яркость подсветки экрана ГУ: шкала 0…100.
 *
 * 0 — минимум железа, 100 — максимум ([ScreenBrightness]). Затемнение чёрным слоем — отдельный
 * регулятор «Затемнение» в «Быстрых тумблерах» и «Обслуживании» ([com.evolute.evodeck.core.dim.ScreenDim],
 * docs/EXTRA-DIM.md), поэтому шкала яркости его не включает.
 */
object HuBrightness {
    const val MIN = 0
    const val MAX = 100

    /** IO. Фактическая подсветка 0…100; null — не прочитана. */
    fun read(ctx: Context): Int? = ScreenBrightness.read(ctx)?.coerceIn(MIN, MAX)

    /** IO. Записать подсветку 0…100. */
    fun apply(ctx: Context, value: Int): BrightnessWrite =
        ScreenBrightness.apply(ctx, value.coerceIn(MIN, MAX))

    fun label(value: Int): String = "${value.coerceIn(MIN, MAX)}%"
}
