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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.weather.State as WeatherState
import com.evolute.evodeck.core.weather.WeatherClient
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.delay

/**
 * Погодная карточка главного экрана: температура, «ощущается», ветер и расшифровка
 * WMO-кода. Состояние грузит сама (кэш 15 минут), короткое нажатие — обновить,
 * долгое — режим правки. Без разрешений: координаты берутся из настроек
 * [WeatherClient] (по умолчанию Москва).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WeatherWidget(w: HomeWidget, onLongClick: () -> Unit) {
    val ctx = LocalContext.current
    var state by remember { mutableStateOf<WeatherState?>(null) }
    var loading by remember { mutableStateOf(true) }
    // Счётчик перезагрузок: 0 — первый показ (можно из кэша), дальше — принудительно из сети.
    var reload by remember { mutableStateOf(0) }

    // Часы подписи «обновлено N мин назад»: раз в минуту, иначе подпись застывает.
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            now = System.currentTimeMillis()
        }
    }

    // Карточка живёт на главном экране часами: перечитываем по истечении TTL снимка
    // (после ошибки — чаще), а не только при первом показе и по нажатию.
    LaunchedEffect(reload) {
        var force = reload > 0
        while (true) {
            loading = true
            val next = WeatherClient.load(ctx, force = force)
            state = next
            loading = false
            force = false
            now = System.currentTimeMillis()
            delay(WeatherClient.refreshDelayMs(next, now))
        }
    }

    val s = state
    val look = WeatherClient.describe(s?.code)
    val temp = s?.tempC?.let(WeatherClient::tempText) ?: "—"
    val hasTemp = s?.tempC != null
    val described = when {
        hasTemp -> look.text
        loading -> "загрузка…"
        else -> "нет данных"
    }
    val note = when {
        loading -> "обновление…"
        s?.error != null && hasTemp -> "нет сети · кэш"
        s?.error != null -> s?.error.orEmpty()
        s != null && s.updatedAt > 0 ->
            "обновлено ${WeatherClient.ageText(now - s.updatedAt)}"
        else -> ""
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
                onClick = { reload++ },
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
            .semantics { contentDescription = "Погода: $temp, $described" }
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sizes = CardScale.of(maxWidth.value, maxHeight.value)
            if (maxHeight.value < 150f) {
                // 2×1: одна строка — иконка, название/описание, температура. Футер
                // (ощущается/ветер/источник) не влезает и наезжал на текст.
                Row(
                    Modifier.fillMaxSize().padding(sizes.pad.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(look.icon, fontSize = sizes.heroSp.sp, color = EvoAccent)
                    Spacer(Modifier.width(sizes.gap.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            w.title.ifBlank { "Погода" },
                            fontSize = sizes.titleSp.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = EvoFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            described,
                            fontSize = sizes.labelSp.sp,
                            color = if (s?.error != null && !hasTemp) EvoDanger else EvoMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (loading && s == null) {
                        CircularProgressIndicator(
                            color = EvoAccent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(sizes.iconTileDp.dp)
                        )
                    } else {
                        Text(temp, fontSize = sizes.heroSp.sp, fontWeight = FontWeight.Bold, color = EvoFg, maxLines = 1)
                    }
                }
            } else {
            Column(Modifier.fillMaxSize().padding(sizes.pad.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        look.icon,
                        fontSize = sizes.heroSp.sp,
                        color = EvoAccent
                    )
                    Spacer(Modifier.width(sizes.gap.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            w.title.ifBlank { "Погода" },
                            fontSize = sizes.titleSp.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = EvoFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            described,
                            fontSize = sizes.labelSp.sp,
                            color = if (s?.error != null && !hasTemp) EvoDanger else EvoMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (loading && s == null) {
                        CircularProgressIndicator(
                            color = EvoAccent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(sizes.iconTileDp.dp)
                        )
                    } else {
                        Text(
                            temp,
                            fontSize = sizes.heroSp.sp,
                            fontWeight = FontWeight.Bold,
                            color = EvoFg,
                            maxLines = 1
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                if (hasTemp) {
                    Text(
                        buildString {
                            s?.feelsC?.let { append("ощущается ${WeatherClient.tempText(it)}") }
                            s?.windKmh?.let {
                                if (isNotEmpty()) append("  ·  ")
                                append("ветер ${"%.0f".format(it)} км/ч")
                            }
                        }.ifBlank { "—" },
                        fontSize = sizes.labelSp.sp,
                        color = EvoMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (note.isNotBlank()) {
                    Text(
                        note,
                        fontSize = sizes.labelSp.sp,
                        color = if (s?.error != null && !hasTemp) EvoDanger else EvoMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            }
        }
    }
}
