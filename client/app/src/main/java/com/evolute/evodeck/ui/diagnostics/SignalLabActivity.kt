package com.evolute.evodeck.ui.diagnostics

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.DoorControl
import com.evolute.evodeck.core.DoorMapStore
import com.evolute.evodeck.core.DoorSignals
import com.evolute.evodeck.core.EngineRpmCard
import com.evolute.evodeck.core.EngineSignals
import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.ui.cluster.DoorStatus
import com.evolute.evodeck.ui.cluster.DoorStatusIcon
import com.evolute.evodeck.core.RangeSignals
import com.evolute.evodeck.core.SignalMapStore
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.adas.AdasMonitor
import com.evolute.evodeck.core.brakelight.AutoStopKind
import com.evolute.evodeck.core.compat.CompatRuntime
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.core.learn.LearnedCommands
import com.evolute.evodeck.core.charge.ChargeState
import com.evolute.evodeck.core.tires.Tire
import com.evolute.evodeck.core.tires.TireState
import com.evolute.evodeck.core.tires.Wheel
import com.evolute.evodeck.core.brakelight.BrakeLightRuntime
import com.evolute.evodeck.core.brakelight.BrakeLightSettings
import com.evolute.evodeck.core.brakelight.BrakeLightSettingsStore
import com.evolute.evodeck.core.brakelight.MarketPolicy
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccentSoft
import com.evolute.evodeck.ui.theme.EvoBgGradient
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoOnAccent
import com.evolute.evodeck.ui.theme.EvoTheme
import com.evolute.evodeck.ui.theme.EvoWarn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Диагностика сигналов ДВС: живые значения всех кандидатов оборотов и ОЖ,
 * ручной выбор «это обороты» / «это ОЖ», набор запаса хода A/B/C, топливо, SOC.
 * Только чтение: экран ничего не пишет в машину, выбор хранится в [SignalMapStore].
 */
class SignalLabActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EvoTheme {
                SignalLabScreen(onBack = { finish() })
            }
        }
    }
}

@Composable
private fun SignalLabScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val store = remember { SignalMapStore(ctx) }
    var saved by remember { mutableStateOf(store.get()) }
    var rpmId by remember { mutableStateOf(saved.rpmId) }
    var coolantId by remember { mutableStateOf(saved.coolantId) }
    var rangeSet by remember { mutableStateOf(saved.rangeSet) }
    val doorStore = remember { DoorMapStore(ctx) }
    var savedDoors by remember { mutableStateOf(doorStore.get()) }
    var doorMap by remember { mutableStateOf(savedDoors) }
    val vehicle by VehicleGateway.state.collectAsState()

    // Поток данных: свой держатель, чужих (главный экран, голос) уход экрана не касается.
    DisposableEffect(Unit) {
        VehicleGateway.start(ctx, owner = "signal-lab")
        onDispose { VehicleGateway.stop("signal-lab") }
    }

    // Мин/макс за время открытого экрана: счётчик растёт и не падает, обороты падают в 0.
    val minMax = remember { mutableStateMapOf<String, Pair<Double, Double>>() }
    var probeIds by remember { mutableStateOf(store.probeIds()) }
    LaunchedEffect(vehicle.ts) {
        (EngineSignals.ALL_IDS + RangeSignals.ALL_IDS + DoorSignals.ALL_IDS +
            VehicleGateway.ENGINE_RPM_ID + probeIds).forEach { id ->
            val v = vehicle.raw[id] ?: return@forEach
            val old = minMax[id]
            minMax[id] = if (old == null) v to v else minOf(old.first, v) to maxOf(old.second, v)
        }
    }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val ageSec = if (vehicle.ts > 0L) ((now - vehicle.ts) / 1000L).coerceAtLeast(0L) else -1L

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EvoBgGradient)
            .padding(start = 28.dp, top = 22.dp, end = 28.dp, bottom = 20.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("Диагностика сигналов", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                Text(
                    when {
                        ageSec < 0 -> "Нет данных от EvoCar"
                        ageSec <= 3 -> "Данные обновлены ${ageSec} с назад"
                        else -> "Данные устарели: ${ageSec} с"
                    },
                    fontSize = 12.sp,
                    color = if (ageSec in 0..3) EvoMuted else EvoWarn
                )
            }
            Spacer(Modifier.weight(1f))
            LabButton("Обучение действиям") { ctx.startActivity(Intent(ctx, ActionLearnActivity::class.java)) }
            Spacer(Modifier.width(10.dp))
            LabButton("Назад", onClick = onBack)
            Spacer(Modifier.width(10.dp))
            LabButton("Сохранить и применить", primary = true) {
                val map = EngineSignals.sanitize(rpmId, coolantId, rangeSet.name)
                store.set(map)
                doorStore.set(doorMap)
                VehicleGateway.restart(ctx)
                saved = store.get()
                savedDoors = doorStore.get()
                doorMap = savedDoors
                Toast.makeText(ctx, "Выбор сохранён", Toast.LENGTH_SHORT).show()
            }
        }
        Spacer(Modifier.height(14.dp))

        Column(
            modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Notice(
                "Не подтверждено на машине. Значения показаны как есть, без подстановок. " +
                    "«Обороты» могут оказаться счётчиками (в логах не падают после остановки), " +
                    "«ОЖ» синхронно прыгают 25/32/25 ↔ 15. Порядок проверки — docs/ENGINE-SIGNALS.md."
            )
            Text(
                "Сейчас: обороты ${saved.rpmId}, ОЖ ${saved.coolantId} · " +
                    "ДВС «работает» при > ${EngineSignals.ENGINE_ON_RPM.toInt()} об/мин (порог не проверен)",
                fontSize = 13.sp, color = EvoMuted
            )

            PedalBlock(vehicle, fresh = ageSec in 0..3)

            NaviMapBlock()

            CompatBlock()

            TireBlock(TireState.of(if (ageSec in 0..3) vehicle.raw else emptyMap()))

            ChargeBlock(ChargeState.of(if (ageSec in 0..3) vehicle.raw else emptyMap()))

            RpmCaptureBlock(
                raw = vehicle.raw,
                ts = vehicle.ts,
                minMax = minMax,
                probeIds = probeIds,
                onProbeIds = { ids ->
                    store.setProbeIds(ids)
                    probeIds = store.probeIds()
                    VehicleGateway.applyProbeIds(ctx)
                }
            )

            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                CandidateCard(
                    title = "Счётчики колёс",
                    unit = "имп.",
                    candidates = EngineSignals.RPM_CANDIDATES,
                    selected = rpmId,
                    saved = saved.rpmId,
                    raw = vehicle.raw,
                    minMax = minMax,
                    onSelect = { rpmId = it },
                    modifier = Modifier.weight(1f)
                )
                CandidateCard(
                    title = "Это температура ОЖ",
                    unit = "°C",
                    candidates = EngineSignals.COOLANT_CANDIDATES,
                    selected = coolantId,
                    saved = saved.coolantId,
                    raw = vehicle.raw,
                    minMax = minMax,
                    onSelect = { coolantId = it },
                    modifier = Modifier.weight(1f)
                )
            }

            RangeBlock(
                selected = rangeSet,
                saved = saved.rangeSet,
                raw = vehicle.raw,
                minMax = minMax,
                onSelect = { rangeSet = it }
            )

            DoorBlock(
                map = doorMap,
                saved = savedDoors,
                raw = vehicle.raw,
                fresh = ageSec in 0..3,
                speedKmh = vehicle.speedKmh,
                minMax = minMax,
                onSelect = { part, id -> doorMap = doorMap.with(part, id) }
            )

            SocBlock(vehicle.raw[EngineSignals.SOC_OR_12V_ID], minMax[EngineSignals.SOC_OR_12V_ID])

            AdasBlock(if (ageSec in 0..3) vehicle.raw else emptyMap())

            AutoStopBlock()
        }
    }
}

/** Проверка прошивки: какие функции машина не поддерживает и почему (docs/FIRMWARE-COMPAT.md). */
@Composable
private fun CompatBlock() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val profile by CompatRuntime.profile.collectAsState()
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { CompatRuntime.start(ctx) }
    val p = profile
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Проверка прошивки", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        Text(
            p?.let { "${it.firmware.fingerprint} · профиль ${it.firmware.key}" } ?: "читаю версии…",
            fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
        )
        val status = when {
            busy -> "Читаю список свойств машины, до 30 секунд…"
            p == null -> ""
            p.error.isNotEmpty() -> "Последняя проверка не удалась: ${p.error}"
            p.probedAt == 0L -> "Список свойств машины ещё не прочитан"
            p.problems.isEmpty() -> "Свойств ${p.propCount}. Все проверяемые функции получают свои сигналы"
            else -> "Свойств ${p.propCount}. Чего EvoDeck не может на этой прошивке (машина исправна, отличаются номера и набор сигналов):"
        }
        Text(status, fontSize = 13.sp, color = if (p?.error.isNullOrEmpty()) EvoMuted else EvoWarn)
        if (p != null) WriteGate.refusal()?.let { Text("Команды машине закрыты: $it", fontSize = 13.sp, color = EvoWarn) }
        // Команда, подобранная обучением, уже работает: строка о ней только путала бы.
        val learned by produceState(emptySet<String>(), p) {
            value = withContext(Dispatchers.IO) {
                p?.explained.orEmpty().flatMap { it.need.learn }
                    .filterTo(HashSet()) { a -> runCatching { LearnedCommands.usable(ctx, a) }.getOrDefault(false) }
            }
        }
        p?.explained?.forEach {
            val works = it.need.learn.isNotEmpty() && learned.containsAll(it.need.learn)
            Text(
                if (works) "• ${it.need.title.replaceFirstChar { c -> c.uppercase() }} — работает: команда подобрана обучением" else "• ${it.text}",
                fontSize = 14.sp, color = if (works) EvoOk else EvoWarn
            )
            if (!works) Text(it.tech, fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace)
        }
        LabButton("Проверить сейчас", primary = true) {
            if (busy) return@LabButton
            busy = true
            scope.launch {
                val r = CompatRuntime.probe(ctx)
                busy = false
                Toast.makeText(
                    ctx,
                    r.fold({ "Проверено свойств: ${it.propCount}" }, { "Не проверено: ${it.message}" }),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}

/** Шины, вид сверху: перёд в верхнем ряду. Только показ того, что прислала машина (docs/VEHICLE-SIGNALS.md). */
@Composable
private fun TireBlock(tires: TireState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Шины", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        listOf(Wheel.LF to Wheel.RF, Wheel.LR to Wheel.RR).forEach { (left, right) ->
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                TireCell(left.title, tires[left], Modifier.weight(1f))
                TireCell(right.title, tires[right], Modifier.weight(1f))
            }
        }
        Text(
            "Бары — как в штатных «Настройках», манометром не сверено. Порогов здесь нет: о давлении и перегреве " +
                "предупреждает сама машина.",
            fontSize = 12.sp, color = EvoMuted
        )
    }
}

@Composable
private fun TireCell(title: String, tire: Tire, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, fontSize = 12.sp, color = EvoMuted)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tire.pressureText, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
            Spacer(Modifier.width(14.dp))
            Text(tire.tempText, fontSize = 16.sp, color = EvoFg)
        }
        Text(tire.statusText, fontSize = 12.sp, color = EvoMuted)
    }
}

/**
 * Запас хода: три набора «итого = EV + топливо» с живыми значениями, мин/макс за сеанс,
 * проверкой суммы и выбором набора для приборки. Плюс уровень топлива. См. docs/RANGE-SIGNALS.md.
 */
@Composable
private fun RangeBlock(
    selected: RangeSignals.SetId,
    saved: RangeSignals.SetId,
    raw: Map<String, Double>,
    minMax: Map<String, Pair<Double, Double>>,
    onSelect: (RangeSignals.SetId) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Запас хода", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        Notice(
            "Не подтверждено: какой набор показывает штатная приборка, неизвестно. По логам B " +
                "совпал с «912 км на топливе». Сверьте с фото приборки (протокол S0–S6, " +
                "docs/RANGE-SIGNALS.md). Выбор влияет на карточку «Запас хода»."
        )
        RangeSignals.SETS.forEach { s ->
            val active = s.id == selected
            val r = RangeSignals.read(raw, s.id)
            val diff = RangeSignals.mismatch(r)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (active) EvoAccentSoft else EvoCard2)
                    .border(1.dp, if (active) EvoAccent else EvoLine, RoundedCornerShape(12.dp))
                    .clickable { onSelect(s.id) }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = active,
                    onClick = { onSelect(s.id) },
                    colors = RadioButtonDefaults.colors(selectedColor = EvoAccent, unselectedColor = EvoMuted)
                )
                Column(Modifier.weight(1.3f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Набор ${s.id.name}", fontSize = 14.sp, color = EvoFg, fontWeight = FontWeight.Medium)
                        if (s.id == RangeSignals.DEFAULT) {
                            Spacer(Modifier.width(8.dp))
                            Text("по умолчанию", fontSize = 11.sp, color = EvoMuted)
                        }
                        if (s.id == saved) {
                            Spacer(Modifier.width(8.dp))
                            Text("сохранён", fontSize = 11.sp, color = EvoOk)
                        }
                    }
                    Text(s.note, fontSize = 11.sp, color = EvoMuted)
                    Text(
                        when (diff) {
                            null -> "сумма: не посчитать"
                            0 -> "итог = EV + топливо ✓"
                            else -> "итог − (EV + топливо) = $diff (кратко допустимо: части приходят разными кадрами)"
                        },
                        fontSize = 11.sp,
                        color = if (diff == null || diff == 0) EvoMuted else EvoWarn
                    )
                }
                RangeCell("Итого", s.totalId, r.total, minMax, Modifier.weight(1f))
                RangeCell("EV", s.evId, r.ev, minMax, Modifier.weight(1f))
                RangeCell("Топливо", s.fuelId, r.fuel, minMax, Modifier.weight(1f))
            }
        }
        val fuel = RangeSignals.fuelPct(raw[RangeSignals.FUEL_ID])
        val fmm = minMax[RangeSignals.FUEL_ID]
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Топливо", fontSize = 14.sp, color = EvoFg, fontWeight = FontWeight.Medium)
                Text(
                    "${RangeSignals.FUEL_ID} · FUEL_REMAINING, видели одно значение (87); сверить с приборкой" +
                        (fmm?.let { " · за сеанс: ${fmt(it.first)} … ${fmt(it.second)}" } ?: ""),
                    fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
                )
            }
            Text(
                fuel?.let { "${fmt(it)} %" } ?: "—",
                fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                color = if (fuel == null) EvoMuted else EvoFg
            )
        }
    }
}

/**
 * Двери и багажник: живой вид как на приборке, по каждой части — выбор ID среди
 * кандидатов (или «нет») с текущим значением и мин/макс за сеанс, сводные предупреждения
 * для сверки. Протокол: открыть по одной двери и смотреть, у какого ID «за сеанс» стало 0…1
 * (docs/DOOR-SIGNALS.md). Ничего не пишет в машину.
 */
@Composable
private fun DoorBlock(
    map: DoorSignals.DoorMap,
    saved: DoorSignals.DoorMap,
    raw: Map<String, Double>,
    fresh: Boolean,
    speedKmh: Int?,
    minMax: Map<String, Pair<Double, Double>>,
    onSelect: (DoorSignals.Part, String) -> Unit
) {
    val state = DoorSignals.read(raw, map)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Двери и багажник", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                Text(
                    if (DoorSignals.VERIFIED) "подтверждено по одной двери" else "кандидаты: имена из VendorProperty, не проверены по одной двери",
                    fontSize = 11.sp, color = EvoMuted
                )
            }
            Box(
                Modifier
                    .width(242.dp)
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(EvoCard2)
                    .border(1.dp, EvoLine, RoundedCornerShape(14.dp))
            ) {
                DoorStatusIcon(
                    if (fresh && state.hasData) state else null,
                    moving = DoorStatus.moving(speedKmh)
                )
            }
        }
        Notice(
            "Значения: 0 — закрыто, 1 — открыто, остальное — «неизвестно». Замок: 2 — заперто, " +
                "1 — не заперто (кандидат). Проверка: открыть одну дверь на 10 с, закрыть — у нужного ID " +
                "«за сеанс» станет 0…1, у остальных нет. Если лево/право перепутаны — выберите ID ниже."
        )
        DoorSignals.Part.values().forEach { part ->
            DoorPartRow(part, map.get(part), saved.get(part), raw, minMax) { onSelect(part, it) }
        }
        Text("Сводные предупреждения приборки (для сверки)", fontSize = 12.sp, color = EvoMuted)
        DoorSignals.WARN_CANDIDATES.forEach { c ->
            val mm = minMax[c.id]
            Text(
                "${c.id} ${c.name} = ${raw[c.id]?.let { fmt(it) } ?: "—"}" +
                    (mm?.let { " · за сеанс ${fmt(it.first)} … ${fmt(it.second)}" } ?: "") + " · ${c.note}",
                fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
            )
        }
        Text(
            DoorControl.STATUS + ". Кнопок и жестов нет; в CarProperty ничего не пишется.",
            fontSize = 12.sp, color = EvoWarn
        )
    }
}

/** Строка части: название, текущее решение и выбор ID (чипы) с живым значением. */
@Composable
private fun DoorPartRow(
    part: DoorSignals.Part,
    selected: String,
    saved: String,
    raw: Map<String, Double>,
    minMax: Map<String, Pair<Double, Double>>,
    onSelect: (String) -> Unit
) {
    val value = if (selected == DoorSignals.OFF) null else raw[selected]
    val decoded = if (part == DoorSignals.Part.LOCK) {
        when (DoorSignals.locked(value)) { true -> "заперто"; false -> "не заперто"; null -> "неизвестно" }
    } else {
        when (DoorSignals.open(value)) { true -> "открыто"; false -> "закрыто"; null -> "неизвестно" }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(EvoCard2)
            .border(1.dp, EvoLine, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(part.title, fontSize = 14.sp, color = EvoFg, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text(
                decoded,
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                color = when (decoded) { "открыто" -> EvoWarn; "неизвестно" -> EvoMuted; else -> EvoFg }
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (DoorSignals.candidates(part).map { it.id } + DoorSignals.OFF).forEach { id ->
                val active = id == selected
                val mm = minMax[id]
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (active) EvoAccentSoft else EvoCard)
                        .border(1.dp, if (active) EvoAccent else EvoLine, RoundedCornerShape(10.dp))
                        .clickable { onSelect(id) }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    if (id == DoorSignals.OFF) {
                        Text("нет", fontSize = 12.sp, color = EvoFg)
                        Text("не читать", fontSize = 10.sp, color = EvoMuted)
                    } else {
                        Text(
                            "${id.takeLast(3)} = ${raw[id]?.let { fmt(it) } ?: "—"}",
                            fontSize = 12.sp, color = EvoFg, fontFamily = FontFamily.Monospace
                        )
                        Text(
                            (mm?.let { "${fmt(it.first)}…${fmt(it.second)}" } ?: "—") +
                                if (id == saved) " · сохр." else "",
                            fontSize = 10.sp, color = if (id == saved) EvoOk else EvoMuted
                        )
                    }
                }
            }
        }
        DoorSignals.byId(selected)?.let {
            Text("${it.id} ${it.name} · ${it.note}", fontSize = 10.sp, color = EvoMuted, fontFamily = FontFamily.Monospace)
        }
    }
}

/**
 * «Ловля оборотов» (docs/ENGINE-SIGNALS.md): что реально несёт обороты на этой машине.
 * 1) живой `engineRpm` 0x2140016c и признак «показывал работу ДВС»;
 * 2) лог изменений потока в files/rpm-capture.log + метки «завёлся/заглох»;
 * 3) снимки всех свойств `EvoCar dump` до/после пуска и их сравнение;
 * 4) ручные ID в watch-списке. Только чтение: в машину ничего не пишется.
 */
@Composable
private fun RpmCaptureBlock(
    raw: Map<String, Double>,
    ts: Long,
    minMax: Map<String, Pair<Double, Double>>,
    probeIds: List<String>,
    onProbeIds: (List<String>) -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cap by VehicleGateway.rpmCapture.collectAsState()
    var input by remember { mutableStateOf(probeIds.joinToString(" ")) }
    var busy by remember { mutableStateOf<String?>(null) }
    var diff by remember { mutableStateOf(VehicleGateway.dumpDiff()) }
    // Локальный рейтинг «похоже на обороты» по watch-потоку за время открытого экрана.
    val tracker = remember { RpmCapture.Tracker(System.currentTimeMillis(), emptySet()) }
    var ranking by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(ts) {
        if (ts <= 0L) return@LaunchedEffect
        tracker.feed(System.currentTimeMillis(), raw)
        ranking = tracker.summary(6)
    }
    val proven = remember(ts) { SignalMapStore(ctx).engineRpmProven() }
    val rpm = raw[VehicleGateway.ENGINE_RPM_ID]
    val rpmMm = minMax[VehicleGateway.ENGINE_RPM_ID]

    fun dump(phase: VehicleGateway.DumpPhase) {
        if (busy != null) return
        busy = "снимок «${phase.label}»…"
        scope.launch {
            val r = VehicleGateway.captureDump(ctx, phase)
            busy = null
            diff = VehicleGateway.dumpDiff()
            Toast.makeText(
                ctx,
                r.fold({ "Снимок «${phase.label}»: $it значений" }, { "Снимок не снят: ${it.message}" }),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Ловля оборотов", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "engineRpm ${VehicleGateway.ENGINE_RPM_ID} (карточка RPM на приборке)",
                    fontSize = 12.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
                )
                Text(
                    (if (proven) "цикл «0 → работа → 0» пройден — «выкл» достоверен"
                    else "цикл «0 → работа → 0» ещё не пройден — приборка пишет «0?», а не «выкл»") +
                        (rpmMm?.let { " · за сеанс ${fmt(it.first)} … ${fmt(it.second)}" } ?: ""),
                    fontSize = 11.sp, color = if (proven) EvoMuted else EvoWarn
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    rpm?.let { fmt(it) } ?: "—",
                    fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                    color = if (rpm == null) EvoMuted else EvoFg
                )
                Text("на приборке: ${EngineRpmCard.text(rpm, proven)}", fontSize = 11.sp, color = EvoMuted)
            }
        }
        Notice(
            "Порядок: «Начать ловлю» → «Снимок: ДВС выкл» → заведите ДВС (режим HEV/зарядка, P) → " +
                "«Метка: завёлся» → подождите 30 с → «Снимок: ДВС работает» → погазуйте/подождите → " +
                "«Метка: заглох» → «Остановить». Всё пишется в files/${RpmCapture.LOG_NAME} " +
                "(лимит ${RpmCapture.MAX_BYTES / 1000} КБ, ${RpmCapture.MAX_SESSION_MS / 60_000} мин). В машину ничего не пишется."
        )
        val busyText = busy
        Text(
            when {
                busyText != null -> busyText
                cap.active -> "ловля идёт: кадров ${cap.frames}, строк ${cap.lines}, ${cap.bytes / 1024} КБ"
                cap.note.isNotBlank() -> cap.note
                else -> "ловля выключена"
            } + (if (cap.dumpBefore > 0 || cap.dumpAfter > 0) " · снимки: выкл ${cap.dumpBefore}, работает ${cap.dumpAfter}" else ""),
            fontSize = 12.sp, color = if (cap.active) EvoOk else EvoMuted
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (cap.active) {
                LabButton("Остановить", primary = true) { VehicleGateway.stopRpmCapture() }
                LabButton("Метка: завёлся") { VehicleGateway.markRpmCapture("ДВС завёлся (пользователь)") }
                LabButton("Метка: заглох") { VehicleGateway.markRpmCapture("ДВС заглох (пользователь)") }
            } else {
                LabButton("Начать ловлю", primary = true) { VehicleGateway.startRpmCapture(ctx) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LabButton("Снимок: ДВС выкл") { dump(VehicleGateway.DumpPhase.BEFORE) }
            LabButton("Снимок: ДВС работает") { dump(VehicleGateway.DumpPhase.AFTER) }
            if (proven) LabButton("Сбросить признак") { VehicleGateway.resetEngineRpmProven(ctx) }
        }
        if (diff.isNotEmpty()) {
            Text("Изменилось между снимками (похожие на обороты сверху)", fontSize = 12.sp, color = EvoMuted)
            Text(
                diff.joinToString("\n") { RpmCapture.formatDiff(it) },
                fontSize = 11.sp, color = EvoFg, fontFamily = FontFamily.Monospace
            )
        }
        if (ranking.isNotEmpty()) {
            Text("Меняется в потоке сейчас (рейтинг, не доказательство)", fontSize = 12.sp, color = EvoMuted)
            Text(ranking.joinToString("\n"), fontSize = 10.sp, color = EvoMuted, fontFamily = FontFamily.Monospace)
        }
        Text("Проверить свой ID (до ${RpmCapture.MAX_PROBE_IDS}, через пробел)", fontSize = 12.sp, color = EvoMuted)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = input,
                onValueChange = { v -> input = v.filter { it.isLetterOrDigit() || it == ' ' || it == ',' }.take(200) },
                label = { Text("например 0x2140016c 0x21400170") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(10.dp))
            LabButton("Применить ID") {
                val ids = RpmCapture.parseIdList(input)
                onProbeIds(ids)
                input = ids.joinToString(" ")
                Toast.makeText(
                    ctx,
                    if (ids.isEmpty()) "Ручные ID убраны" else "ID в потоке: ${ids.size}, переподключение…",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        probeIds.forEach { id ->
            val v = raw[id]
            val mm = minMax[id]
            Text(
                "$id = ${v?.let { fmt(it) } ?: "— (нет/ERR)"}" +
                    (mm?.let { " · за сеанс ${fmt(it.first)} … ${fmt(it.second)}" } ?: ""),
                fontSize = 12.sp, color = if (v == null) EvoMuted else EvoFg, fontFamily = FontFamily.Monospace
            )
        }
    }
}

/** Ячейка набора: живое значение (0 — валидно), ID и мин/макс за сеанс. */
@Composable
private fun RangeCell(
    title: String,
    id: String,
    km: Int?,
    minMax: Map<String, Pair<Double, Double>>,
    modifier: Modifier = Modifier
) {
    Column(modifier.padding(start = 8.dp)) {
        Text(title, fontSize = 11.sp, color = EvoMuted)
        Text(
            km?.let { "$it км" } ?: "—",
            fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
            color = if (km == null) EvoMuted else EvoFg
        )
        Text(id, fontSize = 10.sp, color = EvoMuted, fontFamily = FontFamily.Monospace)
        minMax[id]?.let {
            Text("${fmt(it.first)} … ${fmt(it.second)}", fontSize = 10.sp, color = EvoMuted)
        }
    }
}

@Composable
private fun CandidateCard(
    title: String,
    unit: String,
    candidates: List<EngineSignals.Candidate>,
    selected: String,
    saved: String,
    raw: Map<String, Double>,
    minMax: Map<String, Pair<Double, Double>>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        candidates.forEach { c ->
            val active = c.id == selected
            val value = raw[c.id]
            val mm = minMax[c.id]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (active) EvoAccentSoft else EvoCard2)
                    .border(1.dp, if (active) EvoAccent else EvoLine, RoundedCornerShape(12.dp))
                    .clickable { onSelect(c.id) }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = active,
                    onClick = { onSelect(c.id) },
                    colors = RadioButtonDefaults.colors(selectedColor = EvoAccent, unselectedColor = EvoMuted)
                )
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(c.label, fontSize = 14.sp, color = EvoFg, fontWeight = FontWeight.Medium)
                        if (c.id == saved) {
                            Spacer(Modifier.width(8.dp))
                            Text("сохранён", fontSize = 11.sp, color = EvoOk)
                        }
                    }
                    Text(
                        "${c.id} · ${c.note}",
                        fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
                    )
                    if (mm != null) {
                        Text(
                            "за сеанс: ${fmt(mm.first)} … ${fmt(mm.second)}",
                            fontSize = 11.sp, color = EvoMuted
                        )
                    }
                }
                Text(
                    if (value == null) "—" else "${fmt(value)} $unit",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (value == null) EvoMuted else EvoFg
                )
            }
        }
    }
}

@Composable
private fun SocBlock(value: Double?, mm: Pair<Double, Double>?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("SOC ВВБ", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                Text(
                    "${EngineSignals.SOC_OR_12V_ID} · сейчас читается как «Заряд» (soc)",
                    fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
                )
            }
            Text(
                value?.let { fmt(it) } ?: "—",
                fontSize = 26.sp, fontWeight = FontWeight.SemiBold,
                color = if (value == null) EvoMuted else EvoFg
            )
        }
        if (mm != null) {
            Text("за сеанс: ${fmt(mm.first)} … ${fmt(mm.second)}", fontSize = 12.sp, color = EvoMuted)
        }
        Text(
            "По дампам это SOC, а не 12 В: падает 15.0 → 13.2 → 12.1 вместе с EV-запасом " +
                "(docs/RANGE-SIGNALS.md, 2.4). Сверьте с % заряда на приборке.",
            fontSize = 12.sp, color = EvoMuted
        )
    }
}

/** Штатные помощники водителя: что стоит в машине и что они сообщают сейчас. Только чтение. */
@Composable
private fun AdasBlock(raw: Map<String, Double>) {
    val sensors = remember { AdasMonitor.sensors() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text("Помощники водителя", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        Text(
            "Только показ: предупреждает по-прежнему сама машина, EvoDeck их не включает и не глушит. " +
                "Новые предупреждения пишутся в журнал строкой «ADAS».",
            fontSize = 12.sp, color = EvoMuted
        )
        (sensors + AdasMonitor.rows(raw)).forEach { (title, value) ->
            Row {
                Text(title, fontSize = 13.sp, color = EvoMuted, modifier = Modifier.weight(1f))
                Text(value, fontSize = 13.sp, color = EvoFg)
            }
        }
    }
}

/**
 * Стопы при рекуперации (docs/BRAKE-LIGHTS.md): статус, мастер-выключатель, dry-run, политика.
 * Реального актуатора в сборке нет: ни один переключатель здесь лампы не включает.
 */
@Composable
private fun AutoStopBlock() {
    val ctx = LocalContext.current
    val store = remember { BrakeLightSettingsStore(ctx) }
    var settings by remember { mutableStateOf(store.get()) }
    val status by BrakeLightRuntime.status.collectAsState()
    val snap by BrakeLightRuntime.snapshot.collectAsState()
    val decisions by produceState(emptyList<String>()) {
        while (true) {
            value = BrakeLightRuntime.recentDecisions(8)
            delay(1_000)
        }
    }

    fun save(s: BrakeLightSettings) {
        store.set(s)
        settings = s
        BrakeLightRuntime.apply(s)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Стопы при рекуперации", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        Text(
            status.line,
            fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
            color = when (status.kind) {
                AutoStopKind.FAULT, AutoStopKind.TRIPPED -> EvoWarn
                AutoStopKind.LIT_CONFIRMED -> EvoOk
                else -> EvoMuted
            }
        )
        val s = snap
        if (s != null && status.kind != AutoStopKind.OFF) {
            Text(
                "состояние ${s.state.name} · ${s.reason}\n" +
                    "v ${s.speedKmh?.let { fmt(it) } ?: "—"} км/ч · замедление " +
                    "${s.decel?.let { "%.2f".format(it) } ?: "—"} м/с² · педаль " +
                    "${s.brake?.let { if (it) "нажата" else "нет" } ?: "—"} · возраст данных " +
                    "${s.dataAgeMs?.let { "$it мс" } ?: "—"} · актуатор ${s.actuatorId}",
                fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
            )
        }
        Notice(
            (s?.unavailable?.let { "Почему недоступно: $it. " } ?: "") +
                "Лампы не включаются ни в одном режиме, команды в машину не уходят. Дополнительный сигнал сзади — " +
                "«Стоп-сигнал из ПТФ». Dry-run только пишет журнал решений: порог 1.3 м/с², гистерезис 0.3, " +
                "удержание 3 с, выкл. ниже 10 км/ч и при педали. Данные приходят раз в 200 мс, " +
                "а нужно 10–20 раз в секунду, поэтому часть замедлений он пропустит."
        )
        LabSwitch(
            title = "Мастер-выключатель",
            hint = if (settings.master) "контроллер работает (лампы не включаются)" else "выкл. — по умолчанию",
            checked = settings.master,
            onChange = { save(settings.copy(master = it)) }
        )
        LabSwitch(
            title = "Dry-run (только журнал)",
            hint = if (settings.dryRun) "логика проверяется, лампы не включаются"
            else "команды для ламп нет — статус «недоступно»",
            checked = settings.dryRun,
            onChange = { save(settings.copy(dryRun = it)) }
        )
        Text("Политика удержания", fontSize = 14.sp, color = EvoFg, fontWeight = FontWeight.Medium)
        listOf(
            MarketPolicy.R13H_STRICT to "R13H_STRICT — держит до 3 с, но гаснет при замедлении < 0.7 м/с² (по умолчанию)",
            MarketPolicy.R13H_ANTI_FLICKER to "R13H_ANTI_FLICKER — полные 3 с; только после проверки правил рынка"
        ).forEach { (p, text) ->
            val active = settings.policy == p
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (active) EvoAccentSoft else EvoCard2)
                    .border(1.dp, if (active) EvoAccent else EvoLine, RoundedCornerShape(12.dp))
                    .clickable { if (!active) save(settings.copy(policy = p)) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = active,
                    onClick = { if (!active) save(settings.copy(policy = p)) },
                    colors = RadioButtonDefaults.colors(selectedColor = EvoAccent, unselectedColor = EvoMuted)
                )
                Text(text, fontSize = 12.sp, color = if (active) EvoFg else EvoMuted)
            }
        }
        if (status.kind == AutoStopKind.FAULT || status.kind == AutoStopKind.TRIPPED) {
            LabButton("Сбросить сбой") { BrakeLightRuntime.resetFault() }
        }
        if (decisions.isNotEmpty()) {
            Text("Журнал решений", fontSize = 12.sp, color = EvoMuted)
            Text(
                decisions.joinToString("\n"),
                fontSize = 10.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun LabSwitch(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(EvoCard2)
            .border(1.dp, EvoLine, RoundedCornerShape(12.dp))
            .clickable { onChange(!checked) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, color = EvoFg)
            Text(hint, fontSize = 11.sp, color = EvoMuted)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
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
}

@Composable
private fun Notice(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(EvoWarn.copy(alpha = 0.10f))
            .border(1.dp, EvoWarn.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(text, fontSize = 13.sp, color = EvoWarn)
    }
}

@Composable
internal fun LabButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(46.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (primary) EvoAccent else EvoCard)
            .border(1.dp, if (primary) Color.Transparent else EvoLine, RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            color = if (primary) EvoOnAccent else EvoFg
        )
    }
}

/** Целые — без дробной части, остальные — два знака. */
private fun fmt(v: Double): String =
    if (v == Math.rint(v) && kotlin.math.abs(v) < 1e9) v.toLong().toString() else "%.2f".format(v)
