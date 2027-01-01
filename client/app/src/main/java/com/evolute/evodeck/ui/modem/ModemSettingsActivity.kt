package com.evolute.evodeck.ui.modem

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.modem.ApnMode
import com.evolute.evodeck.core.modem.ModemController
import com.evolute.evodeck.core.modem.ModemSettings
import com.evolute.evodeck.core.modem.ModemState
import com.evolute.evodeck.core.modem.ModemStore
import com.evolute.evodeck.core.modem.ModemType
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ModemSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { EvoTheme { ModemSettingsScreen(onBack = { finish() }) } }
    }

    companion object {
        fun intent(ctx: Context): Intent = Intent(ctx, ModemSettingsActivity::class.java)
    }
}

@Composable
private fun ModemSettingsScreen(onBack: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var activeKey by remember { mutableStateOf("") }
    var settings by remember { mutableStateOf(ModemStore.load(ctx, null)) }
    var state by remember { mutableStateOf(ModemState(enabled = settings.enabled)) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var showPass by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            if (!busy) {
                val s = withContext(Dispatchers.IO) { runCatching { ModemController.readState(ctx) }.getOrElse { state } }
                state = s
                val on = ModemStore.isEnabled(ctx)
                val transient = s.stage in setOf("search", "modules", "modeswitch", "boot", "mass")
                val off = s.stage in setOf("disabled", "idle")
                if (off) {
                    activeKey = ""
                    settings = ModemStore.load(ctx, null).copy(enabled = on)
                } else if (s.modemKey.isNotBlank() && !transient && s.modemKey != activeKey) {
                    activeKey = s.modemKey
                    settings = ModemStore.load(ctx, s.modemKey).copy(enabled = on)
                } else if (settings.enabled != on) {
                    settings = settings.copy(enabled = on)
                }
            }
            delay(1500)
        }
    }

    fun humanError(t: Throwable): String {
        var c: Throwable? = t
        while (c != null) {
            val msg = c.message.orEmpty()
            if (c is java.io.EOFException || c is java.net.SocketException ||
                msg.contains("EOFException") || msg.contains("Connection reset") || msg.contains("Broken pipe")
            ) return "связь с ADB оборвалась, повторите"
            c = c.cause
        }
        return t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }

    fun humanNote(raw: String): String {
        val last = raw.trim().lines().lastOrNull { it.isNotBlank() }.orEmpty()
        return when {
            raw.contains("APPLY_OK") -> "применено"
            last.contains("сохранено", ignoreCase = true) -> "сохранено"
            raw.contains("APPLY_FAIL") -> "ошибка применения"
            last.isNotEmpty() -> last
            else -> "готово"
        }
    }

    fun apply(revert: (() -> Unit)? = null, action: () -> String) {
        if (busy) return
        busy = true
        note = "применяю…"
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) { runCatching { action() } }
                res.onSuccess { note = humanNote(it) }
                    .onFailure {
                        note = "ошибка: ${humanError(it)}"
                        revert?.invoke()
                    }
            } finally {
                busy = false
            }
        }
    }

    val transientStage = state.stage in setOf("search", "modules", "modeswitch", "boot", "mass", "disabled", "idle")
    val canEditProfile = activeKey.isNotBlank() && !transientStage

    Column(
        Modifier.fillMaxSize().background(EvoBgGradient)
            .verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Назад", color = EvoAccent) }
            Spacer(Modifier.width(8.dp))
            Text("USB-модем", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        }

        Card(title = "Подключение") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("USB-модем", color = EvoFg, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    Text(
                        if (settings.enabled) "Функция включена" else "Функция выключена",
                        color = EvoMuted, fontSize = 12.sp
                    )
                }
                Switch(
                    checked = settings.enabled,
                    enabled = !busy,
                    onCheckedChange = { on ->
                        settings = settings.copy(enabled = on)
                        val next = settings
                        apply(revert = {
                            settings = settings.copy(enabled = !on)
                            ModemStore.setEnabledPref(ctx, !on)
                        }) {
                            ModemStore.setEnabledPref(ctx, next.enabled)
                            ModemController.applyToggle(ctx, on)
                        }
                    },
                    colors = SwitchDefaults.colors(checkedThumbColor = EvoFg, checkedTrackColor = EvoAccent)
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                when {
                    state.present && activeKey.isNotBlank() && state.modemModel.isNotBlank() -> "Модем: ${state.modemModel} · $activeKey"
                    state.present && activeKey.isNotBlank() -> "Модем: $activeKey"
                    else -> "Модем не подключён — настройки профиля задаются при подключении"
                },
                color = EvoMuted, fontSize = 12.sp
            )
            Spacer(Modifier.height(4.dp))
            Text(state.statusText(), color = statusColor(state), fontSize = 14.sp)
            Text(state.details(), color = EvoMuted, fontSize = 12.sp)
            if (state.error.isNotEmpty()) Text(state.error, color = EvoDanger, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            TextButton(enabled = !busy && settings.enabled, onClick = { apply { ModemController.restart(ctx) } }) {
                Text("Перезапустить подключение", color = EvoAccent)
            }
        }

        Card(title = "Параметры APN") {
            if (!canEditProfile) {
                Text(
                    "Для неизвестного модема используется режим «Автоматически». Подключите модем, чтобы задать и сохранить его личные настройки.",
                    color = EvoMuted, fontSize = 12.sp
                )
            }
            Text("Режим APN", color = EvoMuted, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (m in ApnMode.entries) Choice(m.label, settings.apnMode == m, enabled = !busy && canEditProfile) {
                    settings = settings.copy(apnMode = m)
                }
            }
            Spacer(Modifier.height(8.dp))
            val manual = settings.apnMode == ApnMode.MANUAL
            OutlinedTextField(
                value = settings.apn,
                onValueChange = { settings = settings.copy(apn = it) },
                label = { Text("APN") },
                enabled = manual && !busy && canEditProfile,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = settings.user,
                onValueChange = { settings = settings.copy(user = it) },
                label = { Text("Логин") },
                enabled = manual && !busy && canEditProfile,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = settings.pass,
                onValueChange = { settings = settings.copy(pass = it) },
                label = { Text("Пароль") },
                enabled = manual && !busy && canEditProfile,
                singleLine = true,
                visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth()
            )
            TextButton(onClick = { showPass = !showPass }) {
                Text(if (showPass) "Скрыть пароль" else "Показать пароль", color = EvoMuted)
            }
            OutlinedTextField(
                value = settings.dial,
                onValueChange = { settings = settings.copy(dial = it) },
                label = { Text("Номер дозвона") },
                enabled = !busy && canEditProfile,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Card(title = "Тип модема") {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (t in ModemType.entries) Choice(t.label, settings.type == t, enabled = !busy && canEditProfile) {
                    settings = settings.copy(type = t)
                }
            }
            Text(
                "Авто определяет тип по USB-интерфейсам; ручной выбор помогает, если автоопределение ошиблось.",
                color = EvoMuted, fontSize = 12.sp
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(enabled = !busy && canEditProfile, onClick = {
                val snap = settings
                val key = activeKey
                apply {
                    val enabledNow = ModemStore.isEnabled(ctx)
                    val saved = snap.copy(enabled = enabledNow)
                    ModemController.saveAndApply(ctx, key, saved)
                }
            }) { Text("Сохранить", color = EvoAccent, fontWeight = FontWeight.SemiBold) }
            if (note.isNotEmpty()) Text(note, color = EvoMuted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun Card(title: String, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(EvoGlass)
            .border(1.dp, EvoLine, shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(title, color = EvoFg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        content()
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Text(
        label,
        color = if (!enabled) EvoMuted.copy(alpha = 0.5f) else if (selected) EvoFg else EvoMuted,
        fontSize = 13.sp,
        modifier = Modifier.clip(shape)
            .background(if (selected) EvoAccent.copy(alpha = 0.22f) else EvoCard)
            .border(1.dp, if (selected) EvoAccent else EvoLine, shape)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp)
    )
}

private fun statusColor(s: ModemState): Color = when {
    !s.enabled -> EvoMuted
    s.error.isNotEmpty() -> EvoDanger
    !s.present -> EvoMuted
    !s.hasSim || !s.registered -> EvoDanger
    s.ip.isNotEmpty() -> EvoOk
    else -> EvoMuted
}

private typealias ColumnScope = androidx.compose.foundation.layout.ColumnScope
