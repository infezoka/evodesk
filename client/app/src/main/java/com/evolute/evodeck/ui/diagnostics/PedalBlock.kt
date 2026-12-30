package com.evolute.evodeck.ui.diagnostics

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.brakelight.BrakeLightRuntime
import com.evolute.evodeck.core.brakelight.PedalCatch
import com.evolute.evodeck.core.brakelight.PedalCatchRuntime
import com.evolute.evodeck.core.brakelight.PedalCatchRuntime.Stage
import com.evolute.evodeck.core.brakelight.PedalOrigin
import com.evolute.evodeck.core.brakelight.PedalTrail
import com.evolute.evodeck.core.fogbrake.FogBrakeRuntime
import com.evolute.evodeck.core.fogbrake.FogStatusKind
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoWarn
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private fun word(pressed: Boolean?): String = when (pressed) {
    true -> "нажата"
    false -> "свободна"
    null -> "нет данных"
}

/**
 * Педаль и стоп-сигналы: проверка индикации, статус ПТФ-стоп и «Поймать сигнал педали» (docs/BRAKE-CALIBRATION.md).
 * Только чтение: ламп отсюда не включить.
 */
@Composable
internal fun PedalBlock(vehicle: VehicleGateway.State, fresh: Boolean) {
    val ctx = LocalContext.current
    val fog by FogBrakeRuntime.status.collectAsState()
    val auto by BrakeLightRuntime.status.collectAsState()
    val session by PedalCatchRuntime.state.collectAsState()
    val changes by produceState(emptyList<PedalTrail.Change>()) {
        while (true) {
            value = VehicleGateway.pedalChanges()
            delay(300)
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) { runCatching { FogBrakeRuntime.refreshBlock(ctx) } }
            delay(5_000)
        }
    }
    // Ушли с экрана — процесс чтения не держим.
    DisposableEffect(Unit) { onDispose { PedalCatchRuntime.cancel() } }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Педаль и стоп-сигналы", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        Text(
            "Нажмите и отпустите педаль тормоза на P. Так проверяются индикация и штатные стопы: их зажигает сама машина. " +
                "EvoDeck стоп-сигналы не включает, отдельной кнопки для них нет.",
            fontSize = 13.sp, color = EvoMuted
        )
        val pedal = vehicle.brakePedal.takeIf { fresh }
        Text(
            "Педаль: ${word(pedal)}",
            fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
            color = when (pedal) { true -> EvoDanger; false -> EvoOk; null -> EvoWarn }
        )
        val source = vehicle.pedalSource
        Text(
            when {
                !fresh -> "Поток машины не обновляется"
                source == null -> ""
                pedal == null && source.origin != PedalOrigin.NONE -> "Сигнал не приходит. Источник: ${source.text}"
                else -> "Источник: ${source.text}"
            },
            fontSize = 12.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
        )
        Text("Последние переходы", fontSize = 13.sp, color = EvoFg)
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        Text(
            if (changes.isEmpty()) "пока не было" else changes.joinToString("\n") { "${time.format(Date(it.atMs))}  ${word(it.pressed)}" },
            fontSize = 12.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
        )

        StatusRow(fog.line, fog.detail, fog.kind == FogStatusKind.FAULT || fog.kind == FogStatusKind.TRIPPED)
        if (fog.kind == FogStatusKind.TRIPPED) {
            FogBrakeRuntime.recentDecisions().lastOrNull { "fault #" in it }?.let { Text("Последняя ошибка: $it", fontSize = 12.sp, color = EvoWarn) }
        }
        StatusRow(auto.line, auto.detail, false)

        CatchPart(session)
        if (source != null && source.origin != PedalOrigin.STOCK && !session.stage.busy) {
            LabButton("Вернуть штатный сигнал") { PedalCatchRuntime.useStock(ctx) }
        }
    }
}

@Composable
private fun StatusRow(line: String, detail: String, warn: Boolean) {
    Column {
        Text(line, fontSize = 14.sp, color = if (warn) EvoWarn else EvoFg)
        if (detail.isNotBlank()) Text(detail, fontSize = 12.sp, color = EvoMuted)
    }
}

@Composable
private fun CatchPart(s: PedalCatchRuntime.State) {
    val ctx = LocalContext.current
    val n = "${s.press} из ${PedalCatch.PRESSES}"
    val step = when (s.stage) {
        Stage.IDLE -> "Если педаль выше не меняется, поймайте её сигнал: EvoDeck прочитает все сигналы до, во время и после трёх нажатий."
        Stage.BASELINE -> "Не трогайте педаль, читаю машину…"
        Stage.WAIT_PRESS -> "Нажатие $n: нажмите педаль, держите и коснитесь «Педаль нажата»."
        Stage.READ_PRESS -> "Нажатие $n: держите педаль, читаю…"
        Stage.WAIT_RELEASE -> "Нажатие $n: отпустите педаль и коснитесь «Педаль свободна»."
        Stage.READ_RELEASE -> "Нажатие $n: педаль не трогайте, читаю…"
        Stage.DONE -> s.report?.stockNote.orEmpty()
    }
    Text(step, fontSize = 13.sp, color = if (s.stage == Stage.IDLE) EvoMuted else EvoFg)
    s.error?.let { Text(it, fontSize = 13.sp, color = EvoWarn) }
    s.note?.let { Text(it, fontSize = 13.sp, color = EvoAccent) }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        when (s.stage) {
            Stage.IDLE -> LabButton("Поймать сигнал педали", primary = true) { PedalCatchRuntime.start(ctx) }
            Stage.WAIT_PRESS -> LabButton("Педаль нажата", primary = true) { PedalCatchRuntime.pressed() }
            Stage.WAIT_RELEASE -> LabButton("Педаль свободна", primary = true) { PedalCatchRuntime.released(ctx) }
            Stage.DONE -> LabButton("Поймать заново") { PedalCatchRuntime.start(ctx) }
            else -> Unit
        }
        if (s.stage != Stage.IDLE && s.stage != Stage.DONE) LabButton("Прервать") { PedalCatchRuntime.cancel() }
    }
    val r = s.report ?: return
    if (r.candidates.isEmpty()) Text(
        "Подходящих сигналов нет: ни один не менялся вместе с педалью все три раза. Повторите и держите педаль, пока идёт чтение.",
        fontSize = 13.sp, color = EvoWarn
    )
    r.candidates.take(SHOWN).forEach { c -> CandidateRow(c) { PedalCatchRuntime.choose(ctx, c) } }
    if (r.candidates.size > SHOWN) Text("Ещё ${r.candidates.size - SHOWN} — в пакете логов", fontSize = 12.sp, color = EvoMuted)
    if (!r.stock.ok && r.candidates.none { it.selectable }) {
        LabButton("Показывать «нет данных»") { PedalCatchRuntime.rejectStock(ctx) }
    }
}

private const val SHOWN = 8

@Composable
private fun CandidateRow(c: PedalCatch.Candidate, onChoose: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(EvoCard2)
            .border(1.dp, EvoLine, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("${c.key} · ${c.name ?: "без имени"}" + if (c.stock) " · штатный" else "", fontSize = 13.sp, color = EvoFg, fontFamily = FontFamily.Monospace)
            Text(
                "${c.line} · задержка ${c.delayMs?.let { "$it мс" } ?: "не измерена"}",
                fontSize = 12.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
            )
            c.warn?.let { Text(it, fontSize = 12.sp, color = EvoWarn) }
        }
        if (c.selectable) LabButton("Это педаль", onClick = onChoose)
    }
}
