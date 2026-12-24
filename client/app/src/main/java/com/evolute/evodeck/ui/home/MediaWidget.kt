package com.evolute.evodeck.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.MediaMonitor
import androidx.compose.ui.platform.LocalContext
import com.evolute.evodeck.core.formatDuration
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoMotion
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Медиа-карточка главного экрана: обложка, трек, источник, живой прогресс
 * с перетаскиванием и управление (назад / play-pause / вперёд). Клик по пустому
 * месту открывает приложение, долгое нажатие — режим правки. Без доступа к
 * уведомлениям показывает подсказку; клик ведёт в настройки (обрабатывает
 * HomeActivity).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MediaWidget(
    w: HomeWidget,
    media: MediaMonitor.State,
    onOpen: () -> Unit,
    onLongClick: () -> Unit
) {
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
                onClick = onOpen,
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
    ) {
        // Живая позиция: тикер раз в секунду, пока трек играет. Состояние
        // пересоздаётся при смене трека/сессии, поэтому remember по ключам.
        var livePos by remember(media.title, media.packageName) {
            mutableStateOf(media.positionNow())
        }
        // Позиция под пальцем во время перетаскивания; null — не тянем.
        var seekPos by remember(media.title, media.packageName) { mutableStateOf<Long?>(null) }
        LaunchedEffect(media.playing, media.positionMs, media.positionAtWall, media.durationMs, media.title) {
            livePos = media.positionNow()
            while (isActive && media.playing) {
                delay(1_000)
                livePos = media.positionNow()
            }
        }

        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sizes = CardScale.of(maxWidth.value, maxHeight.value)
            // Порог — только выбор раскладки: на 1×1/2×1 интерактивный seek не влезает.
            val roomy = !sizes.compact
            val tall = roomy && maxHeight >= 150.dp
            val artSize = sizes.coverDp(maxWidth.value, maxHeight.value).dp
            val shownPos = seekPos ?: livePos
            Column(Modifier.fillMaxSize().padding(sizes.pad.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (media.art != null) {
                        Image(
                            bitmap = media.art.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.size(artSize).clip(RoundedCornerShape((artSize.value * 0.17f).dp)),
                            contentScale = ContentScale.Crop
                        )
                    } else {
                        Box(
                            modifier = Modifier.size(artSize)
                                .clip(RoundedCornerShape((artSize.value * 0.17f).dp))
                                .background(EvoAccent.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) { LineIcon(LineIcons.music, EvoAccent, (artSize.value * 0.32f).dp) }
                    }
                    Spacer(Modifier.width(sizes.gap.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                media.hasTrack -> media.title ?: w.title
                                !media.hasAccess -> "Нет доступа к медиа"
                                else -> "Ничего не играет"
                            },
                            fontSize = sizes.titleSp.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = EvoFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            when {
                                media.hasTrack -> listOfNotNull(media.artist, media.album)
                                    .firstOrNull { it.isNotBlank() } ?: w.subtitle
                                !media.hasAccess -> "Разрешите доступ к уведомлениям"
                                else -> "Запустите музыку или навигатор"
                            },
                            fontSize = sizes.labelSp.sp,
                            color = EvoMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (media.hasTrack) {
                            Spacer(Modifier.height((sizes.gap * 0.3f).dp))
                            SourceBadge(media.packageName, sizes.labelSp)
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                if (media.hasTrack && media.durationMs > 0) {
                    if (tall) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                formatDuration(shownPos),
                                fontSize = sizes.labelSp.sp,
                                color = if (seekPos != null) EvoAccent else EvoMuted
                            )
                            Text(
                                formatDuration(media.durationMs),
                                fontSize = sizes.labelSp.sp,
                                color = EvoMuted
                            )
                        }
                        MediaSeekBar(
                            positionMs = shownPos,
                            durationMs = media.durationMs,
                            draggingMs = seekPos,
                            onDrag = { seekPos = it },
                            onCommit = {
                                seekPos = null
                                MediaMonitor.seekTo(it)
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        // Компактная карточка: те же данные, но без интерактива,
                        // чтобы не отнимать высоту у обложки и кнопок.
                        val fraction = (shownPos.toFloat() / media.durationMs).coerceIn(0f, 1f)
                        val barH = sizes.meterDp.dp
                        Box(
                            Modifier.fillMaxWidth().height(barH)
                                .clip(RoundedCornerShape(2.dp))
                                .background(EvoFg.copy(alpha = 0.10f))
                        ) {
                            Box(
                                Modifier.fillMaxWidth(fraction).height(barH)
                                    .background(EvoAccent.copy(alpha = 0.85f))
                            )
                        }
                        Spacer(Modifier.height((sizes.gap * 0.5f).dp))
                    }
                }
                if (media.hasTrack) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(sizes.gap.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MediaButton(
                            enabled = media.canSkipPrevious,
                            description = "Предыдущий трек",
                            size = sizes.icon1x1Dp.dp,
                            onClick = { MediaMonitor.previous() }
                        ) { LineIcon(LineIcons.prev, it, (sizes.icon1x1Dp * 0.5f).dp) }
                        MediaButton(
                            enabled = true,
                            description = if (media.playing) "Пауза" else "Играть",
                            accent = true,
                            size = sizes.icon1x1Dp.dp,
                            onClick = { MediaMonitor.toggle() }
                        ) { tint ->
                            LineIcon(
                                if (media.playing) LineIcons.pause else LineIcons.play,
                                tint,
                                (sizes.icon1x1Dp * 0.55f).dp
                            )
                        }
                        MediaButton(
                            enabled = media.canSkipNext,
                            description = "Следующий трек",
                            size = sizes.icon1x1Dp.dp,
                            onClick = { MediaMonitor.next() }
                        ) { LineIcon(LineIcons.next, it, (sizes.icon1x1Dp * 0.5f).dp) }
                    }
                } else {
                    // Ничего не играет: запуск Яндекс Музыки без открытия приложения.
                    val ctx = LocalContext.current
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(sizes.gap.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MediaButton(
                            enabled = true,
                            description = "Играть",
                            accent = true,
                            size = sizes.icon1x1Dp.dp,
                            onClick = { MediaMonitor.startPlayback(ctx) }
                        ) { tint -> LineIcon(LineIcons.play, tint, (sizes.icon1x1Dp * 0.55f).dp) }
                        Text(
                            "Яндекс Музыка",
                            fontSize = sizes.labelSp.sp, color = EvoMuted, maxLines = 1
                        )
                    }
                }
                if (!media.hasTrack && !media.hasAccess) {
                    Text(
                        "Нажмите, чтобы открыть настройки доступа",
                        fontSize = sizes.labelSp.sp,
                        color = EvoAccent,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/**
 * Полоска прогресса с перетаскиванием: тап или свайп двигают позицию, seek
 * отправляется только при отпускании. Во время жеста наружу отдаётся выбранная
 * позиция ([draggingMs]), состояние MediaMonitor не трогаем.
 */
@Composable
private fun MediaSeekBar(
    positionMs: Long,
    durationMs: Long,
    draggingMs: Long?,
    onDrag: (Long) -> Unit,
    onCommit: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    var trackWidth by remember { mutableStateOf(1f) }
    val dragRef = rememberUpdatedState(onDrag)
    val commitRef = rememberUpdatedState(onCommit)
    Box(
        modifier = modifier
            .height(18.dp)
            .onSizeChanged { trackWidth = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(durationMs) {
                if (durationMs <= 0L) return@pointerInput
                fun msAt(x: Float): Long =
                    ((x / trackWidth).coerceIn(0f, 1f) * durationMs).toLong()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // Поглощаем жест, чтобы не сработал клик по карточке.
                    down.consume()
                    var target = msAt(down.position.x)
                    dragRef.value(target)
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        target = msAt(change.position.x)
                        dragRef.value(target)
                        change.consume()
                    }
                    commitRef.value(target)
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val y = size.height / 2f
            val radius = 1.5.dp.toPx()
            val fraction = (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
            drawRoundRect(
                color = EvoFg.copy(alpha = 0.12f),
                topLeft = Offset(0f, y - radius),
                size = Size(size.width, radius * 2),
                cornerRadius = CornerRadius(radius, radius)
            )
            drawRoundRect(
                color = EvoAccent.copy(alpha = 0.9f),
                topLeft = Offset(0f, y - radius),
                size = Size(size.width * fraction, radius * 2),
                cornerRadius = CornerRadius(radius, radius)
            )
            drawCircle(
                color = EvoAccent,
                radius = (if (draggingMs != null) 5f else 3.5f).dp.toPx(),
                center = Offset(size.width * fraction, y)
            )
        }
    }
}

/** Иконка + имя приложения-источника; при недоступности — «Медиа». */
@Composable
private fun SourceBadge(pkg: String?, labelSp: Float) {
    val icon = remember(pkg) { MediaMonitor.sourceIcon(pkg) }
    val label = remember(pkg) { MediaMonitor.sourceLabel(pkg) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Image(
                bitmap = icon.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.size((labelSp * 1.1f).dp).clip(RoundedCornerShape(3.dp)),
                contentScale = ContentScale.Crop
            )
        } else {
            LineIcon(LineIcons.media, EvoMuted, labelSp.dp)
        }
        Spacer(Modifier.width(4.dp))
        Text(
            label,
            fontSize = labelSp.sp,
            color = EvoMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MediaButton(
    enabled: Boolean,
    description: String,
    accent: Boolean = false,
    size: Dp = 44.dp,
    onClick: () -> Unit,
    content: @Composable (Color) -> Unit
) {
    val tint = when {
        !enabled -> EvoMuted.copy(alpha = 0.35f)
        accent -> EvoAccent
        else -> EvoFg
    }
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction, EvoMotion.PRESS_BUTTON)
    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer {
                scaleX = press.value
                scaleY = press.value
            }
            .clip(RoundedCornerShape((size.value * 0.28f).dp))
            .background(if (accent) EvoAccent.copy(alpha = 0.16f) else EvoFg.copy(alpha = 0.05f))
            .border(1.dp, EvoLine.copy(alpha = 0.7f), RoundedCornerShape((size.value * 0.28f).dp))
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick
            )
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) { content(tint) }
}
