package com.evolute.evodeck.ui.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.dp

/*
 * Удержание карточки для входа в режим правки главного экрана.
 *
 * Время. `combinedClickable` не принимает таймаут параметром, но берёт его из
 * LocalViewConfiguration своего узла. EditHoldArea подменяет это значение только внутри
 * карточки: тап, анимация нажатия и действия TalkBack остаются штатными.
 *
 * Сдвиг. Сам Compose отменяет долгое нажатие, только если палец вышел за край карточки или
 * жест забрал кто-то ещё. EditHold следит за сдвигом и второй раз проверяется при входе в
 * правку. События он не поглощает, поэтому ползунки и кнопки внутри карточек работают.
 */
internal class EditHold {
    private var tracking = false
    private var startX = 0f
    private var startY = 0f

    /** Палец сдвинулся или добавился второй: до отпускания в правку не входим. */
    var canceled = false
        private set

    /** Очередное событие: сколько пальцев на экране и где первый из них (px). */
    fun update(pressed: Int, x: Float, y: Float, slopPx: Float) {
        if (pressed <= 0) {
            tracking = false
            canceled = false
            return
        }
        if (!tracking) {
            tracking = true
            canceled = false
            startX = x
            startY = y
        }
        val dx = x - startX
        val dy = y - startY
        if (pressed > 1 || dx * dx + dy * dy > slopPx * slopPx) canceled = true
    }

    companion object {
        /** Удержание до входа в правку; у Android по умолчанию 400–500 мс. */
        const val HOLD_MS = 950L

        /** Допуск на дрожание пальца в машине: 24 dp ≈ 4 мм на экране ГУ. */
        const val SLOP_DP = 24f

        /** Если в системе (спец. возможности) задано больше — уважаем. */
        fun timeoutMs(systemMs: Long): Long = maxOf(systemMs, HOLD_MS)
    }
}

/** Наблюдает за пальцем, ничего не поглощая. Ставится на общий родитель карточек. */
internal fun Modifier.trackEditHold(hold: EditHold): Modifier = pointerInput(hold) {
    val slop = maxOf(viewConfiguration.touchSlop, EditHold.SLOP_DP.dp.toPx())
    awaitPointerEventScope {
        while (true) {
            val down = awaitPointerEvent(PointerEventPass.Initial).changes.filter { it.pressed }
            val p = down.firstOrNull()?.position
            hold.update(down.size, p?.x ?: 0f, p?.y ?: 0f, slop)
        }
    }
}

/**
 * Внутри [content] долгое нажатие срабатывает через [EditHold.HOLD_MS]. При [enabled] = false —
 * системное время: у «Климата» долгие нажатия кнопок свои, входа в правку там нет.
 */
@Composable
internal fun EditHoldArea(enabled: Boolean, content: @Composable () -> Unit) {
    val base = LocalViewConfiguration.current
    val config = remember(base, enabled) { if (enabled) EditHoldConfig(base) else base }
    CompositionLocalProvider(LocalViewConfiguration provides config, content = content)
}

private class EditHoldConfig(private val base: ViewConfiguration) : ViewConfiguration by base {
    override val longPressTimeoutMillis: Long
        get() = EditHold.timeoutMs(base.longPressTimeoutMillis)
}
