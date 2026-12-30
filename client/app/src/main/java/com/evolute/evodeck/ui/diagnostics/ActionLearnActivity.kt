package com.evolute.evodeck.ui.diagnostics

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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.compat.CompatRuntime
import com.evolute.evodeck.core.compat.CompatStore
import com.evolute.evodeck.core.learn.CommandCheck
import com.evolute.evodeck.core.learn.Evidence
import com.evolute.evodeck.core.learn.LearnAction
import com.evolute.evodeck.core.learn.LearnCandidate
import com.evolute.evodeck.core.learn.LearnCatalog
import com.evolute.evodeck.core.learn.LearnReport
import com.evolute.evodeck.core.learn.LearnRuntime
import com.evolute.evodeck.core.learn.LearnRuntime.Stage
import com.evolute.evodeck.core.learn.LearnSync
import com.evolute.evodeck.core.learn.LearnedBinding
import com.evolute.evodeck.core.learn.LearnedStore
import com.evolute.evodeck.core.learn.WriteExplain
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
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * «Обучение действиям» (docs/FIRMWARE-COMPAT.md): человек включает функцию штатной кнопкой, EvoDeck сравнивает
 * снимки свойств и сохраняет подтверждённый сигнал. Обучение только читает. Пишет один отдельный шаг — «Проверить
 * команду» ([CommandCheck]), только для функций из белого списка и только по кнопке.
 */
class ActionLearnActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EvoTheme {
                ActionLearnScreen(onBack = { finish() })
            }
        }
    }

    override fun onStart() {
        super.onStart()
        CommandCheck.visible = true
    }

    /** Ушли с экрана: неотправленную команду забываем, идущая проверка сама вернёт исходное состояние. */
    override fun onStop() {
        CommandCheck.visible = false
        if (CommandCheck.state.value.stage != CommandCheck.Stage.RUN) CommandCheck.cancel()
        super.onStop()
    }
}

@Composable
private fun ActionLearnScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val profile by CompatRuntime.profile.collectAsState()
    val learn by LearnRuntime.state.collectAsState()
    val tour by LearnRuntime.tour.collectAsState()
    val check by CommandCheck.state.collectAsState()
    val writing = check.stage != CommandCheck.Stage.IDLE
    LaunchedEffect(Unit) { CompatRuntime.start(ctx) }

    var selected by remember { mutableStateOf(learn.action ?: LearnCatalog.ALL.first()) }
    // Файл перечитывается после каждого изменения.
    var revision by remember { mutableStateOf(0) }
    var net by remember { mutableStateOf<String?>(null) }
    var netBusy by remember { mutableStateOf(false) }
    var askUpload by remember { mutableStateOf(false) }
    val firmware = profile?.firmware
    val book = remember(firmware, learn.stage, learn.saved, tour, revision, check) { firmware?.let { LearnedStore(ctx.filesDir).book(it) } }
    val shared = remember(firmware, revision) { firmware?.let { LearnedStore(ctx.filesDir).shared(it) }.orEmpty() }
    val own = book?.bindings.orEmpty()
    // Таблица имён этой прошивки: по ней видно, каким функциям учить нечему.
    val blocked = remember(firmware) { LearnCatalog.blocked(CompatStore(ctx.filesDir).names()) }
    val running = learn.stage != Stage.IDLE
    val action = learn.action?.takeIf { running } ?: tour?.current ?: selected

    fun network(title: String, block: suspend () -> Result<String>) {
        if (netBusy) return
        netBusy = true
        net = title
        scope.launch {
            net = block().fold({ it }, { "Не получилось: ${it.message ?: it.javaClass.simpleName}" })
            netBusy = false
            revision++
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
                Text("Обучение действиям", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                Text(
                    "Проверено ${LearnCatalog.ALL.count { own[it.id]?.verified == true }} из ${LearnCatalog.ALL.size - blocked.size}" +
                        " · без сигнала чтения ${blocked.size}" +
                        (firmware?.let { " · ${it.fingerprint}" } ?: " · определяю прошивку…"),
                    fontSize = 12.sp, color = EvoMuted, maxLines = 1
                )
            }
            Spacer(Modifier.width(12.dp))
            if (firmware != null && !running && !writing) {
                if (tour == null) LearnButton("Пройти по всем") { LearnRuntime.startTour(ctx, firmware) }
                else LearnButton("Закончить обход") { LearnRuntime.stopTour() }
                Spacer(Modifier.width(10.dp))
                if (own.isNotEmpty()) {
                    LearnButton("Отправить на сервер") { askUpload = true }
                    Spacer(Modifier.width(10.dp))
                }
            }
            LearnButton("Назад", onClick = onBack)
        }
        net?.let { Text(it, fontSize = 13.sp, color = EvoMuted) }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            ActionList(
                selected = action, own = own, shared = shared, blocked = blocked, absent = book?.absent.orEmpty(),
                enabled = !running && !writing && tour == null, onSelect = { selected = it }, modifier = Modifier.weight(1f)
            )
            Panel(Modifier.weight(1.5f)) {
                val t = tour
                if (askUpload && !running && firmware != null) Upload(
                    onSend = {
                        askUpload = false
                        network("Собираю и отправляю…") { LearnSync.upload(ctx, firmware) }
                    },
                    onCancel = { askUpload = false }
                )
                else if (t != null && t.current == null && !running) TourDone(learn.saved, own.isNotEmpty()) { askUpload = true }
                else {
                    if (t != null) Text("Функция ${t.index + 1} из ${t.queue.size}", fontSize = 13.sp, color = EvoMuted)
                    Text(action.title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                    learn.error?.let { Text(it, fontSize = 14.sp, color = EvoWarn) }
                    if (writing) CommandAsk(action, check)
                    else if (!running) {
                        learn.saved?.let { Text(it, fontSize = 14.sp, color = EvoOk) }
                        Intro(
                            action, own[action.id], shared[action.id], blocked = blocked[action.id],
                            // В обходе порядок шагов объясняем один раз, на первой функции.
                            guide = t == null || t.index == 0,
                            onStart = { LearnRuntime.start(ctx, action) },
                            onVerify = { b -> firmware?.let { LearnRuntime.verify(ctx, it, action, b) } },
                            onForget = {
                                firmware?.let { LearnRuntime.forget(ctx, it, action) }
                                revision++
                            }
                        )
                        if (firmware != null) CommandBlock(action, own[action.id], check)
                        if (t != null && firmware != null) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            LearnButton("Пропустить") { LearnRuntime.skip() }
                            LearnButton("Нет в машине") { LearnRuntime.markAbsent(ctx, firmware, action) }
                        }
                        if (t == null && firmware != null && LearnSync.enabled) LearnButton("Загрузить готовое с сервера") {
                            network("Спрашиваю сервер…") {
                                LearnSync.fetch(ctx, firmware).map { n ->
                                    if (n > 0) "С сервера получено привязок: $n" else "Для этой прошивки на сервере пока ничего нет"
                                }
                            }
                        }
                    } else {
                        val report = learn.report
                        if (learn.stage == Stage.REVIEW && report != null) Review(action, report) { LearnRuntime.confirm(ctx, it) }
                        else Steps(action, learn)
                        LearnButton(
                            when (learn.stage) {
                                Stage.REVIEW -> "Не сохранять"
                                Stage.VERIFY, Stage.VERIFY_READ -> "Проверить позже"
                                else -> "Прервать"
                            }
                        ) { LearnRuntime.cancel() }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionList(
    selected: LearnAction,
    own: Map<String, LearnedBinding>,
    shared: Map<String, LearnedBinding>,
    blocked: Map<String, String>,
    absent: Set<String>,
    enabled: Boolean,
    onSelect: (LearnAction) -> Unit,
    modifier: Modifier
) {
    var title by remember { mutableStateOf("") }
    val custom = own.values.filter { it.action.startsWith(LearnCatalog.CUSTOM) }.mapNotNull { LearnCatalog.custom(it.title) }
    Panel(modifier) {
        (LearnCatalog.ALL + custom).groupBy { it.group }.forEach { (group, actions) ->
            Text(group.title, fontSize = 13.sp, color = EvoMuted)
            actions.forEach { a ->
                val active = a.id == selected.id
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (active) EvoAccentSoft else EvoCard2)
                        .border(1.dp, if (active) EvoAccent else EvoLine, RoundedCornerShape(12.dp))
                        .clickable(enabled = enabled) { onSelect(a) }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Text(a.title, fontSize = 15.sp, color = if (enabled || active) EvoFg else EvoMuted)
                    val mine = own[a.id]
                    val (note, color) = when {
                        mine != null && mine.verified -> "проверено: ${mine.readKey}" to EvoOk
                        mine != null -> "не проверено: ${mine.readKey}" to EvoWarn
                        a.id in shared -> "готовое: ${shared.getValue(a.id).readKey}" to EvoOk
                        a.id in absent -> "нет в этой машине" to EvoMuted
                        a.id in blocked -> blocked.getValue(a.id) to EvoMuted
                        else -> "" to EvoMuted
                    }
                    if (note.isNotEmpty()) Text(note, fontSize = 11.sp, color = color, fontFamily = FontFamily.Monospace)
                }
            }
        }
        Text("Функции нет в списке", fontSize = 13.sp, color = EvoMuted)
        OutlinedTextField(
            value = title,
            onValueChange = { title = it.take(60) },
            label = { Text("Название функции") },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        if (enabled && title.isNotBlank()) LearnButton("Выбрать «${title.trim()}»") {
            LearnCatalog.custom(title)?.let(onSelect)
            title = ""
        }
    }
}

/** До начала: что понадобится, что уже выучено. */
@Composable
private fun Intro(
    action: LearnAction,
    own: LearnedBinding?,
    shared: LearnedBinding?,
    blocked: String?,
    guide: Boolean,
    onStart: () -> Unit,
    onVerify: (LearnedBinding) -> Unit,
    onForget: () -> Unit
) {
    if (blocked != null) Text(
        "Обучать нечему: $blocked. EvoDeck не предлагает искать этот сигнал: он показал бы посторонний.",
        fontSize = 14.sp, color = EvoWarn
    )
    else Text("Условия: ${action.how}.", fontSize = 14.sp, color = EvoFg)
    if (guide && blocked == null) Text(
        "1. Нажмите «Начать обучение» и ничего не трогайте, пока EvoDeck читает машину (до минуты).\n" +
            "2. Включите функцию штатной кнопкой или в штатном меню и вернитесь сюда.\n" +
            "3. Отметьте положение, затем верните всё как было.\n" +
            "4. Выберите сигнал из изменившихся.\n" +
            "5. Повторите функцию ещё раз — EvoDeck проверит, что сигнал записан правильно.",
        fontSize = 14.sp, color = EvoMuted
    )
    Text(
        WriteExplain.intro(action),
        fontSize = 13.sp, color = EvoWarn
    )
    (own ?: shared)?.let { b ->
        Text(
            (if (own == null) "Готовое с сервера или из сборки: " else if (own.verified) "Проверено: " else "Сохранено, но не проверено: ") +
                b.readKey + " " + (b.readName ?: "(имени нет)") + "\n" +
                "исходное ${RpmCapture.fmt(b.before)}; " + b.positions.joinToString("; ") { "${it.label} ${RpmCapture.fmt(it.value)}" } + "\n" +
                (b.write?.let { "возможная команда: ${it.key}" + if (it.confirmed) "" else " — не подтверждена, не используется" } ?: "команда неизвестна"),
            fontSize = 12.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val b = own ?: shared
        if (b != null) LearnButton("Проверить", primary = own?.verified == false) { onVerify(b) }
        if (blocked == null) LearnButton(if (b == null) "Начать обучение" else "Обучить заново", primary = b == null, onClick = onStart)
        if (own != null) LearnButton("Забыть", onClick = onForget)
    }
}

@Composable
private fun Steps(action: LearnAction, learn: LearnRuntime.State) {
    val ctx = LocalContext.current
    when (learn.stage) {
        Stage.BASELINE -> {
            Text("Читаю машину до действия", fontSize = 17.sp, color = EvoFg)
            Text("До минуты. Ничего не нажимайте.", fontSize = 14.sp, color = EvoMuted)
        }
        Stage.WAIT_ON -> {
            Text(if (action.multi) "Поставьте первое положение" else "Теперь включите функцию", fontSize = 17.sp, color = EvoFg)
            Text(
                "Перейдите в штатный интерфейс или нажмите штатную кнопку: ${action.how}. Оставьте так и вернитесь сюда.",
                fontSize = 14.sp, color = EvoMuted
            )
            PositionInput(action, 0)
        }
        Stage.WAIT_OFF -> {
            Text("Снято: ${learn.done.joinToString(", ")}", fontSize = 14.sp, color = EvoOk)
            Text("Теперь верните всё как было", fontSize = 17.sp, color = EvoFg)
            Text(
                "Сигнал, который вернётся к прежнему значению, — самый надёжный." +
                    if (action.multi) " Или сначала снимите следующее положение." else "",
                fontSize = 14.sp, color = EvoMuted
            )
            LearnButton("Вернул как было", primary = true) { LearnRuntime.returned(ctx) }
            if (action.multi) PositionInput(action, learn.done.size)
        }
        Stage.VERIFY -> learn.verify?.let { step ->
            Text("Проверка записи", fontSize = 17.sp, color = EvoFg)
            if (learn.verifyNote.isNotEmpty()) Text(learn.verifyNote, fontSize = 12.sp, color = EvoOk, fontFamily = FontFamily.Monospace)
            Text(
                (if (step.back) "Верните исходное положение" else "Ещё раз поставьте штатной кнопкой: «${step.label}»") +
                    ". EvoDeck прочитает сигнал и сверит с записанным: ${RpmCapture.fmt(step.value)}.",
                fontSize = 14.sp, color = EvoMuted
            )
            LearnButton("Готово, сверить", primary = true) { LearnRuntime.check(ctx) }
            if (learn.error != null) LearnButton("Обучить заново") { LearnRuntime.start(ctx, action) }
        }
        else -> {
            Text("Читаю машину, до 30 секунд", fontSize = 17.sp, color = EvoFg)
            Text("Положение функции пока не меняйте.", fontSize = 14.sp, color = EvoMuted)
        }
    }
}

/** Кнопка снимка положения; у многопозиционной функции подпись можно поправить под свою машину. */
@Composable
private fun PositionInput(action: LearnAction, n: Int) {
    val ctx = LocalContext.current
    var label by remember(action.id, n) { mutableStateOf(action.label(n)) }
    if (action.multi) OutlinedTextField(
        value = label,
        onValueChange = { label = it.take(40) },
        label = { Text("Как называется это положение") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    LearnButton(if (action.multi) "Положение установлено" else "Функция включена", primary = n == 0) { LearnRuntime.position(ctx, label) }
}

@Composable
private fun Review(action: LearnAction, report: LearnReport, onConfirm: (LearnCandidate) -> Unit) {
    // Ничего не выбрано заранее, даже при совпавшем имени: решает человек.
    var chosen by remember(report) { mutableStateOf<LearnCandidate?>(null) }
    var showNoise by remember(report) { mutableStateOf(false) }
    val note = report.expectedNote
    if (note != null) Text(note, fontSize = 13.sp, color = if (report.candidates.any { it.expected }) EvoOk else EvoWarn)
    Text(
        if (report.candidates.isEmpty()) "Подходящих изменений нет. Повторите и проверьте, что функция включалась."
        else "Изменилось сигналов: ${report.candidates.size}. Выберите тот, что относится к функции:",
        fontSize = 14.sp, color = EvoFg
    )
    report.candidates.take(MAX_ROWS).forEach { c ->
        val active = c == chosen
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(if (active) EvoAccentSoft else EvoCard2)
                .border(1.dp, if (active) EvoAccent else EvoLine, RoundedCornerShape(12.dp))
                .clickable { chosen = c }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            // Сначала то, что понятно без номеров; номер и имя свойства — мелко ниже.
            if (c.expected) Text("Имя совпало с сигналом этого действия", fontSize = 15.sp, color = EvoOk)
            else if (c.hinted) Text("Имя похоже на искомое", fontSize = 15.sp, color = EvoOk)
            Text(
                c.evidence.label.replaceFirstChar { it.uppercase() },
                fontSize = 15.sp, color = if (c.evidence == Evidence.TOGGLED) EvoFg else EvoWarn
            )
            if (action.multi && !c.distinct) Text("у разных положений одно значение", fontSize = 12.sp, color = EvoWarn)
            c.otherAction?.let { Text("по имени это «$it»", fontSize = 12.sp, color = EvoWarn) }
            Text(
                "${c.line}\n${c.name ?: "имени в прошивке нет"} · ${c.type} · ${if (c.exactTime) "" else "снимок "}${clock(c.changedAtMs)}",
                fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
            )
        }
    }
    if (report.candidates.size > MAX_ROWS)
        Text("Ещё ${report.candidates.size - MAX_ROWS} — в отчёте сеанса (пакет логов)", fontSize = 12.sp, color = EvoMuted)
    chosen?.let { c -> LearnButton("Сохранить и проверить", primary = true) { onConfirm(c) } }
    if (report.noise.isNotEmpty()) {
        LearnButton(if (showNoise) "Убрать скрытые" else "Показать скрытые: ${report.noise.size}") { showNoise = !showNoise }
        if (showNoise) report.noise.groupBy { it.reason }.forEach { (reason, items) ->
            Text("${reason.label}: ${items.size}", fontSize = 12.sp, color = EvoMuted)
            Text(
                items.take(MAX_ROWS).joinToString("\n") { "${it.key} ${it.name ?: "—"}" },
                fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun TourDone(saved: String?, canSend: Boolean, onSend: () -> Unit) {
    Text("Обход закончен", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
    saved?.let { Text(it, fontSize = 14.sp, color = EvoOk) }
    Text(
        "Отправьте результат: после подтверждения с другой такой же машины или разработчиком он сам " +
            "загрузится на все машины с этой прошивкой.",
        fontSize = 14.sp, color = EvoMuted
    )
    if (canSend) LearnButton("Отправить на сервер", primary = true, onClick = onSend)
}

@Composable
private fun Upload(onSend: () -> Unit, onCancel: () -> Unit) {
    Text("Отправить на сервер EvoDeck?", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
    Text(
        "Уйдут: обученные действия, версия прошивки и пакетов, таблица имён сигналов, журналы EvoDeck, " +
            "итоги и поминутная выжимка последних поездок. В журналах могут быть названия приложений и уведомления. " +
            "VIN и серийный номер заменяются случайным кодом. Системный журнал не отправляется.",
        fontSize = 14.sp, color = EvoMuted
    )
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        LearnButton("Отправить", primary = true, onClick = onSend)
        LearnButton("Отмена", onClick = onCancel)
    }
}

@Composable
private fun Panel(modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) { content() }
}

@Composable
internal fun LearnButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(52.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (primary) EvoAccent else EvoCard)
            .border(1.dp, if (primary) Color.Transparent else EvoLine, RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (primary) EvoOnAccent else EvoFg)
    }
}

private const val MAX_ROWS = 20

private fun clock(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(ms))
