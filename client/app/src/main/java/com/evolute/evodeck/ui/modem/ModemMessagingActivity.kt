package com.evolute.evodeck.ui.modem

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.modem.ModemController
import com.evolute.evodeck.core.modem.ModemHistoryStore
import com.evolute.evodeck.core.modem.ModemSmsMessage
import com.evolute.evodeck.core.modem.ModemStore
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoBgGradient
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlass
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ModemMessagingActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { EvoTheme { ModemMessagingScreen(onBack = { finish() }) } }
    }

    companion object {
        fun intent(ctx: Context): Intent = Intent(ctx, ModemMessagingActivity::class.java)
    }
}

private enum class MsgTab { SMS, USSD }
private enum class SmsMode { INBOX, OUTBOX, COMPOSE }

@Composable
private fun ModemMessagingScreen(onBack: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(ModemStore.isEnabled(ctx)) }
    var state by remember { mutableStateOf(com.evolute.evodeck.core.modem.ModemState(enabled = enabled)) }
    var tab by remember { mutableStateOf(MsgTab.SMS) }
    var smsMode by remember { mutableStateOf(SmsMode.INBOX) }
    var inbox by remember { mutableStateOf<List<ModemSmsMessage>>(emptyList()) }
    var outbox by remember { mutableStateOf(ModemHistoryStore.outgoing(ctx)) }
    var loading by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var number by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var ussd by remember { mutableStateOf("") }
    var ussdAnswer by remember { mutableStateOf(ModemHistoryStore.lastUssd(ctx)) }
    var busy by remember { mutableStateOf(false) }

    fun loadInbox() {
        if (!enabled || loading || !state.present) return
        loading = true
        note = "загружаю входящие…"
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { ModemController.smsList(ctx) } }
            res.onSuccess { inbox = it; note = if (it.isEmpty()) "входящих SMS нет" else "входящих: ${it.size}" }
                .onFailure { note = "ошибка: ${it.message ?: it.javaClass.simpleName}" }
            loading = false
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            enabled = ModemStore.isEnabled(ctx)
            if (enabled && !busy) {
                state = withContext(Dispatchers.IO) {
                    runCatching { ModemController.readState(ctx) }
                        .getOrElse { com.evolute.evodeck.core.modem.ModemState(enabled = true) }
                }
            } else if (!enabled) {
                state = com.evolute.evodeck.core.modem.ModemState(enabled = false, stage = "disabled")
            }
            kotlinx.coroutines.delay(3000)
        }
    }

    LaunchedEffect(enabled, state.present) {
        if (enabled && state.present) loadInbox()
        outbox = ModemHistoryStore.outgoing(ctx)
    }

    Column(
        Modifier.fillMaxSize().background(EvoBgGradient)
            .verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Назад", color = EvoAccent) }
            Spacer(Modifier.width(8.dp))
            Text("СМС и USSD", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        }
        if (!enabled) {
            Text("Функция USB-модема выключена. Включите её в разделе «Обслуживание» или в настройках USB-модема.", color = EvoMuted)
            return@Column
        }
        if (!state.present) {
            Text("USB-модем не найден. Проверьте подключение модема.", color = EvoMuted)
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TabButton("SMS", tab == MsgTab.SMS) { tab = MsgTab.SMS }
            TabButton("USSD", tab == MsgTab.USSD) { tab = MsgTab.USSD }
        }
        if (tab == MsgTab.SMS) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TabButton("Входящие", smsMode == SmsMode.INBOX) { smsMode = SmsMode.INBOX }
                TabButton("Исходящие", smsMode == SmsMode.OUTBOX) { smsMode = SmsMode.OUTBOX }
                TabButton("Написать", smsMode == SmsMode.COMPOSE) { smsMode = SmsMode.COMPOSE }
            }
            when (smsMode) {
                SmsMode.INBOX -> {
                    TextButton(enabled = !loading, onClick = { loadInbox() }) { Text("Обновить", color = EvoAccent) }
                    if (inbox.isEmpty()) Text(note.ifEmpty { "Входящих SMS нет" }, color = EvoMuted)
                    for (m in inbox) SmsCard(m.sender, m.date, m.text, m.status)
                }
                SmsMode.OUTBOX -> {
                    if (outbox.isEmpty()) Text("Исходящих SMS пока нет", color = EvoMuted)
                    for (m in outbox) SmsCard(m.sender, m.date, m.text, m.status)
                }
                SmsMode.COMPOSE -> {
                    OutlinedTextField(
                        value = number,
                        onValueChange = { number = it },
                        label = { Text("Номер") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text("Текст SMS") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(enabled = !busy, onClick = {
                            if (busy) return@TextButton
                            busy = true
                            note = "отправляю…"
                            val n = number
                            val t = text
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val r = ModemController.sendSms(ctx, n.trim(), t)
                                        ModemHistoryStore.addOutgoing(ctx, n.trim().filter { it.isDigit() || it == '+' }, t, "отправлено: $r")
                                        r
                                    }
                                }
                                res.onSuccess {
                                    note = "отправлено"
                                    text = ""
                                    outbox = withContext(Dispatchers.IO) { ModemHistoryStore.outgoing(ctx) }
                                }.onFailure {
                                    withContext(Dispatchers.IO) {
                                        ModemHistoryStore.addOutgoing(ctx, n.trim().filter { it.isDigit() || it == '+' }, t, "ошибка: ${it.message}")
                                    }
                                    outbox = withContext(Dispatchers.IO) { ModemHistoryStore.outgoing(ctx) }
                                    note = "ошибка: ${it.message}"
                                }
                                busy = false
                            }
                        }) { Text("Отправить", color = EvoAccent, fontWeight = FontWeight.SemiBold) }
                        if (note.isNotEmpty()) Text(note, color = EvoMuted, fontSize = 12.sp)
                    }
                }
            }
        } else {
            OutlinedTextField(
                value = ussd,
                onValueChange = { ussd = it },
                label = { Text("USSD-код, например *100#") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(enabled = !busy, onClick = {
                    if (busy) return@TextButton
                    val code = ussd.trim()
                    if (code.isEmpty()) { note = "введите USSD-код"; return@TextButton }
                    busy = true
                    note = "отправляю…"
                    scope.launch {
                        val res = withContext(Dispatchers.IO) { runCatching { ModemController.sendUssd(ctx, code) } }
                        res.onSuccess {
                            ussdAnswer = "$code\n$it"
                            ModemHistoryStore.setLastUssd(ctx, code, it)
                            note = "ответ получен"
                        }.onFailure { note = "ошибка: ${it.message}" }
                        busy = false
                    }
                }) { Text("Отправить", color = EvoAccent, fontWeight = FontWeight.SemiBold) }
                if (note.isNotEmpty()) Text(note, color = EvoMuted, fontSize = 12.sp)
            }
            if (ussdAnswer.isNotEmpty()) {
                val shape = RoundedCornerShape(16.dp)
                Column(
                    Modifier.fillMaxWidth().clip(shape).background(EvoGlass)
                        .border(1.dp, EvoLine, shape).padding(14.dp)
                ) {
                    Text("Ответ оператора", color = EvoMuted, fontSize = 12.sp)
                    Text(ussdAnswer, color = EvoFg, fontSize = 15.sp)
                }
            }
        }
    }
}

@Composable
private fun TabButton(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Text(
        label,
        color = if (selected) EvoFg else EvoMuted,
        fontSize = 14.sp,
        modifier = Modifier.clip(shape)
            .background(if (selected) EvoAccent.copy(alpha = 0.22f) else EvoCard)
            .border(1.dp, if (selected) EvoAccent else EvoLine, shape)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 9.dp)
    )
}

@Composable
private fun SmsCard(sender: String, date: String, body: String, status: String) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(EvoGlass)
            .border(1.dp, EvoLine, shape).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row {
            Text(sender.ifEmpty { "неизвестный" }, color = EvoFg, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text(date, color = EvoMuted, fontSize = 11.sp)
        }
        Text(body, color = EvoOk, fontSize = 14.sp)
        if (status.isNotEmpty()) Text(status, color = EvoDanger.copy(alpha = 0.85f), fontSize = 11.sp)
    }
}
