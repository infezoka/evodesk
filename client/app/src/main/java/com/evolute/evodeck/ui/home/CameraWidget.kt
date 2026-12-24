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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.navi.NaviMonitor
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoWarn
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.delay

/**
 * Камера/радар Яндекс Навигатора на главном экране.
 *
 * Данные приходят из `NaviAccessibilityService`: заголовок,
 * описание, расстояние, ограничение и текущая скорость. Без включённой
 * специальной возможности карточка показывает подсказку; клик открывает
 * настройки доступности, долгое — режим правки.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CameraWidget(w: HomeWidget, onOpenSettings: () -> Unit, onLongClick: () -> Unit) {
    val ctx = LocalContext.current
    val state by NaviMonitor.state.collectAsState()
    val access = NaviMonitor.hasAccess(ctx)
    // Часы для TTL: без этого протухшая камера оставалась бы на экране до следующей рекомпозиции.
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val live = state.fresh(now)
    val shape = RoundedCornerShape(CardScale.RADIUS_DP.dp)
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction)
    val title = live.title ?: w.title.ifBlank { "Камеры Навигатора" }
    val distance = live.distance ?: ""
    val limit = live.limit
    val current = live.current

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
                onClick = { if (!access) onOpenSettings() },
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
            .semantics {
                contentDescription = "Камера: $title, $distance" +
                    (limit?.let { ", ограничение $it" } ?: "")
            }
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sizes = CardScale.of(maxWidth.value, maxHeight.value)
            Column(Modifier.fillMaxSize().padding(sizes.pad.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier.size(sizes.iconTileDp.dp)
                            .clip(RoundedCornerShape((sizes.iconTileDp * 0.3f).dp))
                            .background(EvoDanger.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "!",
                            fontSize = (sizes.iconTileDp * 0.6f).sp,
                            color = EvoDanger,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(Modifier.width(sizes.gap.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            fontSize = sizes.titleSp.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = EvoFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            when {
                                !access -> "Включите доступ к Навигатору"
                                live.hasCamera -> live.descr ?: "радар впереди"
                                else -> "нет предупреждений"
                            },
                            fontSize = sizes.labelSp.sp,
                            color = if (!access) EvoWarn else EvoMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    limit?.let { lim ->
                        Box(
                            modifier = Modifier.size((sizes.iconTileDp * 1.15f).dp)
                                .clip(RoundedCornerShape(50))
                                .background(EvoFg)
                                .border(3.dp, EvoDanger, RoundedCornerShape(50)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                lim.take(3),
                                fontSize = sizes.statValueSp.sp,
                                fontWeight = FontWeight.Bold,
                                color = androidx.compose.ui.graphics.Color(0xFF101010)
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Text(
                        if (distance.isNotBlank()) distance else "—",
                        fontSize = sizes.heroSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoFg
                    )
                    current?.let {
                        Text(
                            "$it км/ч",
                            fontSize = sizes.labelSp.sp,
                            color = EvoMuted
                        )
                    }
                }
            }
        }
    }
}
