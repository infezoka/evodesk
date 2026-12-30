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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.CarVoiceBridge
import com.evolute.evodeck.core.CarVoicePlan
import com.evolute.evodeck.core.MuteVoiceBridge
import com.evolute.evodeck.core.MuteVoicePlan
import com.evolute.evodeck.ui.home.LineIcon
import com.evolute.evodeck.ui.home.LineIcons
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoBgGradient
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoOnAccent
import com.evolute.evodeck.ui.theme.EvoTheme
import com.evolute.evodeck.ui.theme.EvoWarn

/**
 * «Что глушить»: список для тумблера «Глушить только подсказки машины (ADAS, AVM)» ([CarVoiceBridge], docs/MUTE-VOICE.md).
 * Самого тумблера здесь нет, только его состояние: выключатель один, на карточке. Выбор сохраняется сразу.
 *
 * Вернуть звук — одно касание. Заглушить предупреждение безопасности — только по одному, через [SafetyDialog]: ни группа, ни пресет
 * их не глушат, а [CarVoiceBridge.select] неподтверждённое отбросит.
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
    var waiting by remember { mutableStateOf(CarVoiceBridge.waiting(ctx)) }
    var status by remember { mutableStateOf("") }
    var asking by remember { mutableStateOf<CarVoicePlan.Item?>(null) }

    fun change(save: ((String) -> Unit) -> Unit) {
        status = if (master) "Применяю…" else "Сохраняю…"
        save { note ->
            missing = CarVoiceBridge.missing(ctx)
            status = note
        }
        chosen = CarVoiceBridge.selected(ctx)
        waiting = CarVoiceBridge.waiting(ctx)
    }

    fun choose(items: Set<String>) = change { CarVoiceBridge.select(ctx, items, it) }

    asking?.let { item ->
        SafetyDialog(item, master, onKeep = { asking = null }) {
            asking = null
            change { done -> CarVoiceBridge.muteSafety(ctx, item.id, done) }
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
                    else "Тумблер «Глушить только подсказки машины» выключен: все они звучат",
                    fontSize = 14.sp, color = if (master) EvoOk else EvoMuted
                )
            }
            Spacer(Modifier.width(12.dp))
            VoiceButton("Назад", onBack)
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            VoiceButton("Только комфорт") { choose(CarVoicePlan.COMFORT) }
            VoiceButton("Вернуть все подсказки") { choose(emptySet()) }
            Text(status, modifier = Modifier.weight(1f), fontSize = 14.sp, color = EvoMuted, maxLines = 2)
        }
        val risky = CarVoicePlan.safety(chosen).size
        Spacer(Modifier.height(10.dp))
        Text(
            if (risky == 0) "✓ — фраза молчит. Предупреждения «БЕЗОПАСНОСТЬ» звучат все; заглушить можно только по одному, с подтверждением."
            else "Заглушено предупреждений безопасности: $risky. " +
                (if (master) "Голосом машина о них не скажет" else "С включённым тумблером голосом машина о них не скажет") +
                ". «Только комфорт» вернёт их все.",
            fontSize = 15.sp, color = if (risky == 0) EvoMuted else EvoDanger
        )
        if (waiting.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Раньше были отмечены и предупреждения безопасности (${waiting.size}). Без подтверждения EvoDeck их больше не глушит: они снова звучат.",
                fontSize = 15.sp, color = EvoOk
            )
        }
        Spacer(Modifier.height(10.dp))
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            CarVoicePlan.ITEMS.groupBy { it.group }.forEach { (group, items) ->
                VoiceGroup(group, items, chosen, missing, ::choose) { asking = it }
            }
            Text(
                "Парктроник, поворотники и другие сигналы приборки — не голос: они остаются. " +
                    "Здесь только фразы машины: Навигатор, Алису и ассистента этот список не глушит. " +
                    "Сейчас ${MuteVoicePlan.describe(MuteVoiceBridge.want(ctx))}.",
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
    choose: (Set<String>) -> Unit,
    ask: (CarVoicePlan.Item) -> Unit
) {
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
            CarVoicePlan.groupTap(items.map { it.id }.toSet(), chosen)?.let { (label, next) -> VoiceButton(label) { choose(next) } }
        }
        items.forEach { item ->
            val on = item.id in chosen
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (on) choose(chosen - item.id) else if (item.safety) ask(item) else choose(chosen + item.id)
                    }
                    .padding(vertical = 12.dp)
            ) {
                CheckMark(on)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(item.title, fontSize = 17.sp, color = EvoFg, maxLines = 2)
                    val gone = item.id in missing
                    val risk = on && item.safety
                    val note = if (gone) "недоступно в этой прошивке: фраза звучит" else if (risk) "голосом машина об этом не предупредит" else item.note
                    if (note.isNotEmpty()) Text(note, fontSize = 13.sp, color = if (gone) EvoWarn else if (risk) EvoDanger else EvoMuted, maxLines = 2)
                }
                Spacer(Modifier.width(12.dp))
                if (item.safety) SafetyMark(on) else Text("комфорт", fontSize = 13.sp, color = EvoMuted)
            }
        }
    }
}

@Composable
private fun SafetyMark(muted: Boolean) {
    val color = if (muted) EvoDanger else EvoWarn
    Text(
        "БЕЗОПАСНОСТЬ", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = color,
        modifier = Modifier.border(1.dp, color, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp)
    )
}

/**
 * Предупреждение перед глушением. «Заглушить» не работает, пока не поставлена галочка: двойное касание по строке списка
 * ничего не заглушит. Касание мимо окна — «Оставить звук».
 */
@Composable
private fun SafetyDialog(item: CarVoicePlan.Item, master: Boolean, onKeep: () -> Unit, onMute: () -> Unit) {
    var agreed by remember(item.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onKeep,
        containerColor = EvoCard,
        title = { Text("Заглушить предупреждение безопасности?", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = EvoDanger) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(item.title, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                Text(
                    "Это предупреждение об опасности" + (if (item.note.isEmpty()) "" else " (${item.note})") + ". " +
                        (if (master) "Машина перестанет" else "Когда тумблер включён, машина не будет") + " произносить его, даже если опасность настоящая.",
                    fontSize = 16.sp, color = EvoFg
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { agreed = !agreed }.padding(vertical = 10.dp)
                ) {
                    CheckMark(agreed)
                    Spacer(Modifier.width(14.dp))
                    Text("Понимаю, голосом машина об этом не предупредит", fontSize = 16.sp, color = EvoFg)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = agreed, onClick = onMute) { Text("Заглушить", fontSize = 16.sp, color = if (agreed) EvoDanger else EvoMuted) }
        },
        dismissButton = { TextButton(onClick = onKeep) { Text("Оставить звук", fontSize = 16.sp, color = EvoAccent) } }
    )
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
        if (on) LineIcon(LineIcons.check, EvoOnAccent, 22.dp)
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
