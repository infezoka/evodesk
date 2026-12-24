package com.evolute.evodeck.ui.home

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMotion
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.delay

/** Состояние педали тормоза для карточки. */
internal enum class BrakeState { PRESSED, RELEASED, UNKNOWN }

/**
 * Чистая модель карточки «Педаль тормоза» (без Android — тестируется на JVM).
 *
 * Источник — [VehicleGateway.State.brake] ([VehicleGateway.BRAKE_ID], 0/1) и
 * возраст последнего образца потока ([VehicleGateway.State.receivedAtMs]).
 * Нет сигнала или образец старше [STALE_MS] — «нет данных», и карточка **никогда**
 * не красится в красный: отсутствие данных не должно выглядеть как нажатый тормоз,
 * а застывшее «отпущен» — как подтверждённо свободная педаль.
 */
internal data class BrakeDisplay(
    val state: BrakeState,
    /** Крупная подпись. */
    val headline: String,
    /** Мелкая подпись под ней. */
    val caption: String
) {
    /** Красная подсветка — только при подтверждённом свежем нажатии. */
    val alert: Boolean get() = state == BrakeState.PRESSED

    /** Есть ли живые данные (для приглушения иконки). */
    val hasData: Boolean get() = state != BrakeState.UNKNOWN

    companion object {
        /**
         * Порог свежести образца, мс. Поток EvoCar идёт с периодом 200 мс
         * (`stream 200`), так что 2 с — это ~10 пропущенных строк: случайная
         * задержка ГУ не мигает «нет данных», а остановку/сон поток видно быстрее,
         * чем по сторожу сессии (5 с). У приборки порог 6 с, потому что она читает
         * `vehicle.json`, который пишется раз в секунду, — на телефонном потоке
         * такой запас не нужен.
         */
        const val STALE_MS = 2_000L

        /** Период тикера карточки: «нет данных» появится не позже STALE_MS + TICK_MS. */
        const val TICK_MS = 400L

        /** Возраст образца; null — образца нет. Отрицательный (тикер отстал) → 0. */
        fun ageMs(receivedAtMs: Long?, nowMs: Long): Long? =
            receivedAtMs?.takeIf { it > 0L }?.let { (nowMs - it).coerceAtLeast(0L) }

        fun of(brake: Boolean?, ageMs: Long?): BrakeDisplay = when {
            brake == null -> BrakeDisplay(BrakeState.UNKNOWN, "нет данных", "сигнал не пришёл")
            ageMs == null || ageMs > STALE_MS ->
                BrakeDisplay(BrakeState.UNKNOWN, "нет данных", "поток не обновляется")
            brake -> BrakeDisplay(BrakeState.PRESSED, "ТОРМОЗ", "нажат")
            else -> BrakeDisplay(BrakeState.RELEASED, "отпущен", "педаль свободна")
        }

        fun of(vehicle: VehicleGateway.State, nowMs: Long): BrakeDisplay =
            of(vehicle.brake, ageMs(vehicle.receivedAtMs, nowMs))
    }
}

/**
 * Раскладка карточки с учётом системного масштаба шрифта (чистая, без Compose).
 *
 * Текст в sp растёт вместе с `fontScale`, а карточка — нет. Поэтому:
 * - заголовок и крупная подпись уменьшаются так, чтобы влезать по ширине, но не ниже
 *   [MIN_TEXT_SP] (дальше — многоточие);
 * - нижняя подпись скрывается, если иначе педали остаётся меньше [MIN_PEDAL_SHARE]
 *   внутренней высоты.
 *
 * Ширина текста оценивается грубо (символ ≈ `EM_*` кегля): оценка нужна только для
 * выбора кегля, сам [Text] всё равно ограничен `maxLines = 1`.
 */
internal data class BrakeLayout(
    val wide: Boolean,
    val titleSp: Float,
    val headSp: Float,
    val captionSp: Float,
    val showCaption: Boolean,
    /** Оценка стороны педали, dp (для тестов; в UI педаль берёт фактическое место). */
    val pedalDp: Float,
    val pad: Float,
    val gap: Float
) {
    companion object {
        const val MIN_TEXT_SP = 12f
        const val MIN_PEDAL_SHARE = 0.3f
        private const val EM_HEAD = 0.62f
        private const val EM_TITLE = 0.56f
        private const val LINE = 1.25f

        private fun sane(v: Float, fallback: Float): Float =
            if (v.isNaN() || v.isInfinite() || v <= 0f) fallback else v

        fun of(
            widthDp: Float,
            heightDp: Float,
            fontScale: Float,
            title: String,
            headline: String
        ): BrakeLayout {
            val w = sane(widthDp, 1f)
            val h = sane(heightDp, 1f)
            val fs = sane(fontScale, 1f)
            val sizes = CardScale.of(w, h)
            val pad = sizes.pad
            val gap = sizes.gap
            val wide = w > h * 1.5f
            val innerW = (w - 2f * pad).coerceAtLeast(0f)
            val innerH = (h - 2f * pad).coerceAtLeast(0f)
            val textW = if (wide) ((innerW - gap) * 0.55f).coerceAtLeast(0f) else innerW

            fun fit(baseSp: Float, chars: Int, em: Float, width: Float): Float {
                val n = chars.coerceAtLeast(1)
                val limit = width / (n * em * fs)
                return minOf(baseSp, limit).coerceAtLeast(MIN_TEXT_SP)
            }

            // Подпись меньше hero: «ТОРМОЗ» на 2×2 должен помещаться в ширину.
            val headBase = (sizes.heroSp * 0.55f).coerceAtLeast(sizes.titleSp)
            val headSp = fit(headBase, headline.length, EM_HEAD, textW)
            val titleSp = fit(sizes.titleSp, title.length, EM_TITLE, innerW)
            val captionSp = sizes.labelSp

            // 1 sp = fontScale dp по высоте строки.
            val titleH = titleSp * fs * LINE + gap * 0.5f
            val headH = headSp * fs * LINE
            val capH = captionSp * fs * LINE
            val minPedal = innerH * MIN_PEDAL_SHARE

            val showCaption: Boolean
            val pedal: Float
            if (wide) {
                val rowH = (innerH - titleH).coerceAtLeast(0f)
                showCaption = headH + capH <= rowH
                pedal = minOf((innerW - gap) * 0.45f, rowH)
            } else {
                val withCaption = innerH - titleH - gap * 0.4f - headH - capH
                showCaption = withCaption >= minPedal
                pedal = minOf(innerW, if (showCaption) withCaption else withCaption + capH)
            }
            return BrakeLayout(
                wide = wide,
                titleSp = titleSp,
                headSp = headSp,
                captionSp = captionSp,
                showCaption = showCaption,
                pedalDp = pedal.coerceAtLeast(0f),
                pad = pad,
                gap = gap
            )
        }
    }
}

/**
 * Карточка «Педаль тормоза»: крупная линейная педаль и состояние словами, без чисел.
 *
 * - нажат — педаль и подпись [EvoDanger], педаль «утоплена» и залита, мягкое свечение;
 * - отпущен — спокойная педаль [EvoMuted], подпись [EvoOk];
 * - нет данных (нет сигнала или поток старше [BrakeDisplay.STALE_MS]) — приглушённая
 *   педаль, без красного. Тикер раз в [BrakeDisplay.TICK_MS] сам гасит карточку,
 *   если поток остановился и новые [VehicleGateway.State] не приходят.
 *
 * Масштаб — от меньшей стороны ([CardScale]) и `fontScale` ([BrakeLayout]); на широкой
 * карточке педаль слева, текст справа, иначе педаль сверху. Тап ничего не делает,
 * долгий тап — режим правки.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BrakeWidget(
    w: HomeWidget,
    vehicle: VehicleGateway.State,
    onLongClick: () -> Unit
) {
    // Свежие образцы и так перерисовывают карточку; тикер нужен, когда они кончились.
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) {
            delay(BrakeDisplay.TICK_MS)
            value = SystemClock.elapsedRealtime()
        }
    }
    val d = BrakeDisplay.of(vehicle, now)
    val spec = tween<Color>(EvoMotion.FAST)
    val pedalColor by animateColorAsState(
        targetValue = when (d.state) {
            BrakeState.PRESSED -> EvoDanger
            BrakeState.RELEASED -> EvoFg.copy(alpha = 0.78f)
            BrakeState.UNKNOWN -> EvoMuted.copy(alpha = 0.45f)
        },
        animationSpec = spec,
        label = "brakePedal"
    )
    val headColor by animateColorAsState(
        targetValue = when (d.state) {
            BrakeState.PRESSED -> EvoDanger
            BrakeState.RELEASED -> EvoOk
            BrakeState.UNKNOWN -> EvoMuted
        },
        animationSpec = spec,
        label = "brakeHead"
    )
    val borderColor by animateColorAsState(
        targetValue = if (d.alert) EvoDanger.copy(alpha = 0.85f) else EvoLine.copy(alpha = 0.9f),
        animationSpec = spec,
        label = "brakeBorder"
    )

    val title = w.title.ifBlank { "Педаль тормоза" }
    val shape = RoundedCornerShape(CardScale.RADIUS_DP.dp)
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction)
    val fontScale = LocalDensity.current.fontScale
    // Отдельное имя: внутри блока семантики `onLongClick` — это ещё и расширение receiver'а.
    val enterEdit = onLongClick
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = press.value
                scaleY = press.value
            }
            .clip(shape)
            .background(EvoGlassGradient)
            .border(if (d.alert) 2.dp else 1.dp, borderColor, shape)
            // Стоит ВЫШЕ combinedClickable: стирает его onClick/role, чтобы TalkBack
            // читал одно описание и не предлагал пустое «активировать».
            .clearAndSetSemantics {
                contentDescription = "$title: ${d.headline}, ${d.caption}"
                this.onLongClick(label = "Режим правки") {
                    enterEdit()
                    true
                }
            }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = {},
                onLongClick = enterEdit
            )
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val l = BrakeLayout.of(maxWidth.value, maxHeight.value, fontScale, title, d.headline)
            Column(Modifier.fillMaxSize().padding(l.pad.dp)) {
                Text(
                    title,
                    fontSize = l.titleSp.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = EvoFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height((l.gap * 0.5f).dp))
                if (l.wide) {
                    Row(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BoxWithConstraints(
                            modifier = Modifier.fillMaxHeight().weight(0.45f),
                            contentAlignment = Alignment.Center
                        ) {
                            BrakePedal(d, pedalColor, minOf(maxWidth, maxHeight))
                        }
                        Spacer(Modifier.width(l.gap.dp))
                        BrakeTexts(d, headColor, l, Modifier.weight(0.55f))
                    }
                } else {
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        BrakePedal(d, pedalColor, minOf(maxWidth, maxHeight))
                    }
                    Spacer(Modifier.height((l.gap * 0.4f).dp))
                    BrakeTexts(d, headColor, l, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun BrakeTexts(
    d: BrakeDisplay,
    headColor: Color,
    l: BrakeLayout,
    modifier: Modifier
) {
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Text(
            d.headline,
            fontSize = l.headSp.sp,
            fontWeight = if (d.alert) FontWeight.Bold else FontWeight.SemiBold,
            color = headColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (l.showCaption) {
            Text(
                d.caption,
                fontSize = l.captionSp.sp,
                color = EvoMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Педаль в квадрате [side]: рычаг с осью и площадка с рифлением; нажатая — ниже и залита. */
@Composable
private fun BrakePedal(d: BrakeDisplay, color: Color, side: Dp) {
    val pressed = d.alert
    val path = remember(pressed) { BrakePedalPath.of(pressed) }
    val pad = remember(pressed) { BrakePedalPath.pad(pressed) }
    Canvas(Modifier.size(side.coerceAtLeast(0.dp))) {
        val min = size.minDimension
        if (min <= 0f) return@Canvas
        val k = min / 24f
        if (pressed) {
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(EvoDanger.copy(alpha = 0.32f), Color.Transparent),
                    center = center,
                    radius = min / 2f
                ),
                radius = min / 2f
            )
        }
        scale(k, k, pivot = Offset.Zero) {
            if (pressed) {
                drawRoundRect(
                    color = color.copy(alpha = 0.22f),
                    topLeft = Offset(pad.left, pad.top),
                    size = pad.size,
                    cornerRadius = CornerRadius(BrakePedalPath.PAD_R)
                )
            }
            drawPath(
                path,
                color,
                style = Stroke(width = 1.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }
    }
}

/** Геометрия педали в координатах 24×24 (как [LineIcons]). */
private object BrakePedalPath {
    const val PAD_R = 2.4f
    private const val PRESS_SHIFT = 1.4f

    fun pad(pressed: Boolean): Rect {
        val dy = if (pressed) PRESS_SHIFT else 0f
        return Rect(6.5f, 8.6f + dy, 17.5f, 20.6f + dy)
    }

    fun of(pressed: Boolean): Path {
        val dy = if (pressed) PRESS_SHIFT else 0f
        val p = pad(pressed)
        return Path().apply {
            // Ось рычага.
            addOval(Rect(Offset(12f, 3.6f), 1.5f))
            // Рычаг от оси к площадке (при нажатии длиннее).
            moveTo(12f, 5.1f)
            lineTo(12f, p.top)
            // Площадка.
            addRoundRect(RoundRect(p, CornerRadius(PAD_R)))
            // Рифление.
            for (y in floatArrayOf(11.8f, 14.6f, 17.4f)) {
                moveTo(9.2f, y + dy)
                lineTo(14.8f, y + dy)
            }
        }
    }
}
