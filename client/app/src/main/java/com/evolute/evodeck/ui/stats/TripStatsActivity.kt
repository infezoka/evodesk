package com.evolute.evodeck.ui.stats

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.TripLogger
import com.evolute.evodeck.core.trip.DayTotals
import com.evolute.evodeck.core.trip.TripFeed
import com.evolute.evodeck.core.trip.TripMetrics
import com.evolute.evodeck.core.trip.TripPicker
import com.evolute.evodeck.core.trip.TripStats
import com.evolute.evodeck.core.trip.TripStore
import com.evolute.evodeck.ui.home.CardScale
import com.evolute.evodeck.ui.home.LineIcon
import com.evolute.evodeck.ui.home.LineIcons
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoBgGradient
import com.evolute.evodeck.ui.theme.EvoCardGradient
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoTheme
import com.evolute.evodeck.ui.theme.EvoWarn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Экран «Статистика поездки»: плитки, кольцо EV/ДВС, разбивка батареи и двигателя. */
class TripStatsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EvoTheme {
                Box(Modifier.fillMaxSize().background(EvoBgGradient)) { TripStatsScreen() }
            }
        }
    }
}

private fun loadState(ctx: Context): TripFeed.Snapshot = TripFeed.snapshot(ctx)

@Composable
private fun TripStatsScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // Первый кадр — без чтения файлов в главном потоке: история/CSV читаются на IO.
    var state by remember { mutableStateOf<TripFeed.Snapshot?>(null) }
    var rotateNotice by remember { mutableStateOf<String?>(null) }
    var rotating by remember { mutableStateOf(false) }
    var noticeJob by remember { mutableStateOf<Job?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                state = withContext(Dispatchers.IO) { loadState(ctx) }
                delay(1_000)
            }
        }
    }
    fun showNotice(text: String) {
        rotateNotice = text
        noticeJob?.cancel()
        noticeJob = scope.launch {
            delay(4_000)
            if (rotateNotice == text) rotateNotice = null
        }
    }
    val snap = state
    val s = snap?.stats
    Column(
        Modifier.fillMaxSize().navigationBarsPadding()
            .padding(start = 32.dp, end = 32.dp, top = 18.dp, bottom = 20.dp)
    ) {
        Header(
            snap,
            rotating = rotating,
            onBack = { (ctx as? ComponentActivity)?.finish() },
            onNew = {
                if (rotating) return@Header
                rotating = true
                scope.launch {
                    try {
                        val r = withContext(Dispatchers.IO) { TripLogger.requestRotate(ctx) }
                        if (r == TripLogger.RotateResult.REQUESTED) {
                            // Владелец записи забирает запрос раз в секунду; не забрал за
                            // 3 с — сообщаем и убираем запрос, чтобы он не сработал позже.
                            var pending = true
                            repeat(15) {
                                if (!pending) return@repeat
                                delay(200)
                                pending = withContext(Dispatchers.IO) { TripStore.rotatePending(ctx) }
                            }
                            if (pending) {
                                withContext(Dispatchers.IO) { TripStore.clearRotateRequest(ctx) }
                                showNotice("Запись не ответила — новая поездка не начата")
                            } else {
                                showNotice("Новая поездка начата")
                            }
                        } else {
                            showNotice(
                                when (r) {
                                    TripLogger.RotateResult.ROTATED -> "Новая поездка начата"
                                    TripLogger.RotateResult.NOT_RECORDING -> "Запись не идёт — новая поездка не начата"
                                    TripLogger.RotateResult.FAILED -> "Не удалось передать запрос новой поездки"
                                    else -> "Новая поездка начата"
                                }
                            )
                        }
                        TripFeed.invalidate()
                        state = withContext(Dispatchers.IO) { loadState(ctx) }
                    } finally {
                        rotating = false
                    }
                }
            }
        )
        rotateNotice?.let {
            Text(it, color = EvoMuted, fontSize = 14.sp)
        }
        Spacer(Modifier.height(18.dp))
        if (snap == null) {
            Text("Загрузка…", color = EvoMuted, fontSize = 16.sp)
            return@Column
        }
        if (s == null) {
            Empty()
            return@Column
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            snap.current?.let { CurrentSession(snap.kind, it) }
            if (snap.kind == TripPicker.Kind.PARKED) {
                Text(
                    "За эту запись машина не ехала. Расход и скорость появятся после первых 500 м",
                    color = EvoMuted, fontSize = 16.sp
                )
            }
            Tiles(s)
            RingBlock(s)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                InfoCard("Батарея", Modifier.weight(1f).heightIn(min = 250.dp)) {
                    BreakdownRow("Из ВВБ", TripMetrics.one(s.battUsedKwh) + " кВт·ч")
                    BreakdownRow("Рекуперация", TripMetrics.one(s.regenKwh) + " кВт·ч" +
                        (if (s.regenAssumed) " ≈" else "") +
                        (TripMetrics.regenPct(s)?.let { " · $it %" } ?: ""))
                    BreakdownRow("От генератора", TripMetrics.one(s.generatorKwh) + " кВт·ч")
                    BreakdownRow("От сети", TripMetrics.one(s.gridKwh) + " кВт·ч")
                    BreakdownRow("Прочее", TripMetrics.one(s.otherInKwh) + " кВт·ч")
                    BreakdownRow("SOC", socText(s))
                    if (s.regenAssumed) {
                        Text(
                            "≈ нет сигнала оборотов ДВС: часть рекуперации может быть генератором",
                            color = EvoWarn, fontSize = 12.sp
                        )
                    }
                }
                InfoCard("Двигатель", Modifier.weight(1f).heightIn(min = 250.dp)) {
                    val known = s.engineKnownMs > 0
                    BreakdownRow("Моточасы", if (known) TripStats.formatKnown(s.engineMs) else "—")
                    BreakdownRow(
                        "В движении / стоянке",
                        if (known) TripStats.formatKnown(s.engineMovingMs) + " / " +
                            TripStats.formatKnown(s.engineParkedMs) else "—"
                    )
                    BreakdownRow("Пуски", if (known) s.engineStarts.toString() else "—")
                    BreakdownRow("Топливо", fuelText(s))
                    if (!known) {
                        Text("нет сигнала оборотов ДВС", color = EvoWarn, fontSize = 13.sp)
                    }
                    TripMetrics.engineDoubt(s, snap.rpmProven)?.let {
                        Text(it, color = EvoWarn, fontSize = 13.sp)
                    }
                    if (TripMetrics.fuelLevelStuck(s)) {
                        val estimated = TripMetrics.fuelUse(s)?.estimated == true
                        Text(
                            "≈ датчик уровня топлива не меняется (ступень 12.5 %)" +
                                if (estimated) ": оценка по запасу хода" else "",
                            color = EvoWarn, fontSize = 12.sp
                        )
                    }
                }
            }
            if (s.gapMs > 0 || s.noPowerMs > 0) {
                Text(
                    "Качество данных: разрывы ${TripStats.formatDuration(s.gapMs)}, без мощности ${TripStats.formatDuration(s.noPowerMs)}",
                    color = EvoMuted, fontSize = 13.sp
                )
            }
            DayLine(snap.day)
        }
    }
}

/** Текущая сессия, пока экран показывает вместо неё прошлую поездку. */
@Composable
private fun CurrentSession(kind: TripPicker.Kind, cur: TripStats) {
    if (kind != TripPicker.Kind.LAST) return
    val charging = cur.gridKwh > 0.01
    val what = if (TripPicker.isMoved(cur)) "поездка" else if (charging) "стоянка · зарядка" else "стоянка"
    val tail = buildString {
        if (cur.durationMs > 0) append(" · ").append(TripStats.formatDuration(cur.durationMs))
        if (charging) append(" · +").append(TripMetrics.one(cur.gridKwh)).append(" кВт·ч от сети")
    }
    Text("Сейчас: $what$tail · запись идёт", color = EvoMuted, fontSize = 14.sp)
}

@Composable
private fun DayLine(day: DayTotals) {
    val text = if (day.trips == 0) {
        "Сегодня поездок не было"
    } else {
        "Сегодня: ${TripMetrics.one(day.km)} км · ${TripStats.formatDuration(day.durationMs)}" +
            " · ${TripMetrics.one(day.battUsedKwh)} кВт·ч из ВВБ · " +
            "${day.trips} ${recordsWord(day.trips)}"
    }
    Text(text, color = EvoMuted, fontSize = 14.sp)
}

private fun recordsWord(n: Int): String = when {
    n % 10 == 1 && n % 100 != 11 -> "запись"
    n % 10 in 2..4 && n % 100 !in 12..14 -> "записи"
    else -> "записей"
}

@Composable
private fun Header(
    snap: TripFeed.Snapshot?,
    rotating: Boolean,
    onBack: () -> Unit,
    onNew: () -> Unit
) {
    val s = snap?.stats
    val time = remember { SimpleDateFormat("HH:mm", Locale.ROOT) }
    val dayTime = remember { SimpleDateFormat("dd.MM HH:mm", Locale.ROOT) }
    val day = remember { SimpleDateFormat("yyyyMMdd", Locale.ROOT) }

    fun range(st: TripStats): String {
        if (st.startWall <= 0L || st.endWall <= 0L) return "нет записи"
        val end = time.format(Date(st.endWall))
        val start = time.format(Date(st.startWall))
        val d = day.format(Date(st.startWall))
        val today = day.format(Date())
        val yesterday = day.format(Date(System.currentTimeMillis() - 86_400_000L))
        return when (d) {
            today -> "$start–$end"
            yesterday -> "вчера $start–$end"
            else -> "${dayTime.format(Date(st.startWall))}–$end"
        }
    }

    val whenText = if (s != null) "${range(s)} · ${TripStats.formatDuration(s.durationMs)}" else "нет записи"
    val (status, statusColor) = when (snap?.kind) {
        TripPicker.Kind.LIVE -> "● запись" to EvoAccent
        TripPicker.Kind.PARKED ->
            (if (snap.recording) "стоянка / зарядка" else "последняя запись · стоянка") to EvoMuted
        TripPicker.Kind.LAST -> "последняя поездка" to EvoMuted
        else -> "" to EvoMuted
    }
    val subtitle = if (status.isBlank()) whenText else "$whenText · $status"
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(88.dp, 64.dp).clip(RoundedCornerShape(16.dp)).background(EvoCardGradient)
                .border(1.dp, EvoLine, RoundedCornerShape(16.dp)).clickable(onClick = onBack),
            contentAlignment = Alignment.Center
        ) { LineIcon(LineIcons.back, EvoFg, 30.dp) }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text("Статистика поездки", color = EvoFg, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
            Text(
                subtitle,
                color = statusColor, fontSize = 15.sp
            )
        }
        if (snap != null && snap.recording && !rotating) {
            Box(
                Modifier.heightIn(min = 64.dp).clip(RoundedCornerShape(16.dp))
                    .background(EvoCardGradient).border(1.dp, EvoLine, RoundedCornerShape(16.dp))
                    .clickable(onClick = onNew).padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center
            ) { Text("Новая поездка", color = EvoFg, fontSize = 17.sp) }
        }
    }
}

@Composable
private fun Empty() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Поездок ещё нет", color = EvoFg, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(
                "Запись идёт, пока EvoDeck получает данные машины; поездки за день появятся здесь",
                color = EvoMuted, fontSize = 18.sp
            )
        }
    }
}

@Composable
private fun Tiles(s: TripStats) {
    val distanceSub = if (TripPicker.isMoved(s)) {
        "время ${TripStats.formatDuration(s.durationMs)}"
    } else {
        "нет движения · ${TripStats.formatDuration(s.durationMs)}"
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Tile("Пробег", TripMetrics.one(s.distanceKm), "км", distanceSub, Modifier.weight(1f))
        Tile(
            "Расход ВВБ",
            TripMetrics.one(TripMetrics.per100(s.battUsedKwh, s.distanceKm)),
            "кВт·ч/100 км",
            "из ВВБ ${TripMetrics.one(s.battUsedKwh)} · в движении " +
                TripMetrics.one(TripMetrics.per100(s.battUsedMovingKwh, s.distanceKm)),
            Modifier.weight(1f)
        )
        val fuel = TripMetrics.fuelUse(s)
        val rangeOnly = TripMetrics.fuelRangeOnlyKm(s)
        val fuelValue = when {
            rangeOnly != null -> if (rangeOnly > 0) "−$rangeOnly" else "0"
            fuel == null -> "—"
            fuel.pct <= 0.0 -> "0.0"
            else -> (if (fuel.estimated) "≈−" else "−") + TripMetrics.one(fuel.pct)
        }
        val fuelSub = when {
            rangeOnly != null -> "запаса хода · датчик уровня недоступен"
            fuel == null -> "нет данных о топливе"
            fuel.estimated -> "бака по запасу хода −${fuel.rangeDropKm} км"
            else -> "израсходовано" + (fuel.rangeDropKm?.takeIf { it > 0 }?.let { " · запас −$it км" } ?: "")
        }
        val fuelUnit = when {
            rangeOnly != null -> "км"
            fuel != null -> "%"
            else -> ""
        }
        Tile("Топливо", fuelValue, fuelUnit, fuelSub, Modifier.weight(1f))
        val moving = TripPicker.isMoved(s)
        Tile(
            "Скорость",
            TripMetrics.int(if (moving) TripMetrics.avgKmh(s.distanceKm, s.durationMs) else null),
            "км/ч",
            if (moving) "в среднем · в движении " +
                TripMetrics.int(TripMetrics.avgKmh(s.distanceKm, s.movingMs))
            else "стоянка",
            Modifier.weight(1f)
        )
    }
}

@Composable
private fun Tile(title: String, value: String, unit: String, sub: String, modifier: Modifier) {
    BoxWithConstraints(
        modifier.height(180.dp).clip(RoundedCornerShape(22.dp)).background(EvoCardGradient)
            .border(1.dp, EvoLine, RoundedCornerShape(22.dp)).padding(16.dp)
    ) {
        val sizes = CardScale.of(maxWidth.value, maxHeight.value)
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
            Text(title, color = EvoMuted, fontSize = sizes.labelSp.sp)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    value, color = EvoFg, fontSize = sizes.heroSp.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(6.dp))
                Text(unit, color = EvoMuted, fontSize = sizes.unitSp.sp, modifier = Modifier.padding(bottom = 8.dp))
            }
            Text(sub, color = EvoMuted, fontSize = sizes.labelSp.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RingBlock(s: TripStats) {
    val ev = s.distanceEvKm
    val ice = s.distanceIceKm
    val unknown = s.distanceUnknownKm
    val shares = TripMetrics.shares(ev, ice, unknown)
    Box(
        Modifier.fillMaxWidth().heightIn(min = 220.dp).clip(RoundedCornerShape(24.dp))
            .background(EvoCardGradient).border(1.dp, EvoLine, RoundedCornerShape(24.dp)).padding(18.dp)
    ) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(190.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val stroke = size.minDimension * 0.13f
                    val d = size.minDimension - stroke
                    val topLeft = Offset((size.width - d) / 2, (size.height - d) / 2)
                    val arc = Size(d, d)
                    drawArc(EvoLine.copy(alpha = 0.5f), 0f, 360f, false, topLeft, arc, style = Stroke(stroke))
                    val gap = if (listOf(ev, ice, unknown).count { it > 0 } > 1) 3f else 0f
                    var start = -90f
                    val colors = listOf(EvoAccent, EvoWarn, EvoMuted.copy(alpha = 0.35f))
                    shares.forEachIndexed { i, pct ->
                        if (pct > 0) {
                            val sweep = pct / 100f * 360f
                            drawArc(
                                colors[i], start + gap / 2, (sweep - gap).coerceAtLeast(0.5f), false,
                                topLeft, arc, style = Stroke(stroke, cap = StrokeCap.Butt)
                            )
                            start += sweep
                        }
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(TripMetrics.one(s.distanceKm), color = EvoFg, fontSize = 36.sp, fontWeight = FontWeight.SemiBold)
                    Text("км", color = EvoMuted, fontSize = 16.sp)
                }
            }
            Spacer(Modifier.width(28.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Legend(EvoAccent, "Электричество", shares[0], ev)
                Legend(EvoWarn, "Генератор", shares[1], ice)
                if (unknown > 0.05) Legend(EvoMuted, "Неизвестно", shares[2], unknown)
                val engineInfo = if (s.engineKnownMs > 0L) "ДВС: ${s.engineStarts} пуск." else "ДВС: нет данных"
                Text(
                    "SOC ${socText(s)} · $engineInfo",
                    color = EvoMuted, fontSize = 14.sp
                )
            }
        }
    }
}

@Composable
private fun Legend(color: Color, title: String, pct: Int, km: Double) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(16.dp).clip(RoundedCornerShape(8.dp)).background(color))
            Spacer(Modifier.width(10.dp))
            Text(title, color = EvoFg, fontSize = 20.sp, maxLines = 1)
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text("$pct %", color = EvoFg, fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(10.dp))
            Text("· ${TripMetrics.one(km)} км", color = EvoMuted, fontSize = 18.sp)
        }
    }
}

@Composable
private fun InfoCard(title: String, modifier: Modifier, rows: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(24.dp)).background(EvoCardGradient)
            .border(1.dp, EvoLine, RoundedCornerShape(24.dp)).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(title, color = EvoFg, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(2.dp))
        rows()
    }
}

@Composable
private fun ColumnScope.BreakdownRow(key: String, value: String) {
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(key, color = EvoMuted, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Text(value, color = EvoFg, fontSize = 18.sp, fontWeight = FontWeight.Medium)
    }
}

private fun socText(s: TripStats): String {
    val a = s.socStart
    val b = s.socEnd
    return if (a != null && b != null) "${TripMetrics.int(a)} → ${TripMetrics.int(b)} %" else "—"
}

private fun fuelText(s: TripStats): String {
    TripMetrics.fuelRangeOnlyKm(s)?.let { return if (it > 0) "запас хода −$it км" else "запас хода не менялся" }
    val fuel = TripMetrics.fuelUse(s) ?: return "нет данных"
    val pct = (if (fuel.estimated) "≈ " else "") + TripMetrics.one(fuel.pct) + " %"
    val drop = fuel.rangeDropKm?.takeIf { it > 0 }?.let { " · −$it км" } ?: ""
    return pct + drop
}
