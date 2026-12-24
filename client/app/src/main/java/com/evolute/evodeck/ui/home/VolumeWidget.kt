package com.evolute.evodeck.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VolumeBridge
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Карточка «Громкость»: уведомления (группа USAGE_NOTIFICATION, 0..100 %) и
 * предупреждения (поворотники/радар, Chime Volume 0..2) с кнопками −/+.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VolumeWidget(
    w: HomeWidget,
    onLongClick: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var notify by remember { mutableStateOf(VolumeBridge.notifyCached() ?: -1) }
    var chime by remember { mutableStateOf(VolumeBridge.chimeCached() ?: -1) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (notify < 0) {
            val v = withContext(Dispatchers.IO) { VolumeBridge.getNotify(ctx) }
            if (v != null) notify = v
        }
        if (chime < 0) {
            val v = withContext(Dispatchers.IO) { VolumeBridge.getChime(ctx) }
            if (v != null) chime = v
        }
    }

    // Громкость поменяли в разделе «Звук и голос»: иначе −/+ шагали бы от старого значения.
    val revision by VolumeBridge.revision.collectAsState()
    LaunchedEffect(revision) {
        VolumeBridge.notifyCached()?.let { notify = it }
        VolumeBridge.chimeCached()?.let { chime = it }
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
                onClick = {},
                onLongClick = onLongClick,
                onLongClickLabel = "Править карточку"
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
                    ) {
                        Text(
                            w.glyph.ifBlank { "♪" },
                            fontSize = (sizes.iconTileDp * 0.5f).sp,
                            color = EvoAccent
                        )
                    }
                    Spacer(Modifier.width(sizes.gap.dp))
                    Text(
                        w.title.ifBlank { "Громкость" },
                        fontSize = sizes.titleSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.weight(1f))
                VolumeRow(
                    label = "Уведомления",
                    value = if (notify in 0..100) "$notify%" else "…",
                    sizes = sizes,
                    minusEnabled = !busy && notify >= 10,
                    plusEnabled = !busy && notify in 0..90,
                    onMinus = {
                        if (!busy && notify >= 10) {
                            busy = true
                            scope.launch {
                                val v = withContext(Dispatchers.IO) {
                                    VolumeBridge.setNotify(ctx, notify - 10)
                                }
                                if (v != null) notify = v
                                busy = false
                            }
                        }
                    },
                    onPlus = {
                        if (!busy && notify in 0..90) {
                            busy = true
                            scope.launch {
                                val v = withContext(Dispatchers.IO) {
                                    VolumeBridge.setNotify(ctx, notify + 10)
                                }
                                if (v != null) notify = v
                                busy = false
                            }
                        }
                    }
                )
                Spacer(Modifier.height((sizes.gap * 0.35f).dp))
                VolumeRow(
                    label = "Поворотники",
                    value = when (chime) {
                        0 -> "Низко"
                        1 -> "Средне"
                        2 -> "Высоко"
                        else -> "…"
                    },
                    sizes = sizes,
                    minusEnabled = !busy && chime > 0,
                    plusEnabled = !busy && chime in 0..1,
                    onMinus = {
                        if (!busy && chime > 0) {
                            busy = true
                            scope.launch {
                                val v = withContext(Dispatchers.IO) {
                                    VolumeBridge.setChime(ctx, chime - 1)
                                }
                                if (v != null) chime = v
                                busy = false
                            }
                        }
                    },
                    onPlus = {
                        if (!busy && chime in 0..1) {
                            busy = true
                            scope.launch {
                                val v = withContext(Dispatchers.IO) {
                                    VolumeBridge.setChime(ctx, chime + 1)
                                }
                                if (v != null) chime = v
                                busy = false
                            }
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun VolumeRow(
    label: String,
    value: String,
    sizes: CardSizes,
    minusEnabled: Boolean,
    plusEnabled: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().height((sizes.actionMinDp * 0.72f).dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            label,
            fontSize = sizes.labelSp.sp,
            color = EvoMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        VolumeButton("−", minusEnabled, onMinus, sizes)
        Text(
            value,
            fontSize = sizes.labelSp.sp,
            fontWeight = FontWeight.SemiBold,
            color = EvoFg,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.width(58.dp)
        )
        VolumeButton("+", plusEnabled, onPlus, sizes)
    }
}

@Composable
private fun VolumeButton(text: String, enabled: Boolean, onClick: () -> Unit, sizes: CardSizes) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .size((sizes.actionMinDp * 0.62f).dp)
            .clip(shape)
            .background(EvoAccent.copy(alpha = if (enabled) 0.16f else 0.04f))
            .border(1.dp, EvoLine.copy(alpha = 0.8f), shape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = sizes.labelSp.sp,
            fontWeight = FontWeight.Bold,
            color = if (enabled) EvoFg else EvoMuted.copy(alpha = 0.5f)
        )
    }
}
