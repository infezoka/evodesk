package com.evolute.evodeck.ui.home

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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.trip.TripFeed
import com.evolute.evodeck.core.trip.TripMetrics
import com.evolute.evodeck.core.trip.TripPicker
import com.evolute.evodeck.core.units.Units
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.util.Locale

/**
 * Карточка поездки: пробег, «из ВВБ», рекуперация, расход и время ДВС.
 *
 * Значения берутся из [TripFeed.snapshot]: живая запись, а на стоянке — последняя
 * поездка с движением (подпись «последняя»). Пока записей нет — «нет записи».
 * Обновление 1 Гц отдельным тикером; единицы уважают настройку [Units].
 */
@OptIn(ExperimentalFoundationApi::class)
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun TripWidget(
    w: HomeWidget,
    vehicle: VehicleGateway.State,
    onLongClick: () -> Unit
) {
    val ctx = LocalContext.current
    val mode = Units.mode(ctx)
    var snap by remember { mutableStateOf<TripFeed.Snapshot?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                snap = withContext(Dispatchers.IO) { TripFeed.snapshot(ctx) }
                delay(1_000)
            }
        }
    }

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
                onClick = {
                    ctx.startActivity(
                        android.content.Intent(ctx, com.evolute.evodeck.ui.stats.TripStatsActivity::class.java)
                    )
                },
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
                    ) { LineIcon(LineIcons.route, EvoAccent, (sizes.iconTileDp * 0.55f).dp) }
                    Spacer(Modifier.width(sizes.gap.dp))
                    Text(
                        w.title.ifBlank { "Поездка" },
                        fontSize = sizes.titleSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(sizes.gap.dp))
                    Text(
                        when (snap?.kind) {
                            TripPicker.Kind.LIVE -> "запись"
                            TripPicker.Kind.PARKED -> "стоянка"
                            TripPicker.Kind.LAST -> "последняя"
                            else -> "нет записи"
                        },
                        fontSize = sizes.labelSp.sp,
                        color = if (snap?.kind == TripPicker.Kind.LIVE) EvoOk else EvoMuted,
                        maxLines = 1
                    )
                }
                Spacer(Modifier.weight(1f))
                val st = snap?.stats
                if (st == null) {
                    Text(
                        "—",
                        fontSize = sizes.heroSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoMuted,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                    Text("нет записи", fontSize = sizes.labelSp.sp, color = EvoMuted, maxLines = 1)
                } else {
                    val dist = Units.distanceParts(st.distanceKm, mode)
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            dist.value,
                            fontSize = sizes.heroSp.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = EvoFg,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            maxLines = 1
                        )
                        Text(
                            dist.unit,
                            fontSize = sizes.unitSp.sp,
                            color = EvoMuted,
                            modifier = Modifier.padding(start = 4.dp, bottom = 3.dp)
                        )
                    }
                    Spacer(Modifier.height((sizes.gap * 0.4f).dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(sizes.gap.dp)
                    ) {
                        TripCell(
                            "Из ВВБ",
                            "${String.format(Locale.ROOT, "%.2f", st.battUsedKwh)} кВт·ч",
                            sizes, Modifier.weight(1f)
                        )
                        TripCell(
                            "Рекуп.",
                            "${String.format(Locale.ROOT, "%.2f", st.regenKwh)} кВт·ч",
                            sizes, Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(sizes.gap.dp)
                    ) {
                        TripCell(
                            "Расход",
                            TripMetrics.per100(st.battUsedKwh, st.distanceKm)?.let {
                                Units.consumption(it, mode)
                            } ?: "—",
                            sizes, Modifier.weight(1f)
                        )
                        TripCell(
                            "ДВС",
                            if (st.engineKnownMs > 0L) engineTime(st.engineMs) else "—",
                            sizes, Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

/** Мини-ячейка «подпись / значение»; значение не переносится, длинное — с многоточием. */
@Composable
private fun TripCell(label: String, value: String, sizes: CardSizes, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, fontSize = sizes.statKeySp.sp, color = EvoMuted, maxLines = 1)
        Text(
            value,
            fontSize = sizes.statValueSp.sp,
            fontWeight = FontWeight.Medium,
            color = EvoFg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Время работы ДВС: «4:32», при часах — «1:04:32». */
private fun engineTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.ROOT, "%d:%02d", m, s)
    }
}
