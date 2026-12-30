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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.rememberPressScale

/**
 * Папка приложений: на карточке — мини-сетка иконок, тап открывает список.
 * Пустая папка по тапу сразу открывает выбор приложений ([onConfigure]).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FolderWidget(
    w: HomeWidget,
    onLaunch: (String) -> Unit,
    onConfigure: () -> Unit,
    onLongClick: () -> Unit
) {
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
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
                onClick = { if (w.packages.isEmpty()) onConfigure() else open = true },
                onClickLabel = "Открыть папку",
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
            .semantics { contentDescription = "${w.title}: ${HomeGrid.folderSubtitle(w)}" }
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sizes = CardScale.of(maxWidth.value, maxHeight.value)
            val pad = sizes.pad
            val wDp = (maxWidth.value - pad * 2f).coerceAtLeast(1f)
            val hDp = (maxHeight.value - pad * 2f).coerceAtLeast(1f)
            val titleSp = sizes.titleSp
            val gap = (sizes.gap * 0.8f)
            val headerH = titleSp * 1.6f
            // Сетка под фактическую область: иконки заполняют карточку, внизу пустоты нет.
            val grid = HomeGrid.folderGrid(
                widthDp = wDp,
                heightDp = (hDp - headerH - gap).coerceAtLeast(1f),
                count = w.packages.size,
                gapDp = gap,
                maxIconDp = sizes.appIconDp
            )
            val shown = w.packages.take(grid.shown)
            Column(Modifier.fillMaxSize().padding(pad.dp)) {
                Row(
                    Modifier.fillMaxWidth().height(headerH.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        w.title.ifBlank { "Папка" },
                        fontSize = titleSp.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (w.packages.isEmpty()) LineIcon(LineIcons.plus, EvoMuted, (sizes.labelSp * 1.3f).dp)
                    else Text("${w.packages.size}", fontSize = sizes.labelSp.sp, color = EvoMuted)
                }
                Spacer(Modifier.height(gap.dp))
                if (shown.isEmpty()) {
                    Text(
                        HomeGrid.folderSubtitle(w),
                        fontSize = sizes.labelSp.sp, color = EvoMuted, maxLines = 2
                    )
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(gap.dp, Alignment.CenterVertically)
                    ) {
                        shown.chunked(grid.cols.coerceAtLeast(1)).forEach { row ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(gap.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                row.forEach { pkg ->
                                    AppIcon(pkg, grid.iconDp.dp, fallback = AppIcons.label(ctx, pkg))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            containerColor = EvoCard,
            title = { Text(w.title.ifBlank { "Папка" }, fontSize = 20.sp, color = EvoFg) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    w.packages.forEach { pkg ->
                        val label = AppIcons.label(ctx, pkg)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(60.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    open = false
                                    onLaunch(pkg)
                                }
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AppIcon(pkg, 40.dp, fallback = label)
                            Spacer(Modifier.width(14.dp))
                            Text(label, fontSize = 16.sp, color = EvoFg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { open = false }) { Text("Закрыть", color = EvoAccent) }
            },
            dismissButton = {
                TextButton(onClick = { open = false; onConfigure() }) { Text("Изменить", color = EvoMuted) }
            }
        )
    }
}
