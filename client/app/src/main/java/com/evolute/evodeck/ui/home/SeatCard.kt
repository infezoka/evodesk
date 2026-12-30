package com.evolute.evodeck.ui.home

import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.ClimateSignals
import com.evolute.evodeck.core.seat.SeatChannel
import com.evolute.evodeck.core.seat.SeatChannelState
import com.evolute.evodeck.core.seat.SeatCommand
import com.evolute.evodeck.core.seat.SeatCommands
import com.evolute.evodeck.core.seat.SeatLevels
import com.evolute.evodeck.core.seat.SeatLevelsRuntime
import com.evolute.evodeck.core.seat.SeatPreset
import com.evolute.evodeck.core.seat.SeatPresets
import com.evolute.evodeck.core.seat.SeatPresetsRuntime
import com.evolute.evodeck.core.seat.SeatStatusSync
import com.evolute.evodeck.core.seat.SeatZone
import com.evolute.evodeck.core.steering.SteeringHeat
import com.evolute.evodeck.core.steering.SteeringHeatCommands
import com.evolute.evodeck.core.steering.SteeringHeatRuntime
import com.evolute.evodeck.core.steering.SteeringHeatState
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccentEdge
import com.evolute.evodeck.ui.theme.EvoAccentSoft
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoIcon
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMotion
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoWarn
import com.evolute.evodeck.ui.theme.rememberPressScale
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/**
 * Зона сиденья: её вендорские свойства.
 *
 * Команды `ID_HVAC_SEAT_HEAT/VENT_*` — только запись, но фактический уровень
 * приходит статусами ([SeatZone.statusId]); карточка сверяется с ними
 * ([SeatStatusSync]), поэтому изменение из штатного окна тоже видно.
 */
internal enum class SeatPlace(
    val id: String,
    val title: String,
    val short: String,
    /** id свойств и статус проверки — в [SeatZone] (общие со сценариями). */
    val zone: SeatZone
) {
    DRIVER("seat_fl", "Сиденье водителя", "водитель", SeatZone.DRIVER),
    PASSENGER("seat_fr", "Сиденье пассажира", "пассажир", SeatZone.PASSENGER),
    REAR_LEFT("seat_rl", "Заднее левое", "заднее левое", SeatZone.REAR_LEFT),
    REAR_RIGHT("seat_rr", "Заднее правое", "заднее правое", SeatZone.REAR_RIGHT);

    val heatId: String get() = zone.heatId
    val ventId: String get() = zone.ventId

    /**
     * id проверены на машине: передние 2026-12-20, задние 2026-12-21 (подогрев и
     * вентиляция работают, 0x214002b4…b7 меняют статус 0x2140024c…4f 1:1).
     */
    val verified: Boolean get() = zone.verified

    /** Короткое имя зоны для плитки общей карточки (без чисел и id). */
    val compact: String
        get() = when (this) {
            DRIVER -> "Водитель"
            PASSENGER -> "Пассажир"
            REAR_LEFT -> "Заднее левое"
            REAR_RIGHT -> "Заднее правое"
        }

    /** Предупреждение на карточке для непроверенной зоны. */
    val risk: String?
        get() = if (verified) null else "эксперимент: id $heatId/$ventId не проверены на машине"

    /** Строка демона: `s <id> 0 int <level>`. */
    fun heatLine(level: Int): String = zone.line(SeatChannel.HEAT, level)

    fun ventLine(level: Int): String = zone.line(SeatChannel.VENT, level)

    companion object {
        /** Копия карточки получает суффикс `_<время>` — сравниваем префикс. */
        fun of(w: HomeWidget): SeatPlace = entries.firstOrNull {
            w.id == it.id || w.id.startsWith(it.id + "_")
        } ?: DRIVER
    }
}

/** Оранжевые палочки подогрева и сине-бирюзовые палочки вентиляции/обдува. */
private val SeatHeatColor = Color(0xFFFF8A3D)
private val SeatVentColor = Color(0xFF4FC3F7)

/** Раскладка одиночной карточки сиденья под её фактическую площадь (dp). */
private data class SeatScale(
    val pad: Float,
    val gap: Float,
    val titleSp: Float,
    val labelSp: Float,
    val headerH: Float,
    val icon: Float,
    val barH: Float,
    val presetH: Float,
    val presetSp: Float
)

private fun seatScale(widthDp: Float, heightDp: Float): SeatScale {
    val minSide = minOf(widthDp, heightDp).coerceAtLeast(1f)
    val pad = (minSide * 0.055f).coerceIn(8f, 22f)
    val gap = (minSide * 0.035f).coerceIn(4f, 12f)
    val titleSp = (minSide * 0.10f).coerceIn(13f, 24f)
    val labelSp = (minSide * 0.085f).coerceIn(11f, 17f)
    val headerH = (titleSp * 1.5f).coerceAtLeast(18f)
    val presetH = (minSide * 0.17f).coerceIn(24f, 38f)
    return SeatScale(
        pad = pad,
        gap = gap,
        titleSp = titleSp,
        labelSp = labelSp,
        headerH = headerH,
        icon = (headerH * 0.92f).coerceIn(16f, 34f),
        barH = (minSide * 0.060f).coerceIn(4f, 9f),
        presetH = presetH,
        presetSp = (minSide * 0.070f).coerceIn(12f, 17f)
    )
}

/**
 * Тап по палочке: цель ([SeatLevels.barTarget]) и взаимоисключение считает общая
 * очередь [SeatCommands] от свежего состояния — не от снимка до рекомпозиции.
 */
private fun seatTap(
    ctx: Context,
    place: SeatPlace,
    channel: SeatChannel,
    tapped: Int,
    onNotice: (String) -> Unit
) {
    val what = if (channel == SeatChannel.HEAT) "Подогрев, ${place.short}" else "Вентиляция, ${place.short}"
    SeatCommands.submit(ctx, SeatCommand.Bar(place.zone, channel, tapped, what), onNotice)
    seatHint(onNotice)
}

/** Пресет ставит один канал (взаимоисключение), второй обязательно гасится. */
private fun seatApplyPreset(
    ctx: Context,
    place: SeatPlace,
    preset: SeatPreset,
    onNotice: (String) -> Unit
) {
    SeatCommands.submit(
        ctx,
        SeatCommand.Preset(place.zone, preset.heat, preset.vent, "Пресет «${preset.name}»"),
        onNotice
    )
    seatHint(onNotice)
}

/** Штатно сиденья работают только при поданном высоком напряжении; команда всё равно уходит. */
private fun seatHint(onNotice: (String) -> Unit) {
    if (ClimateSignals.highVoltage(VehicleGateway.state.value.raw) == false) onNotice(SEAT_NO_POWER)
}

private const val SEAT_NO_POWER = "машина не запущена — сиденье может не включиться"

/**
 * Подписка карточки на поток машины: статусы сидений переписывают показанный
 * уровень (внешнее включение/выключение штатным окном, возврат на экран).
 * Несколько карточек на экране вызывают синхронизацию идемпотентно.
 */
@Composable
private fun SeatStatusEffect() {
    // Только пока экран виден (docs/CPU-LOAD.md): при возврате StateFlow сразу отдаёт
    // текущий снимок, так что внешние изменения подтянутся без потерь.
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            VehicleGateway.state.collect { SeatStatusSync.onVehicle(it) }
        }
    }
}

/** Раскладка общей карточки: 4 плитки в ряд на широкой карточке, иначе 2×2. */
internal fun seatsWide(widthDp: Float, heightDp: Float): Boolean = widthDp > heightDp * 1.55f

/** Состояние палочек для TalkBack: уровень, «выключено» или «неизвестно». */
internal fun seatLevelState(level: Int, known: Boolean): String = when {
    !known -> "уровень неизвестен"
    level <= 0 -> "выключено"
    else -> "уровень $level из ${SeatPresets.MAX_LEVEL}"
}

/**
 * Карточка одного сиденья: без чисел, как в штатном климате — три оранжевые
 * палочки подогрева и три сине-бирюзовые вентиляции/обдува. Тап по палочке
 * ставит уровень, повторный тап по верхней активной — выключает канал.
 * Пресеты внизу (диалог по чипу «✎»).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SeatWidget(
    w: HomeWidget,
    onLongClick: () -> Unit
) {
    val ctx = LocalContext.current
    val place = remember(w.id) { SeatPlace.of(w) }
    val custom by SeatPresetsRuntime.presets.collectAsState()
    val allStates by SeatLevelsRuntime.states.collectAsState()
    val state = allStates[place.name] ?: SeatChannelState()

    SeatStatusEffect()
    LaunchedEffect(Unit) {
        // Пресеты общие для всех карточек: список читается один раз при появлении.
        SeatPresetsRuntime.configure(ctx)
    }

    var notice by remember { mutableStateOf<String?>(null) }
    var noticeSeq by remember { mutableStateOf(0) }
    var showPresets by remember { mutableStateOf(false) }

    fun say(text: String) {
        notice = text
        noticeSeq++
    }
    LaunchedEffect(noticeSeq) {
        if (notice != null) {
            delay(4_000)
            notice = null
        }
    }

    val shape = RoundedCornerShape(CardScale.RADIUS_DP.dp)
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction)
    val accent = when {
        state.heat > 0 -> SeatHeatColor
        state.vent > 0 -> SeatVentColor
        else -> null
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = press.value
                scaleY = press.value
            }
            .clip(shape)
            .background(EvoGlassGradient)
            .border(1.dp, accent?.copy(alpha = 0.45f) ?: EvoLine.copy(alpha = 0.9f), shape)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = {},
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val s = seatScale(maxWidth.value, maxHeight.value)
            Column(Modifier.fillMaxSize().padding(s.pad.dp)) {
                Row(
                    Modifier.fillMaxWidth().height(s.headerH.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(s.icon.dp)
                            .clip(RoundedCornerShape((s.icon * 0.3f).dp))
                            .background(EvoAccent.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        LineIcon(LineIcons.seat, EvoAccent, (s.icon * 0.62f).dp)
                    }
                    Spacer(Modifier.width(s.gap.dp))
                    Text(
                        w.title.ifBlank { place.title }.let { t ->
                            if (!place.verified && "не проверено" !in t) "$t (не проверено)" else t
                        },
                        fontSize = s.titleSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(s.gap.dp))
                SeatChannelRow(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    icon = seatIcon(SeatChannel.HEAT, state.heat, s.icon),
                    color = SeatHeatColor,
                    level = state.heat,
                    known = state.heatKnown,
                    iconSize = s.icon,
                    barHeight = s.barH,
                    gap = s.gap,
                    label = "Подогрев, ${place.short}",
                    onLongClick = onLongClick,
                    onTap = { tapped -> seatTap(ctx, place, SeatChannel.HEAT, tapped) { say(it) } }
                )
                Spacer(Modifier.height(s.gap.dp))
                SeatChannelRow(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    icon = seatIcon(SeatChannel.VENT, state.vent, s.icon),
                    color = SeatVentColor,
                    level = state.vent,
                    known = state.ventKnown,
                    iconSize = s.icon,
                    barHeight = s.barH,
                    gap = s.gap,
                    label = "Вентиляция, ${place.short}",
                    onLongClick = onLongClick,
                    onTap = { tapped -> seatTap(ctx, place, SeatChannel.VENT, tapped) { say(it) } }
                )
                Spacer(Modifier.height((s.gap * 0.8f).dp))
                PresetRow(
                    presets = SeatPresets.builtIn + custom,
                    customCount = custom.size,
                    heat = state.heat,
                    vent = state.vent,
                    known = state.heatKnown && state.ventKnown,
                    scale = s,
                    onApply = { preset -> seatApplyPreset(ctx, place, preset) { say(it) } },
                    onEdit = { showPresets = true }
                )
                if (notice != null) {
                    Spacer(Modifier.height((s.gap * 0.5f).dp))
                    Text(
                        notice!!,
                        fontSize = s.presetSp.sp,
                        color = EvoWarn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }

    if (showPresets) {
        SeatPresetsDialog(
            custom = custom,
            onAdd = { SeatPresetsRuntime.add(it) },
            onRemove = { SeatPresetsRuntime.remove(it) },
            onDismiss = { showPresets = false }
        )
    }
}

/**
 * Подписка общей карточки на статус обогрева руля `0x21400423` (только пока
 * экран виден, как [SeatStatusEffect]).
 */
@Composable
private fun WheelHeatStatusEffect() {
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            VehicleGateway.state.collect { SteeringHeatRuntime.onVehicle(it) }
        }
    }
}

/**
 * Общая карточка «Сиденья и руль»: четыре сиденья сеткой 2×2 и полоса
 * «Руль» под ними (на широкой карточке — 4 сиденья и плитка руля в один ряд).
 * В плитке сиденья — имя зоны и две строки по три палочки: оранжевые
 * «подогрев», сине-бирюзовые «вентиляция/обдув». У руля — одна строка из трёх
 * оранжевых палочек (ступени 1–3, повторный тап по верхней — выкл). Без чисел и «−/+».
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SeatsWidget(
    w: HomeWidget,
    onLongClick: () -> Unit
) {
    val ctx = LocalContext.current
    val allStates by SeatLevelsRuntime.states.collectAsState()
    val wheel by SteeringHeatRuntime.state.collectAsState()
    SeatStatusEffect()
    WheelHeatStatusEffect()
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeSeq by remember { mutableStateOf(0) }

    fun say(text: String) {
        notice = text
        noticeSeq++
    }
    LaunchedEffect(noticeSeq) {
        if (notice != null) {
            delay(4_000)
            notice = null
        }
    }

    val shape = RoundedCornerShape(CardScale.RADIUS_DP.dp)
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction)
    val anyActive = (wheel.known && wheel.level > 0) || SeatPlace.entries.any { p ->
        val st = allStates[p.name]
        st != null && (st.heat > 0 || st.vent > 0)
    }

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
                if (anyActive) EvoAccent.copy(alpha = 0.42f) else EvoLine.copy(alpha = 0.9f),
                shape
            )
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = {},
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val minSide = minOf(maxWidth.value, maxHeight.value).coerceAtLeast(1f)
            val pad = (minSide * 0.045f).coerceIn(6f, 16f)
            val gap = (minSide * 0.030f).coerceIn(3f, 10f)
            val headerSp = (minSide * 0.075f).coerceIn(10f, 17f)
            val wide = seatsWide(maxWidth.value, maxHeight.value)
            Column(Modifier.fillMaxSize().padding(pad.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LineIcon(
                        LineIcons.seat,
                        EvoAccent,
                        (headerSp * 1.25f).coerceIn(12f, 22f).dp
                    )
                    Spacer(Modifier.width((gap * 0.7f).dp))
                    Text(
                        w.title.ifBlank { HomeLayoutParse.COMFORT_TITLE },
                        fontSize = headerSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height((gap * 0.55f).dp))
                if (wide) {
                    Row(
                        Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(gap.dp)
                    ) {
                        SeatPlace.entries.forEach { place ->
                            SeatTile(
                                place = place,
                                state = allStates[place.name] ?: SeatChannelState(),
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                ctx = ctx,
                                onLongClick = onLongClick,
                                onNotice = { say(it) }
                            )
                        }
                        WheelHeatTile(
                            state = wheel,
                            strip = false,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            ctx = ctx,
                            onLongClick = onLongClick,
                            onNotice = { say(it) }
                        )
                    }
                } else {
                    Column(
                        Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(gap.dp)
                    ) {
                        listOf(
                            SeatPlace.DRIVER to SeatPlace.PASSENGER,
                            SeatPlace.REAR_LEFT to SeatPlace.REAR_RIGHT
                        ).forEach { (left, right) ->
                            Row(
                                Modifier.weight(1f).fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(gap.dp)
                            ) {
                                for (place in listOf(left, right)) {
                                    SeatTile(
                                        place = place,
                                        state = allStates[place.name] ?: SeatChannelState(),
                                        modifier = Modifier.weight(1f).fillMaxHeight(),
                                        ctx = ctx,
                                        onLongClick = onLongClick,
                                        onNotice = { say(it) }
                                    )
                                }
                            }
                        }
                        WheelHeatTile(
                            state = wheel,
                            strip = true,
                            modifier = Modifier.weight(WHEEL_STRIP_WEIGHT).fillMaxWidth(),
                            ctx = ctx,
                            onLongClick = onLongClick,
                            onNotice = { say(it) }
                        )
                    }
                }
            }
        }
        if (notice != null) {
            Text(
                notice!!,
                fontSize = 11.sp,
                color = EvoWarn,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(EvoCard2.copy(alpha = 0.95f))
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }
    }
}

/** Доля высоты полосы «Руль» относительно ряда сидений (2×2-раскладка). */
internal const val WHEEL_STRIP_WEIGHT = 0.6f

/**
 * Обогрев руля в общей карточке: «Руль», статус (выкл/1/2/3/?) и три оранжевые
 * палочки. [strip] — полоса во всю ширину под сиденьями (имя слева, палочки
 * посередине, статус справа); иначе — плитка в ряду с сиденьями (широкая карточка).
 * Команда — [SteeringHeatCommands] (`0x214002c1`), статус — `0x21400423`.
 */
@Composable
private fun WheelHeatTile(
    state: SteeringHeatState,
    strip: Boolean,
    modifier: Modifier,
    ctx: Context,
    onLongClick: () -> Unit,
    onNotice: (String) -> Unit
) {
    val active = state.known && state.level > 0
    val shape = RoundedCornerShape(12.dp)
    val edge = if (active) SeatHeatColor.copy(alpha = 0.52f) else EvoLine.copy(alpha = 0.75f)
    val status = SteeringHeat.label(state.level, state.known)
    BoxWithConstraints(
        modifier = modifier
            .clip(shape)
            .background(EvoCard2.copy(alpha = 0.72f))
            .border(1.dp, edge, shape)
    ) {
        val minSide = minOf(maxWidth.value, maxHeight.value).coerceAtLeast(1f)
        val pad = (minSide * 0.12f).coerceIn(4f, 12f)
        val gap = (minSide * 0.08f).coerceIn(2f, 8f)
        val labelSp = if (strip) (maxHeight.value * 0.30f).coerceIn(9f, 18f)
        else minOf(maxHeight.value * 0.17f, maxWidth.value * 0.095f).coerceIn(9f, 18f)
        val iconSize = (minSide * (if (strip) 0.38f else 0.16f)).coerceIn(10f, 22f)
        val barH = (minSide * (if (strip) 0.14f else 0.065f)).coerceIn(3.5f, 8f)
        val name: @Composable (Modifier) -> Unit = { m ->
            Text(
                "Руль",
                fontSize = labelSp.sp,
                fontWeight = FontWeight.SemiBold,
                color = EvoFg,
                maxLines = 1,
                modifier = m
            )
        }
        val statusText: @Composable () -> Unit = {
            Text(
                status,
                fontSize = labelSp.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (active) SeatHeatColor else EvoMuted,
                maxLines = 1
            )
        }
        val bars: @Composable (Modifier) -> Unit = { m ->
            SeatChannelRow(
                modifier = m,
                icon = if (iconSize < SEAT_ICON_MIN) LineIcons.heat else LineIcons.wheelHeat,
                color = SeatHeatColor,
                level = state.level,
                known = state.known,
                iconSize = iconSize,
                barHeight = barH,
                gap = gap,
                label = "Обогрев руля",
                onLongClick = onLongClick
            ) { tapped -> SteeringHeatCommands.submit(ctx, tapped, onNotice) }
        }
        if (strip) {
            Row(
                Modifier.fillMaxSize().padding(horizontal = pad.dp, vertical = (pad * 0.4f).dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                name(Modifier.semantics { contentDescription = "Руль, ${SteeringHeat.stateDescription(state.level, state.known)}" })
                Spacer(Modifier.width((gap * 1.5f).dp))
                bars(Modifier.weight(1f).fillMaxHeight())
                Spacer(Modifier.width((gap * 1.5f).dp))
                statusText()
            }
        } else {
            Column(Modifier.fillMaxSize().padding(pad.dp)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) {
                            contentDescription = "Руль, ${SteeringHeat.stateDescription(state.level, state.known)}"
                        },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    name(Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width((gap * 0.6f).dp))
                    statusText()
                }
                Spacer(Modifier.height((gap * 0.35f).dp))
                bars(Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}

/**
 * Одна плитка общей карточки: имя зоны + подогрев + вентиляция/обдув.
 * Все зоны проверены ([SeatPlace.verified] = true) — метки «!» и жёлтой рамки нет.
 */
@Composable
private fun SeatTile(
    place: SeatPlace,
    state: SeatChannelState,
    modifier: Modifier,
    ctx: Context,
    onLongClick: () -> Unit,
    onNotice: (String) -> Unit
) {
    val accent = when {
        state.heat > 0 -> SeatHeatColor
        state.vent > 0 -> SeatVentColor
        else -> null
    }
    val shape = RoundedCornerShape(12.dp)
    val edge = accent?.copy(alpha = 0.52f)
        ?: if (place.verified) EvoLine.copy(alpha = 0.75f) else EvoWarn.copy(alpha = 0.45f)
    BoxWithConstraints(
        modifier = modifier
            .clip(shape)
            .background(EvoCard2.copy(alpha = 0.72f))
            .border(1.dp, edge, shape)
    ) {
        val minSide = minOf(maxWidth.value, maxHeight.value).coerceAtLeast(1f)
        val pad = (minSide * 0.075f).coerceIn(4f, 12f)
        val gap = (minSide * 0.050f).coerceIn(2f, 8f)
        val labelSp = minOf(maxHeight.value * 0.17f, maxWidth.value * 0.095f).coerceIn(9f, 18f)
        val iconSize = (minSide * 0.16f).coerceIn(10f, 22f)
        val barH = (minSide * 0.065f).coerceIn(3.5f, 8f)
        Column(Modifier.fillMaxSize().padding(pad.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {
                        contentDescription = seatTileDescription(place.compact, place.verified)
                    },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    place.compact,
                    fontSize = labelSp.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = EvoFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (!place.verified) {
                    Spacer(Modifier.width((gap * 0.6f).dp))
                    Text(
                        "!",
                        fontSize = labelSp.sp,
                        fontWeight = FontWeight.Bold,
                        color = EvoWarn,
                        maxLines = 1
                    )
                }
            }
            Spacer(Modifier.height((gap * 0.35f).dp))
            SeatChannelRow(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                icon = seatIcon(SeatChannel.HEAT, state.heat, iconSize),
                color = SeatHeatColor,
                level = state.heat,
                known = state.heatKnown,
                iconSize = iconSize,
                barHeight = barH,
                gap = gap,
                label = "Подогрев, ${place.short}",
                onLongClick = onLongClick
            ) { tapped -> seatTap(ctx, place, SeatChannel.HEAT, tapped, onNotice) }
            Spacer(Modifier.height((gap * 0.25f).dp))
            SeatChannelRow(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                icon = seatIcon(SeatChannel.VENT, state.vent, iconSize),
                color = SeatVentColor,
                level = state.vent,
                known = state.ventKnown,
                iconSize = iconSize,
                barHeight = barH,
                gap = gap,
                label = "Вентиляция, ${place.short}",
                onLongClick = onLongClick
            ) { tapped -> seatTap(ctx, place, SeatChannel.VENT, tapped, onNotice) }
        }
    }
}

/** Подпись плитки для TalkBack: непроверенная зона явно помечена. */
internal fun seatTileDescription(name: String, verified: Boolean): String =
    if (verified) name else "$name, не проверено"

/** Мельче сиденье с волнами сливается в пятно: остаются волны или вентилятор, а место названо в заголовке плитки. */
private const val SEAT_ICON_MIN = 18f

internal fun seatIcon(channel: SeatChannel, level: Int, sizeDp: Float): EvoIcon = when {
    channel == SeatChannel.HEAT -> if (sizeDp < SEAT_ICON_MIN) LineIcons.heat else LineIcons.seatHeat(level)
    else -> if (sizeDp < SEAT_ICON_MIN) LineIcons.fan else LineIcons.seatVent(level)
}

/** Строка канала: иконка (сиденье с волнами или стрелками, руль) + три кликабельные палочки. */
@Composable
private fun SeatChannelRow(
    modifier: Modifier,
    icon: EvoIcon,
    color: Color,
    level: Int,
    known: Boolean,
    iconSize: Float,
    barHeight: Float,
    gap: Float,
    label: String,
    onLongClick: () -> Unit,
    onTap: (Int) -> Unit
) {
    val active = known && level > 0
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        LineIcon(icon, if (active) color else color.copy(alpha = 0.45f), iconSize.dp)
        Spacer(Modifier.width((gap * 0.7f).dp))
        SeatBars(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            level = level,
            known = known,
            color = color,
            barHeight = barHeight,
            label = label,
            onLongClick = onLongClick,
            onTap = onTap
        )
    }
}

/**
 * Три палочки уровня. Заполнены до [level]; при неизвестном уровне не горят.
 * Текущий уровень по палочкам не подписывается числом — для TalkBack он в
 * `stateDescription`. Долгое нажатие на палочке — вход в режим правки (как у
 * карточки), иначе на общей карточке палочки закрывают почти всю площадь.
 *
 * Зона касания — вся палочка на полную высоту строки. На минимальной общей
 * карточке 3×2 строка ниже 48 dp: раскладку не ломаем, цель — максимум доступной.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SeatBars(
    modifier: Modifier,
    level: Int,
    known: Boolean,
    color: Color,
    barHeight: Float,
    label: String,
    onLongClick: () -> Unit,
    onTap: (Int) -> Unit
) {
    val levelState = seatLevelState(level, known)
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy((barHeight * 0.55f).dp)
    ) {
        for (i in 1..SeatPresets.MAX_LEVEL) {
            val on = known && level >= i
            val fill by animateColorAsState(
                targetValue = if (on) color else EvoMuted.copy(alpha = 0.24f),
                animationSpec = tween(EvoMotion.COLOR_MS),
                label = "seatBar$i"
            )
            val topActive = known && level == i
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape((barHeight * 0.8f).dp))
                    .semantics { stateDescription = "$label: $levelState" }
                    .combinedClickable(
                        role = Role.Button,
                        onClickLabel = if (topActive) "$label: выключить" else "$label: уровень $i",
                        onLongClickLabel = "Режим правки",
                        onLongClick = onLongClick,
                        onClick = { onTap(i) }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(barHeight.dp)
                        .clip(RoundedCornerShape(50))
                        .background(fill)
                )
            }
        }
    }
}

/** Пресеты внизу: встроенные и ; «✎» открывает диалог добавления/удаления. */
@Composable
private fun PresetRow(
    presets: List<SeatPreset>,
    customCount: Int,
    heat: Int,
    vent: Int,
    known: Boolean,
    scale: SeatScale,
    onApply: (SeatPreset) -> Unit,
    onEdit: () -> Unit
) {
    Row(Modifier.fillMaxWidth().height(scale.presetH.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy((scale.gap * 0.7f).dp)
        ) {
            presets.forEach { preset ->
                PresetChip(
                    text = preset.name,
                    // Сравниваем с тем, что пресет реально ставит (один канал): старый
                    // пресет с обоими уровнями > 0 подсвечивается по подогреву.
                    active = known && SeatLevels.presetActive(preset, heat, vent),
                    height = scale.presetH,
                    fontSp = scale.presetSp,
                    onClick = { onApply(preset) }
                )
            }
        }
        Spacer(Modifier.width((scale.gap * 0.7f).dp))
        val hint = if (customCount >= SeatPresets.MAX) "Пользовательских пресетов: $customCount" else "Пользовательские пресеты"
        PresetChip(
            text = "",
            icon = LineIcons.edit,
            active = false,
            height = scale.presetH,
            fontSp = scale.presetSp,
            description = hint,
            onClick = onEdit
        )
    }
}

@Composable
private fun PresetChip(
    text: String,
    active: Boolean,
    height: Float,
    fontSp: Float,
    description: String? = null,
    icon: EvoIcon? = null,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape((height * 0.32f).dp)
    val background by animateColorAsState(
        targetValue = if (active) EvoAccentSoft else EvoCard2,
        animationSpec = tween(EvoMotion.COLOR_MS),
        label = "seatPresetBg"
    )
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .clip(shape)
            .background(background)
            .border(1.dp, if (active) EvoAccentEdge else EvoLine, shape)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .padding(horizontal = (height * 0.34f).dp),
        contentAlignment = Alignment.Center
    ) {
        val tint = if (active) EvoFg else EvoMuted
        if (icon != null) LineIcon(icon, tint, (fontSp * 1.3f).dp)
        else Text(
            text,
            fontSize = fontSp.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            color = tint,
            maxLines = 1
        )
    }
}

/**
 * Диалог пресетов: пользовательские пресеты можно удалить и добавить новый (имя + уровни).
 * Встроенные показаны для справки и не удаляются.
 */
@Composable
private fun SeatPresetsDialog(
    custom: List<SeatPreset>,
    onAdd: (SeatPreset) -> Boolean,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    var heat by remember { mutableStateOf(2) }
    var vent by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val full = custom.size >= SeatPresets.MAX

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Пресеты сиденья", color = EvoFg, fontSize = 24.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Пресет включает либо подогрев, либо вентиляцию: второй канал " +
                        "он выключает (вместе они не работают). Уровни 0…" +
                        "${SeatPresets.MAX_LEVEL}; карточка показывает фактический уровень " +
                        "из машины, в том числе выбранный в штатном окне.",
                    fontSize = 16.sp,
                    color = EvoMuted
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "Встроенные: " + SeatPresets.builtIn.joinToString(" · ") { it.name },
                    fontSize = 16.sp,
                    color = EvoFg
                )
                if (custom.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text("Пользовательские пресеты", fontSize = 16.sp, color = EvoMuted)
                    custom.forEach { preset ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(preset.name, fontSize = 19.sp, color = EvoFg)
                                Text(
                                    "подогрев ${preset.heat} · вентиляция ${preset.vent}",
                                    fontSize = 14.sp,
                                    color = EvoMuted
                                )
                            }
                            TextButton(onClick = { onRemove(preset.name) }) {
                                Text("Удалить", color = EvoMuted, fontSize = 16.sp)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text("Новый пресет", fontSize = 16.sp, color = EvoMuted)
                Spacer(Modifier.height(6.dp))
                BasicTextField(
                    value = name,
                    onValueChange = {
                        name = it.take(SeatPresets.NAME_MAX)
                        error = null
                    },
                    singleLine = true,
                    textStyle = TextStyle(color = EvoFg, fontSize = 18.sp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(EvoCard2)
                        .border(1.dp, EvoLine, RoundedCornerShape(12.dp))
                        .padding(14.dp)
                )
                Spacer(Modifier.height(10.dp))
                // Подогрев и вентиляция взаимоисключающие: ненулевой один обнуляет другой.
                DialogStepper("Подогрев", heat) { heat = it; if (it > 0) vent = 0 }
                DialogStepper("Вентиляция", vent) { vent = it; if (it > 0) heat = 0 }
                if (error != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(error!!, fontSize = 15.sp, color = EvoWarn)
                }
                Spacer(Modifier.height(6.dp))
                TextButton(
                    enabled = name.isNotBlank() && !full,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        val clean = SeatPresets.normalizeName(name)
                        when {
                            clean.isEmpty() -> error = "Введите имя"
                            SeatPresets.isBuiltIn(clean) -> error = "Имя занято встроенным пресетом"
                            custom.size >= SeatPresets.MAX -> error = "Не больше ${SeatPresets.MAX} пресетов"
                            !onAdd(SeatPreset(clean, heat, vent)) ->
                                error = "Не удалось сохранить (лимит или имя)"
                            else -> {
                                name = ""
                                heat = 2
                                vent = 0
                                error = null
                            }
                        }
                    }
                ) {
                    Text(if (full) "Лимит ${SeatPresets.MAX}" else "Добавить", color = EvoAccent, fontSize = 18.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Готово", color = EvoAccent, fontSize = 20.sp)
            }
        }
    )
}

/** Строка «Подогрев: − 2 +» в диалоге пресетов. */
@Composable
private fun DialogStepper(label: String, value: Int, onChange: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 17.sp, color = EvoMuted, modifier = Modifier.weight(1f))
        TextButton(
            enabled = value > 0,
            modifier = Modifier.size(48.dp),
            onClick = { onChange(value - 1) }
        ) { LineIcon(LineIcons.minus, EvoAccent, 26.dp) }
        Text(
            "$value",
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            color = EvoFg,
            modifier = Modifier.padding(horizontal = 12.dp)
        )
        TextButton(
            enabled = value < SeatPresets.MAX_LEVEL,
            modifier = Modifier.size(48.dp),
            onClick = { onChange(value + 1) }
        ) { LineIcon(LineIcons.plus, EvoAccent, 26.dp) }
    }
}
