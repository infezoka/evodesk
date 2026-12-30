package com.evolute.evodeck.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.units.Units
import com.evolute.evodeck.core.units.UnitsMode
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoWarn
import com.evolute.evodeck.ui.theme.rememberPressScale

/**
 * Карточка запаса хода: итог крупно, ниже EV и топливо по отдельности.
 *
 * Цвет итога: < 20 км — [EvoDanger], < 50 км — [EvoWarn]. «—» при отсутствии
 * сигнала (null). Единицы уважают настройку [Units].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RangeWidget(
    w: HomeWidget,
    vehicle: VehicleGateway.State,
    onLongClick: () -> Unit
) {
    val ctx = LocalContext.current
    val mode = Units.mode(ctx)

    val total = vehicle.rangeTotal
    val totalColor = when {
        total == null -> EvoMuted
        total < 20 -> EvoDanger
        total < 50 -> EvoWarn
        else -> EvoFg
    }
    val dist = total?.let { Units.distanceParts(it.toDouble(), mode) }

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
            Column(Modifier.fillMaxSize().padding(sizes.pad.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(sizes.iconTileDp.dp)
                            .clip(RoundedCornerShape((sizes.iconTileDp * 0.3f).dp))
                            .background(EvoAccent.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) { LineIcon(LineIcons.road, EvoAccent, (sizes.iconTileDp * 0.55f).dp) }
                    Spacer(Modifier.width(sizes.gap.dp))
                    Text(
                        w.title.ifBlank { "Запас хода" },
                        fontSize = sizes.titleSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.weight(1f))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        dist?.value ?: "—",
                        fontSize = sizes.heroSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = totalColor,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        maxLines = 1
                    )
                    if (dist != null) {
                        Text(
                            dist.unit,
                            fontSize = sizes.unitSp.sp,
                            color = EvoMuted,
                            modifier = Modifier.padding(start = 4.dp, bottom = 3.dp)
                        )
                    }
                }
                Text("запас хода", fontSize = sizes.labelSp.sp, color = EvoMuted, maxLines = 1)
                Spacer(Modifier.height((sizes.gap * 0.4f).dp))
                RangePart("EV", vehicle.rangeEv, mode, sizes)
                RangePart("топливо", vehicle.rangeFuel, mode, sizes)
            }
        }
    }
}

/** Строка «EV 20.0 км» / «топливо 912 км»; отсутствующее значение — «—». */
@Composable
private fun RangePart(label: String, km: Int?, mode: UnitsMode, sizes: CardSizes) {
    Text(
        "$label ${km?.let { Units.distance(it.toDouble(), mode) } ?: "—"}",
        fontSize = sizes.statValueSp.sp,
        color = EvoMuted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}
