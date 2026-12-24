package com.evolute.evodeck.ui.home

import android.os.SystemClock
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.charge.Cable
import com.evolute.evodeck.core.charge.ChargePhase
import com.evolute.evodeck.core.charge.ChargeState
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.delay
import kotlin.math.ceil

/** Что показать на карточке зарядки. Чистая функция, проверяется на JVM. */
internal object ChargeCard {
    /** Зарядка меняется медленно: короткая заминка потока не должна гасить карточку. */
    const val STALE_MS = 10_000L

    /** [big] — остаток времени или проценты, [note] — что это такое, [lines] — по убыванию важности. */
    data class View(val big: String, val note: String, val lines: List<String>, val known: Boolean = true)

    fun of(raw: Map<String, Double>, ageMs: Long?): View =
        view(ChargeState.of(if (ageMs != null && ageMs <= STALE_MS) raw else emptyMap()))

    fun view(s: ChargeState): View {
        val soc = s.soc?.let { "%.0f %%".format(it) }
        val remain = s.remainText
        val lines = buildList {
            s.phase?.let { add(it.title.replaceFirstChar(Char::uppercase)) }
            // Мощность батареи вне зарядки — расход на езду, это уже показывает «Батарея».
            if (s.active || s.phase == ChargePhase.SUPPLYING) s.packText?.let(::add)
            if (s.active && !s.dc) s.gridKw?.let { add("Из розетки ${ChargeState.one(it)} кВт") }
            if (!s.active && s.cable != null && s.cable != Cable.NONE) add("Кабель ${s.cable.title}")
        }
        return when {
            s.active && remain != null -> View(remain, listOfNotNull("до полной", soc).joinToString(" · "), lines)
            soc != null -> View(soc, "заряд ВВБ", lines)
            else -> View("—", ChargeState.NO_DATA, lines, known = false)
        }
    }

    /** Кегль крупной строки: влезает по ширине и оставляет место четырём строкам, а в тесноте — трём. */
    fun bigSp(sizes: CardSizes, text: String, w: Float, h: Float, fontScale: Float): Float {
        val room = h / fontScale / LINE
        val high = (room - sizes.labelSp * 4).takeIf { it >= COMFORT_SP } ?: (room - sizes.labelSp * 3)
        return minOf(sizes.heroSp, w / fontScale / (text.length.coerceAtLeast(4) * GLYPH), high).coerceAtLeast(CardScale.MIN_TEXT_SP)
    }

    /** Сколько строк под крупной помещается целиком: лишние не рисуем, а не режем пополам. */
    fun fitting(v: View, sizes: CardSizes, bigSp: Float, w: Float, h: Float, fontScale: Float): List<String> {
        val row = sizes.labelSp * LINE * fontScale
        var left = h - bigSp * LINE * fontScale - row + 0.5f
        return v.lines.takeWhile { left -= row * rows(it, sizes, w, fontScale); left >= 0f }
    }

    /** Строк под текст: просьба о P не должна потеряться в многоточии на 2×2. */
    fun rows(text: String, sizes: CardSizes, w: Float, fontScale: Float): Int =
        ceil(text.length * GLYPH * sizes.labelSp * fontScale / w).toInt().coerceIn(1, 2)

    /** Средняя ширина знака и высота строки к кеглю. */
    private const val GLYPH = 0.56f
    private const val LINE = 1.35f

    /** Мельче этого крупная строка перестаёт быть крупной. */
    private const val COMFORT_SP = 28f

    fun spoken(title: String, v: View): String = (listOf("$title: ${v.big}, ${v.note}") + v.lines).joinToString(", ")
}

/**
 * Зарядка ВВБ. Только показ: зарядкой карточка не управляет, порогов и тревожных цветов нет — об ошибках
 * и крышке порта предупреждает машина (docs/CHARGE-SYSTEM.md).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChargeWidget(
    w: HomeWidget,
    vehicle: VehicleGateway.State,
    onLongClick: () -> Unit
) {
    // Свежие образцы и так перерисовывают карточку; тикер нужен, когда они кончились.
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) {
            delay(2_000L)
            value = SystemClock.elapsedRealtime()
        }
    }
    val view = ChargeCard.of(vehicle.raw, BrakeDisplay.ageMs(vehicle.receivedAtMs, now))
    val title = w.title.ifBlank { "Зарядка" }
    val shape = RoundedCornerShape(CardScale.RADIUS_DP.dp)
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction)
    val bolt = remember { PathParser().parsePathString("M13 3 5.5 13.5H11L10 21l7.5-10.5H12z").toPath() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = press.value
                scaleY = press.value
            }
            .clip(shape)
            .background(EvoGlassGradient)
            .border(1.dp, EvoLine.copy(alpha = 0.9f), shape)
            .semantics { contentDescription = ChargeCard.spoken(title, view) }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = {},
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sizes = CardScale.of(maxWidth.value, maxHeight.value)
            val fontScale = LocalDensity.current.fontScale
            val bodyW = maxWidth.value - sizes.pad * 2
            val bodyH = maxHeight.value - sizes.pad * 2 - sizes.iconTileDp
            val bigSp = ChargeCard.bigSp(sizes, view.big, bodyW, bodyH, fontScale)
            Column(Modifier.fillMaxSize().padding(sizes.pad.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(sizes.iconTileDp.dp)
                            .clip(RoundedCornerShape((sizes.iconTileDp * 0.3f).dp))
                            .background(EvoAccent.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) { LineIcon(bolt, EvoAccent, (sizes.iconTileDp * 0.55f).dp) }
                    Spacer(Modifier.width(sizes.gap.dp))
                    Text(
                        title,
                        fontSize = sizes.titleSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Column(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.Center) {
                    Text(
                        view.big,
                        fontSize = bigSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (view.known) EvoFg else EvoMuted,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1
                    )
                    Text(view.note, fontSize = sizes.labelSp.sp, color = EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    ChargeCard.fitting(view, sizes, bigSp, bodyW, bodyH, fontScale).forEach {
                        Text(it, fontSize = sizes.labelSp.sp, color = EvoFg, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
