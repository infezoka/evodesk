package com.evolute.sleepfix

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.sleepfix.adb.Adb
import java.util.concurrent.Executors

/** Состояние экрана. */
private data class UiState(
    val loading: Boolean = true,
    /** Идёт обслуживание по кнопке. */
    val busy: Boolean = false,
    val status: Status? = null,
    val autostart: Boolean = Settings.DEFAULT_AUTOSTART,
    /** Итог последнего действия, остаётся до следующего. */
    val message: String? = null,
    val log: List<String> = emptyList(),
    val showLog: Boolean = false
)

/**
 * Единственный экран SleepFix: статус, тумблер «Автозапуск при загрузке», обслуживание
 * по кнопке, ссылка на поддержку проекта.
 *
 * Экран открывается только вручную: приложение ничего не показывает поверх лаунчера.
 *
 * Все обращения к машине идут через один фоновый поток ([io]), поэтому состояние экрана
 * меняется только последовательно. Экран ничего не опрашивает: состояние читается при
 * открытии и после действий пользователя.
 */
class MainActivity : ComponentActivity() {

    private val io = Executors.newSingleThreadExecutor()
    private val log by lazy { SleepLog.get(this) }
    private var ui by mutableStateOf(UiState())

    /**
     * Изменить состояние экрана из любого потока: чтение и запись — на UI-потоке, поэтому
     * обновление из [io] не затирает одновременное нажатие (и наоборот).
     */
    private fun update(change: (UiState) -> UiState) = runOnUiThread { ui = change(ui) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ui.copy(autostart = Settings(this).autostart)
        setContent {
            SleepFixTheme {
                Screen(
                    ui = ui,
                    onTrimNow = ::trimNow,
                    onThanks = ::openThanks,
                    onAutostart = ::setAutostart,
                    onToggleLog = ::toggleLog
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        // Поток не прерываем: обрезка идёт на машине и должна получить запись в журнал.
        io.shutdown()
        super.onDestroy()
    }

    private fun setAutostart(on: Boolean) {
        Settings(this).autostart = on
        update { it.copy(autostart = on) }
        log.info("настройка: автозапуск при загрузке ${if (on) "включён" else "выключен"}")
    }

    private fun toggleLog() {
        update { s ->
            val show = !s.showLog
            s.copy(showLog = show, log = if (show) log.tail(LOG_LINES) else emptyList())
        }
    }

    /**
     * Перечитать состояние машины. DoIP-рутина при простом открытии экрана — не чаще раза
     * в [DoipThrottle.MIN_INTERVAL_MS]; кнопка обслуживания ограничением не связана.
     */
    private fun refresh() {
        io.execute {
            val status = session(allowDoip = DoipThrottle.allowedNow()) { adb -> readStatus(adb) }
            update { it.copy(loading = false, status = status) }
        }
    }

    /** «Выполнить обслуживание сейчас»: отменить задание 808 и обрезать, не дожидаясь 3 суток. */
    private fun trimNow() {
        if (ui.busy) return
        update { it.copy(busy = true, message = "Выполняю обслуживание…") }
        io.execute {
            var done: String? = null
            val status = session(allowDoip = true) { adb ->
                val (st, message) = trimNow(adb)
                done = message
                st
            }
            val tail = log.tail(LOG_LINES)
            update {
                it.copy(
                    status = status,
                    busy = false,
                    message = done ?: "Не удалось подключиться: ${status.adbError}",
                    log = tail
                )
            }
        }
    }

    private fun trimNow(adb: Adb): Pair<Status, String> {
        val before = Maintenance.lastRun(adb)
        val res = Maintenance.apply(adb, force = true, log = log, reason = "now")
        var message = when (res.outcome) {
            Maintenance.TrimOutcome.STARTED ->
                if (res.delaySec > 0L) {
                    "Обрезка запланирована: начнётся через ${FstrimFix.delayText(res.delaySec)} — " +
                        "не раньше 10 минут после загрузки."
                } else {
                    "Обрезка идёт в фоне…"
                }
            Maintenance.TrimOutcome.PENDING -> "Обрезка уже запланирована или выполняется."
            Maintenance.TrimOutcome.NOT_NEEDED -> "Обрезка не требуется."
            Maintenance.TrimOutcome.FAILED -> "Обрезка не запущена: ${res.detail}."
        }
        if (res.outcome == Maintenance.TrimOutcome.STARTED && res.delaySec == 0L) {
            val run = Maintenance.awaitTrim(adb, before, Maintenance.TRIM_WAIT_MS)
            message = when {
                run == null -> "Обрезка идёт дольше обычного, итог появится в статусе позже."
                run.rc == 0 -> "Готово: обрезка выполнена."
                else -> "Обрезка завершилась с ошибкой (rc=${run.rc}), подробности в журнале."
            }
        }
        return readStatus(adb) to message
    }

    /**
     * Состояние для экрана. Если задание 808 снова в очереди (например, после загрузки не
     * удалось поднять ADB), оно отменяется здесь — экран сам исправляет то, что показывает.
     */
    private fun readStatus(adb: Adb): Status {
        var job = Maintenance.jobState(adb)
        if (job.state != FstrimFix.JobState.CANCELLED) {
            job = Maintenance.cancelJob(adb)
            log.info("status: задание 808 отменено при открытии экрана → ${job.state}")
        }
        return Status(
            adbOk = true,
            job = job.state,
            jobRaw = job.raw,
            probe = Maintenance.probe(adb),
            lastRun = Maintenance.lastRun(adb)
        )
    }

    /**
     * Поднять локальный ADB, выполнить [block] и закрыть сессию.
     * Ошибка подключения превращается в статус «ADB недоступен» с причиной.
     */
    private fun session(allowDoip: Boolean, block: (Adb) -> Status): Status {
        val bridge = Bridge(this) { log.line(it) }
        return try {
            bridge.use { b -> block(b.ensureAdb(allowDoip = allowDoip)) }
        } catch (t: Throwable) {
            log.err("экран: ADB", t)
            Status(adbOk = false, adbError = t.message ?: t.javaClass.simpleName)
        }
    }

    private fun openThanks() {
        val url = getString(R.string.thanks_url)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            log.err("ссылка: браузер", t)
            update { it.copy(message = "Не удалось открыть ссылку: $url") }
        }
    }

    companion object {
        const val LOG_LINES = 40
    }
}

// ------------------------------------------------------------------ экран

@Composable
private fun Screen(
    ui: UiState,
    onTrimNow: () -> Unit,
    onThanks: () -> Unit,
    onAutostart: (Boolean) -> Unit,
    onToggleLog: () -> Unit
) {
    val ctx = LocalContext.current
    val version = remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Bg2, Bg)))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp, vertical = 20.dp)
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 960.dp)
                .align(Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("SleepFix", fontSize = 28.sp, fontWeight = FontWeight.SemiBold, color = Fg)
                    Text(
                        listOfNotNull(version?.let { "Версия $it" }, "исправление холодного старта")
                            .joinToString(" · "),
                        fontSize = 13.sp, color = Muted
                    )
                }
                val (headline, headlineColor) = headline(ui)
                Chip(headline, headlineColor)
            }

            Text(
                "При выключении зажигания система запускала обслуживание памяти и не успевала " +
                    "заснуть за отведённые 20 секунд — головное устройство перезагружалось. " +
                    "SleepFix отменяет это системное задание и выполняет обслуживание заранее, " +
                    "на включённой машине.",
                fontSize = 14.sp, color = Muted
            )
            Text(
                "Подходит для головного устройства F515 (Seres) с локальным ADB. " +
                    "На других ГУ исправление не заработает.",
                fontSize = 12.sp, color = Muted
            )

            StatusRow(ui)

            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Автозапуск при загрузке", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Fg)
                        Text(
                            "Выполнять исправление автоматически после загрузки. " +
                                "Экран при этом не открывается.",
                            fontSize = 12.sp, color = Muted
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = ui.autostart, onCheckedChange = onAutostart)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = onTrimNow,
                    enabled = !ui.busy,
                    modifier = Modifier.weight(1f).height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = OnAccent)
                ) {
                    Text(if (ui.busy) "Выполняю…" else "Выполнить обслуживание сейчас", fontSize = 15.sp)
                }
                OutlinedButton(
                    onClick = onThanks,
                    modifier = Modifier.weight(1f).height(52.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Fg)
                ) {
                    Text("Поддержать разработчика", fontSize = 15.sp)
                }
            }

            ui.message?.let { Text(it, fontSize = 14.sp, color = Fg) }

            TextButton(onClick = onToggleLog) {
                Text(if (ui.showLog) "Скрыть журнал" else "Показать журнал", fontSize = 13.sp)
            }
            if (ui.showLog) {
                Panel {
                    Text(
                        if (ui.log.isEmpty()) "Журнал пуст" else ui.log.joinToString("\n"),
                        fontSize = 11.sp,
                        color = Muted,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}

/** Одно слово о состоянии: зелёное — исправление действует. */
private fun headline(ui: UiState): Pair<String, Color> {
    val st = ui.status ?: return "Проверка…" to Muted
    return when {
        !st.adbOk -> "Нет доступа к системе" to Danger
        st.job != FstrimFix.JobState.CANCELLED -> "Задание 808 на месте" to Danger
        else -> "Исправление действует" to Ok
    }
}

@Composable
private fun StatusRow(ui: UiState) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val st = ui.status

        // 1. Системное задание, из-за которого головное устройство не засыпало.
        val job = st?.job
        val (jobValue, jobColor) = when (job) {
            null -> if (ui.loading) "…" to Muted else "Нет данных" to Muted
            FstrimFix.JobState.CANCELLED -> "Отменено" to Ok
            FstrimFix.JobState.SCHEDULED -> "Ждёт простоя" to Danger
            FstrimFix.JobState.RUNNING -> "Выполняется" to Danger
            FstrimFix.JobState.UNKNOWN -> "Неизвестно" to Warn
        }
        val jobHint = when (job) {
            null -> "состояние задания ещё не прочитано"
            FstrimFix.JobState.CANCELLED -> "задание не сработает при выключении зажигания"
            FstrimFix.JobState.SCHEDULED -> "задание в очереди: при выключении зажигания возможен холодный старт"
            FstrimFix.JobState.RUNNING -> "задание работает прямо сейчас"
            FstrimFix.JobState.UNKNOWN -> "ответ системы: " + st.jobRaw.take(120).ifBlank { "пустой" }
        }
        Cell("Задание 808", jobValue, jobHint, jobColor, Modifier.weight(1f))

        // 2. обрезка: то, что SleepFix делает вместо системного задания.
        val probe = st?.probe
        val age = st?.trimAgeSec()
        val startsIn = probe?.trimStartsInSec()
        // Брошенная блокировка важна, только пока свежей обрезки нет.
        val interrupted = probe?.lockState == FstrimFix.LockState.STALE &&
            (age == null || age > FstrimFix.MAX_AGE_SEC)
        val lastRc = st?.lastRun?.rc
        val (trimValue, trimColor) = when {
            probe == null -> if (ui.loading) "…" to Muted else "Нет данных" to Muted
            startsIn != null && startsIn > 0L -> "Запланирована" to Accent
            startsIn != null -> "Выполняется" to Accent
            interrupted -> "Прервана" to Warn
            age == null -> "Ещё не было" to Warn
            age > FstrimFix.MAX_AGE_SEC -> "Давно" to Warn
            else -> FstrimFix.ageText(age) to Ok
        }
        val trimHint = when {
            probe == null -> "возраст последней обрезки неизвестен"
            startsIn != null && startsIn > 0L -> "начнётся через ${FstrimFix.delayText(startsIn)} — после 10 минут от загрузки"
            startsIn != null -> "идёт в фоне, около минуты"
            interrupted ->
                "скрипт обрезки завершился без итога (ребут или сбой запуска); перезапуск — кнопкой или при загрузке"
            lastRc != null && lastRc != 0 -> "последний запуск закончился ошибкой rc=$lastRc"
            age == null -> "будет запланирована при следующем открытии"
            else -> "повторяется, если старше 3 суток"
        }
        Cell("Последняя обрезка", trimValue, trimHint, trimColor, Modifier.weight(1f))

        // 3. Локальный ADB — единственный доступ приложения к системе.
        val (adbValue, adbColor) = when {
            st == null -> "…" to Muted
            !st.adbOk -> "Недоступен" to Danger
            else -> "Доступен" to Ok
        }
        val adbHint = when {
            st == null -> "подключение к 127.0.0.1:5555"
            !st.adbOk -> st.adbError ?: "причина неизвестна"
            else -> "локальное подключение 127.0.0.1:5555"
        }
        Cell("Локальный ADB", adbValue, adbHint, adbColor, Modifier.weight(1f))
    }
}

@Composable
private fun Cell(title: String, value: String, hint: String, color: Color, modifier: Modifier = Modifier) {
    Panel(modifier) {
        Text(title, fontSize = 12.sp, color = Muted)
        Text(value, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = color)
        Text(hint, fontSize = 12.sp, color = Muted)
    }
}

@Composable
private fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Card.copy(alpha = 0.92f))
            .border(1.dp, Line, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        content()
    }
}

@Composable
private fun Chip(text: String, color: Color) {
    Text(
        text,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(50))
            .padding(horizontal = 14.dp, vertical = 7.dp)
    )
}
