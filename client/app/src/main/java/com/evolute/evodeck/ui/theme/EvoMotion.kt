package com.evolute.evodeck.ui.theme

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import com.evolute.evodeck.core.Journal

/**
 * Единая лента движения главного экрана. Одна на всё приложение, чтобы
 * карточки, кнопки и перестановки ощущались как один интерфейс.
 *
 * - [FAST] 100 мс, [MEDIUM] 150 мс, [SLOW] 220 мс — только для прозрачности,
 *   цвета и коротких появлений.
 * - позиция/перестановка — [position], нажатие — [press].
 * - кегль, размер и фон не анимируются: текст не «плывёт», раскладка не дёргается.
 */
object EvoMotion {
    const val FAST = 100
    const val MEDIUM = 150
    const val SLOW = 220

    /** Вход нажатия: быстро и без инерции, чтобы отклик читался как мгновенный. */
    const val PRESS_IN_MS = 60

    /** Масштаб нажатой карточки и отдельно — кнопки. */
    const val PRESS_CARD = 0.97f
    const val PRESS_BUTTON = 0.94f

    /** Цвет активной кнопки (было 250 мс — стало заметно отзывчивее). */
    const val COLOR_MS = MEDIUM

    /** Шкала/прогресс: медленнее текста, но без «догоняющей» инерции. */
    const val METER_MS = 400

    /** Появление и удаление карточки. */
    const val ADD_MS = 200
    const val REMOVE_MS = 120

    /** Перестановка/ресайз: мягкая пружина, без отскока за границы. */
    fun <T> position(): SpringSpec<T> = spring(dampingRatio = 0.85f, stiffness = 500f)

    /** Отпускание нажатия: короткая упругая пружина. */
    fun <T> press(): SpringSpec<T> = spring(dampingRatio = 0.6f, stiffness = 800f)

    private var warnedAnimationsOff = false

    /**
     * Система может полностью выключить анимации (`animator_duration_scale = 0`).
     * Настройку не трогаем, но один раз пишем причину в журнал — иначе «пустой»
     * интерфейс выглядит как баг.
     */
    fun warnIfAnimationsOff(scale: Float) {
        if (warnedAnimationsOff || scale > 0f) return
        warnedAnimationsOff = true
        Journal.line("Главный: анимации отключены системой (animator_duration_scale=0)")
    }
}

/**
 * Масштаб нажатия для `clickable`/`combinedClickable` с [interactionSource].
 * Значение читается только внутри `graphicsLayer`, поэтому кадры анимации не
 * пересобирают композицию карточки.
 */
@Composable
fun rememberPressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = EvoMotion.PRESS_CARD
): State<Float> {
    val pressed by interactionSource.collectIsPressedAsState()
    return animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = if (pressed) tween(EvoMotion.PRESS_IN_MS) else EvoMotion.press(),
        label = "pressScale"
    )
}
