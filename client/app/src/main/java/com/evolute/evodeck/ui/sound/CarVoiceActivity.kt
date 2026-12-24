package com.evolute.evodeck.ui.sound

import android.os.Bundle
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.CarVoiceBridge
import com.evolute.evodeck.core.CarVoicePlan
import com.evolute.evodeck.ui.theme.EvoAccent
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

/**
 * «Что глушить»: список для тумблера «Заглушить голосовые подсказки» ([CarVoiceBridge], docs/MUTE-VOICE.md).
 * Самого тумблера здесь нет, только его состояние: выключатель один, на карточке. Выбор сохраняется сразу.
 */
class CarVoiceActivity : ComponentActivity() {
    /** Состояние тумблера могли сменить, пока экран был закрыт. */
    private val master = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EvoTheme {
                CarVoiceScreen(master.value, onBack = { finish() })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        master.value = CarVoiceBridge.isEnabled(this)
    }
}

@Composable
private fun CarVoiceScreen(master: Boolean, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var chosen by remember { mutableStateOf(CarVoiceBridge.selected(ctx)) }
    var missing by remember { mutableStateOf(CarVoiceBridge.missing(ctx)) }
    var status by remember { mutableStateOf("") }

    fun choose(items: Set<String>) {
        chosen = items
        status = if (master) "Применяю…" else "Сохраняю…"
        CarVoiceBridge.select(ctx, items) { note ->
            missing = CarVoiceBridge.missing(ctx)
            status = note
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EvoBgGradient)
            .padding(start = 28.dp, top = 22.dp, end = 28.dp, bottom = 20.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Что глушить", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                Text(
                    if (master) "Тумблер включён: отмеченное молчит, остальное звучит"
                    else "Тумблер «Заглушить голосовые подсказки» выключен: звучит всё",
                    fontSize = 14.sp, color = if (master) EvoOk else EvoMuted
                )
            }
            Spacer(Modifier.width(12.dp))
            VoiceButton("Назад", onBack)
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            VoiceButton("Только комфорт") { choose(CarVoicePlan.COMFORT) }
            VoiceButton("Снять все") { choose(emptySet()) }
            Text(status, modifier = Modifier.weight(1f), fontSize = 14.sp, color = EvoMuted, maxLines = 2)
        }
        val risky = CarVoicePlan.ITEMS.count { it.safety && it.id in chosen }
        Spacer(Modifier.height(10.dp))
        Text(
            if (risky == 0) "Пункты «безопасность» можно отметить вручную: они предупреждают об опасности и включены в глушение только по вашему выбору."
            else "Отмечено предупреждений безопасности: $risky. " +
                (if (master) "Голосом машина о них не скажет" else "С включённым тумблером голосом машина о них не скажет") +
                ", следите за приборкой.",
            fontSize = 15.sp, color = if (risky == 0) EvoMuted else EvoWarn
        )
        Spacer(Modifier.height(10.dp))
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            CarVoicePlan.ITEMS.groupBy { it.group }.forEach { (group, items) ->
                VoiceGroup(group, items, chosen, missing, ::choose)
            }
            Text(
                "Парктроник, поворотники и другие сигналы приборки — не голос: они остаются. " +
                    "Ассистент — отдельный тумблер «Заглушить голос ассистента».",
                fontSize = 14.sp, color = EvoMuted
            )
        }
    }
}

@Composable
private fun VoiceGroup(
    title: String,
    items: List<CarVoicePlan.Item>,
    chosen: Set<String>,
    missing: Set<String>,
    choose: (Set<String>) -> Unit
) {
    val ids = items.map { it.id }.toSet()
    val all = ids.isNotEmpty() && chosen.containsAll(ids)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard)
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, modifier = Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
            if (ids.isNotEmpty()) {
                VoiceButton(if (all) "Снять группу" else "Вся группа") { choose(if (all) chosen - ids else chosen + ids) }
            }
        }
        items.forEach { item ->
            val on = item.id in chosen
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        choose(if (on) chosen - item.id else chosen + item.id)
                    }
                    .padding(vertical = 12.dp)
            ) {
                CheckMark(on)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(item.title, fontSize = 17.sp, color = EvoFg, maxLines = 2)
                    val gone = item.id in missing
                    val note = if (gone) "недоступно в этой прошивке: фраза звучит" else item.note
                    if (note.isNotEmpty()) Text(note, fontSize = 13.sp, color = if (gone) EvoWarn else EvoMuted, maxLines = 2)
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    if (item.safety) "безопасность" else "комфорт",
                    fontSize = 13.sp, color = if (item.safety) EvoWarn else EvoMuted
                )
            }
        }
    }
}

@Composable
private fun CheckMark(on: Boolean) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(30.dp)
            .height(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (on) EvoAccent else Color.Transparent)
            .border(1.dp, if (on) EvoAccent else EvoMuted, RoundedCornerShape(8.dp))
    ) {
        if (on) Text("✓", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = EvoOnAccent)
    }
}

@Composable
private fun VoiceButton(label: String, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(EvoCard2)
            .border(1.dp, EvoLine, RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        Text(label, fontSize = 15.sp, color = EvoFg)
    }
}
