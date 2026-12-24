package com.evolute.evodeck.ui.home

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Image
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Карточка «Быстрый запуск»: выбранные пользователем приложения плитками.
 * Пакеты хранятся в [HomeWidget.packages]; список задаётся в режиме правки
 * (шестерёнка) или кликом по пустой карточке.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FavoritesWidget(
    w: HomeWidget,
    onLaunch: (String) -> Unit,
    onConfigure: () -> Unit,
    onLongClick: () -> Unit
) {
    val ctx = LocalContext.current
    var apps by remember(w.packages) { mutableStateOf<List<AppTile>>(emptyList()) }
    LaunchedEffect(w.packages) {
        apps = withContext(Dispatchers.IO) {
            w.packages.mapNotNull { pkg -> loadTile(ctx, pkg) }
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
                onClick = { if (w.packages.isEmpty()) onConfigure() },
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sizes = CardScale.of(maxWidth.value, maxHeight.value)
            val pad = sizes.pad
            val titleSp = sizes.titleSp
            val gap = (sizes.gap * 0.7f)
            val widest = (maxWidth.value - pad * 2f).coerceAtLeast(1f)
            val cols = when {
                widest < 180f -> 2
                widest < 300f -> 3
                else -> 4
            }
            // Иконка = доля плитки, но в пределах 56…96 dp (в папке и здесь одинаково).
            val icon = ((widest - gap * (cols - 1)) / cols * 0.78f)
                .coerceIn(sizes.appIconDp * 0.62f, sizes.appIconDp)
            Column(
                Modifier.fillMaxSize().padding(pad.dp),
                verticalArrangement = Arrangement.spacedBy(gap.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        w.title.ifBlank { "Быстрый запуск" },
                        fontSize = titleSp.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    val gear = (sizes.actionMinDp * 0.5f).coerceIn(28f, 48f)
                    Box(
                        Modifier.size(gear.dp).clip(RoundedCornerShape((gear * 0.28f).dp))
                            .background(EvoFg.copy(alpha = 0.05f))
                            .clickable { onConfigure() },
                        contentAlignment = Alignment.Center
                    ) { Text("⚙", fontSize = (gear * 0.5f).sp, color = EvoMuted) }
                }
                if (apps.isEmpty()) {
                    Text(
                        "Добавьте приложения",
                        fontSize = sizes.labelSp.sp, color = EvoMuted
                    )
                } else {
                    // Прокрутка: сохраняем до 12 приложений, а карточка показывает их все.
                    Column(
                        Modifier.fillMaxWidth().weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(gap.dp)
                    ) {
                        apps.chunked(cols).forEach { row ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(gap.dp)
                            ) {
                                row.forEach { app ->
                                    Column(
                                        Modifier.weight(1f).clip(RoundedCornerShape((icon * 0.3f).dp))
                                            .clickable { onLaunch(app.pkg) }
                                            .padding(vertical = 4.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        if (app.icon != null) {
                                            Image(
                                                bitmap = app.icon.asImageBitmap(),
                                                contentDescription = app.label,
                                                modifier = Modifier.size(icon.dp)
                                                    .clip(RoundedCornerShape((icon * 0.26f).dp)),
                                                contentScale = ContentScale.Crop
                                            )
                                        } else {
                                            Box(
                                                Modifier.size(icon.dp).clip(RoundedCornerShape((icon * 0.26f).dp))
                                                    .background(EvoAccent.copy(alpha = 0.14f)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    app.label.take(1).uppercase(),
                                                    fontSize = (icon * 0.5f).sp,
                                                    color = EvoAccent, fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            app.label,
                                            fontSize = sizes.labelSp.sp,
                                            color = EvoFg, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class AppTile(val pkg: String, val label: String, val icon: Bitmap?)

private fun loadTile(ctx: android.content.Context, pkg: String): AppTile? = runCatching {
    val pm = ctx.packageManager
    val info = pm.getApplicationInfo(pkg, 0)
    val label = pm.getApplicationLabel(info).toString()
    val d = pm.getApplicationIcon(info)
    AppTile(pkg, label, d.toBitmap(64))
}.getOrNull()

private fun Drawable.toBitmap(size: Int): Bitmap {
    val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val c = Canvas(b)
    setBounds(0, 0, size, size)
    draw(c)
    return b
}
