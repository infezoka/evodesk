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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.fogbrake.FogBrakeRuntime
import com.evolute.evodeck.core.fogbrake.FogStatusKind
import com.evolute.evodeck.ui.collectAsStateWhenStarted
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoWarn
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Виджет «Стоп-сигнал из задних ПТФ».
 *
 * Показывает три вещи независимо друг от друга:
 *  - включена ли автоматика (переключатель);
 *  - горят ли задние ПТФ сейчас (по CarProperty, даже если автоматика выключена);
 *  - что делает автоматика (ждёт рекуперацию / горит / моргает / ручной режим / нет связи / сбой / защита).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FogWidget(
    w: HomeWidget,
    onToggle: (Boolean) -> Unit,
    onOpen: () -> Unit,
    onLongClick: () -> Unit
) {
    // Только пока экран виден; поток машины — не чаще 2 Гц (docs/CPU-LOAD.md).
    val vehicle by VehicleGateway.state.collectAsStateWhenStarted(HOME_VEHICLE_UI_MS)
    val status by FogBrakeRuntime.status.collectAsStateWhenStarted()
    val snap by FogBrakeRuntime.snapshot.collectAsStateWhenStarted()

    // Автоматика выключена — карточка всё равно показывает, доступна ли команда на этой машине.
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) { runCatching { FogBrakeRuntime.refreshBlock(ctx) } }
            delay(5_000)
        }
    }

    val active = status.kind != FogStatusKind.DISABLED
    val blocked = status.kind == FogStatusKind.BLOCKED
    val lampRaw = vehicle.raw[VehicleGateway.FOG_STATUS_ID]
        ?: vehicle.raw[VehicleGateway.FOG_LAMP_ID]
    val lamp = lampRaw?.let { it != 0.0 } ?: snap?.fogLamp
    val lowBeam = (vehicle.raw[VehicleGateway.LOW_BEAM_ID] ?: vehicle.raw[VehicleGateway.LOW_BEAM_LAMP_ID])
        ?.let { it != 0.0 }
    val autoLight = (vehicle.raw[VehicleGateway.AUTO_LIGHT_ID] ?: vehicle.raw[VehicleGateway.AUTO_LOW_BEAM_ID])
        ?.let { it != 0.0 }
    val manual = snap?.userOwned == true || (!active && lamp == true)
    val fault = status.kind == FogStatusKind.FAULT || status.kind == FogStatusKind.TRIPPED
    val color = when {
        fault -> EvoDanger
        lamp == true -> EvoOk
        blocked -> EvoWarn
        active -> EvoAccent
        else -> EvoMuted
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
            .border(
                1.dp,
                if (active) EvoAccent.copy(alpha = 0.35f) else EvoLine.copy(alpha = 0.9f),
                shape
            )
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onOpen,
                onLongClick = onLongClick
            )
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sizes = CardScale.of(maxWidth.value, maxHeight.value)
            if (maxHeight.value < 150f) {
                // 2×1: только название/статус и тумблер; подробности не влезают.
                Row(
                    Modifier.fillMaxSize().padding(sizes.pad.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(sizes.iconTileDp.dp)
                            .clip(RoundedCornerShape((sizes.iconTileDp * 0.3f).dp))
                            .background(color.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) { LineIcon(LineIcons.fogRear, color, (sizes.iconTileDp * 0.6f).dp) }
                    Spacer(Modifier.width(sizes.gap.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            w.title, fontSize = sizes.titleSp.sp, fontWeight = FontWeight.SemiBold,
                            color = EvoFg, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            status.line, fontSize = sizes.labelSp.sp, color = color,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(
                        checked = active,
                        onCheckedChange = onToggle,
                        modifier = Modifier.scale(1.15f),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = EvoFg,
                            checkedTrackColor = EvoAccent.copy(alpha = 0.45f),
                            checkedBorderColor = Color.Transparent,
                            uncheckedThumbColor = EvoMuted,
                            uncheckedTrackColor = EvoLine,
                            uncheckedBorderColor = Color.Transparent
                        )
                    )
                }
            } else {
            Column(Modifier.fillMaxSize().padding(sizes.pad.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(sizes.iconTileDp.dp)
                            .clip(RoundedCornerShape((sizes.iconTileDp * 0.3f).dp))
                            .background(color.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        LineIcon(LineIcons.fogRear, color, (sizes.iconTileDp * 0.6f).dp)
                    }
                    Spacer(Modifier.width(sizes.gap.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            w.title,
                            fontSize = sizes.titleSp.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = EvoFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            status.line,
                            fontSize = sizes.labelSp.sp,
                            color = color,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(
                        checked = active,
                        onCheckedChange = onToggle,
                        modifier = Modifier.scale(1.15f),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = EvoFg,
                            checkedTrackColor = EvoAccent.copy(alpha = 0.45f),
                            checkedBorderColor = Color.Transparent,
                            uncheckedThumbColor = EvoMuted,
                            uncheckedTrackColor = EvoLine,
                            uncheckedBorderColor = Color.Transparent
                        )
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(
                    buildString {
                        append(status.detail)
                        snap?.let { s ->
                            append(" · ")
                            append(s.engineRunning.let { if (it) "ДВС" else "EV" })
                            append('\n')
                            if (s.engineRunning) {
                                append("ДВС ")
                                append(s.engineRpm?.let { "%.0f".format(it) } ?: "—")
                                append(" об/мин · ВВБ ")
                                append(s.powerKw?.let { "%.1f".format(it) } ?: "—")
                                append(" кВт")
                            } else {
                                val m = s.powerKw
                                append(
                                    when {
                                        m == null -> "ВВБ —"
                                        m < -0.5 -> "рекуп %.1f кВт".format(-m)
                                        m > 0.5 -> "расход %.1f кВт".format(m)
                                        else -> "ВВБ 0.0 кВт"
                                    }
                                )
                            }
                        }
                    },
                    fontSize = sizes.labelSp.sp,
                    color = EvoMuted,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height((sizes.gap * 0.5f).dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (lamp == true) "ПТФ: горят" else "ПТФ: выключены",
                        fontSize = sizes.labelSp.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (lamp == true) EvoOk else EvoMuted
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        when {
                            status.kind == FogStatusKind.TRIPPED -> "защита"
                            fault -> if (snap?.linked == false) "нет связи" else "сбой"
                            blocked -> "закрыто"
                            active && lowBeam != true && autoLight != true -> "нужен свет/AUTO"
                            manual -> "вручную"
                            snap?.blink == true -> "моргает"
                            active -> "автоматика"
                            else -> "выкл"
                        },
                        fontSize = sizes.labelSp.sp,
                        color = if (fault) EvoDanger else EvoMuted
                    )
                }
            }
            }
        }
    }
}
