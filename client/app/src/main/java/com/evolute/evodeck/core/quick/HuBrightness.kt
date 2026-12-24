package com.evolute.evodeck.core.quick

import android.content.Context
import com.evolute.evodeck.core.dim.ScreenDim
import kotlinx.coroutines.flow.Flow

/**
 * Одна шкала яркости экрана ГУ: [MIN]…100.
 *
 * 0…100 — подсветка, как в штатных настройках ([ScreenBrightness]). Подсветка 0 — это минимум железа, а не чёрный
 * экран: ночью он всё ещё яркий. Поэтому ниже нуля шкала продолжается чёрным слоем ([ScreenDim]) при подсветке 0:
 * каждый шаг — [STEP] % слоя, −10 — 90 %, самое тёмное, что разрешает EvoDeck.
 *
 * Приборки это не касается: её слой рисует QNX, поверх него EvoDeck рисовать не может.
 */
object HuBrightness {
    const val MIN = -10
    const val STEP = ScreenDim.MAX_PERCENT / -MIN

    /** Процент чёрного слоя для значения шкалы. */
    fun layerFor(value: Int): Int = if (value < 0) -value.coerceAtLeast(MIN) * STEP else 0

    /** Подсветка для значения шкалы. */
    fun backlightFor(value: Int): Int = value.coerceIn(0, 100)

    /**
     * Значение шкалы по факту: ниже нуля — только когда подсветка 0 и слой есть. Слой при ненулевой подсветке
     * включён из «Обслуживания» отдельно, шкалу он не сдвигает.
     */
    fun shown(backlight: Int?, layer: Int): Int? = when {
        backlight == null -> null
        backlight > 0 || !ScreenDim.isActive(layer) -> backlight
        else -> -((layer + STEP - 1) / STEP).coerceIn(1, -MIN)
    }

    /** Снимать ли слой, когда выбрали [value] ≥ 0: только если он был продолжением шкалы. */
    fun dropsLayer(value: Int, shownBefore: Int?): Boolean = value >= 0 && shownBefore != null && shownBefore < 0

    /** Слой меняют и из других мест: кнопка на слое, «Обслуживание», расписание. */
    fun changes(ctx: Context): Flow<Int?> = ScreenDim.flow(ctx)

    /** IO. */
    fun read(ctx: Context): Int? = shown(ScreenBrightness.read(ctx), ScreenDim.load(ctx))

    /** IO. Темнее — сначала подсветка, потом слой; светлее — наоборот: экран не мигает лишним светом. */
    fun apply(ctx: Context, value: Int): BrightnessWrite {
        val v = value.coerceIn(MIN, 100)
        if (v < 0 && !ScreenDim.canOverlay(ctx)) {
            val w = ScreenBrightness.apply(ctx, 0)
            return BrightnessWrite(w.percent, w.error ?: "ГУ: темнее 0 нужен доступ «поверх других окон»")
        }
        val choice = ScreenDim.choices
        if (v >= 0 && dropsLayer(v, read(ctx))) ScreenDim.off(ctx)
        val w = ScreenBrightness.apply(ctx, backlightFor(v))
        if (v >= 0) return w
        // Слой при ненулевой подсветке шкала не увидела бы и не сняла: не ставим и говорим почему.
        if (w.percent != 0) return BrightnessWrite(w.percent, w.error ?: "ГУ: подсветка не дошла до 0, слой не включён")
        // Пока писали подсветку, слой сняли кнопкой или выбрали другой: последний выбор важнее.
        if (ScreenDim.choices != choice) return BrightnessWrite(shown(0, ScreenDim.load(ctx)), w.error)
        val r = ScreenDim.apply(ctx, layerFor(v))
        return BrightnessWrite(shown(0, ScreenDim.load(ctx)), w.error ?: ScreenDim.errorText(r))
    }

    fun label(value: Int): String = if (value < 0) "−${-value}" else "$value%"
}
