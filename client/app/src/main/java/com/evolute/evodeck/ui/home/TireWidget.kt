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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.tires.Tire
import com.evolute.evodeck.core.tires.TireState
import com.evolute.evodeck.core.tires.Wheel
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.delay

/** Что показать на карточке шин. Чистая функция, проверяется на JVM. */
internal object TireCard {
    /** Шины меняются медленно: короткая заминка потока не должна гасить карточку. */
    const val STALE_MS = 10_000L

    /** Поток встал или ещё не приходил — все колёса без данных: старое число выглядело бы живым. */
    fun of(raw: Map<String, Double>, ageMs: Long?): TireState =
        TireState.of(if (ageMs != null && ageMs <= STALE_MS) raw else emptyMap())

    /** Под давлением — температура, а если датчик сообщил не «1», то его слова. */
    fun note(t: Tire): String = t.status?.takeIf { it != 1 }?.let(Tire.STATUS::get) ?: t.tempText

    /** Кегль давления: «2.25 бар» по ширине колеса и две строки по высоте ряда при любом масштабе шрифта. */
    fun numberSp(sizes: CardSizes, cellW: Float, rowH: Float, fontScale: Float): Float = minOf(
        sizes.statValueSp * 1.5f,
        (cellW / fontScale - sizes.labelSp * 2f) / 2.4f,
        rowH / fontScale / LINE - sizes.labelSp
    ).coerceAtLeast(CardScale.MIN_TEXT_SP)

    /** Высота строки к кеглю. */
    private const val LINE = 1.35f

    /** Уже этого подпись «перёд сверху» вытеснила бы заголовок. */
    const val HINT_MIN_DP = 300f

    fun spoken(title: String, s: TireState): String =
        title + Wheel.entries.joinToString(prefix = ": ") { "${it.title.lowercase()} ${s[it].pressureText}, ${note(s[it])}" }
}

/**
 * Шины, вид сверху: перёд в верхнем ряду. Только показ того, что прислала машина: ни порогов, ни тревожных
 * цветов — о низком давлении и перегреве предупреждает приборка (docs/VEHICLE-SIGNALS.md, «Шины»).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TireWidget(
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
    val tires = TireCard.of(vehicle.raw, BrakeDisplay.ageMs(vehicle.receivedAtMs, now))
    val title = w.title.ifBlank { "Шины" }
    val shape = RoundedCornerShape(CardScale.RADIUS_DP.dp)
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction)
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
            .semantics { contentDescription = TireCard.spoken(title, tires) }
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
            val headGap = sizes.gap * 0.5f
            val numberSp = TireCard.numberSp(
                sizes,
                cellW = (maxWidth.value - sizes.pad * 2 - sizes.gap) / 2,
                rowH = (maxHeight.value - sizes.pad * 2 - sizes.iconTileDp - headGap) / 2,
                fontScale = LocalDensity.current.fontScale
            )
            val hint = maxWidth.value >= TireCard.HINT_MIN_DP
            Column(Modifier.fillMaxSize().padding(sizes.pad.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(sizes.iconTileDp.dp)
                            .clip(RoundedCornerShape((sizes.iconTileDp * 0.3f).dp))
                            .background(EvoAccent.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) { LineIcon(LineIcons.gauge, EvoAccent, (sizes.iconTileDp * 0.55f).dp) }
                    Spacer(Modifier.width(sizes.gap.dp))
                    Text(
                        title,
                        fontSize = sizes.titleSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (hint) Text("перёд сверху", fontSize = sizes.labelSp.sp, color = EvoMuted, maxLines = 1)
                }
                Spacer(Modifier.height(headGap.dp))
                WheelRow(tires[Wheel.LF], tires[Wheel.RF], sizes, numberSp, Modifier.weight(1f))
                WheelRow(tires[Wheel.LR], tires[Wheel.RR], sizes, numberSp, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun WheelRow(left: Tire, right: Tire, sizes: CardSizes, numberSp: Float, modifier: Modifier) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(sizes.gap.dp)
    ) {
        WheelCell(left, sizes, numberSp, Modifier.weight(1f))
        WheelCell(right, sizes, numberSp, Modifier.weight(1f))
    }
}

@Composable
private fun WheelCell(t: Tire, sizes: CardSizes, numberSp: Float, modifier: Modifier) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                t.pressureNumber ?: Tire.NONE,
                fontSize = numberSp.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (t.pressureNumber == null) EvoMuted else EvoFg,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1
            )
            if (t.pressureNumber != null) Text(
                Tire.UNIT,
                fontSize = sizes.labelSp.sp,
                color = EvoMuted,
                maxLines = 1,
                modifier = Modifier.padding(start = 4.dp, bottom = 3.dp)
            )
        }
        Text(TireCard.note(t), fontSize = sizes.labelSp.sp, color = EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
