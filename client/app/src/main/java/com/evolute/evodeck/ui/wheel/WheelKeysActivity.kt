package com.evolute.evodeck.ui.wheel

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import com.evolute.evodeck.core.wheel.WheelAgentSync
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.wheel.WheelAction
import com.evolute.evodeck.core.wheel.WheelActionGroup
import com.evolute.evodeck.core.wheel.WheelBinding
import com.evolute.evodeck.core.CapabilityExecutor
import com.evolute.evodeck.core.wheel.WheelClimate
import com.evolute.evodeck.core.wheel.WheelDiagnostics
import com.evolute.evodeck.core.wheel.WheelKeyService
import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.core.wheel.WheelGesture
import com.evolute.evodeck.core.wheel.WheelGestureDetector
import com.evolute.evodeck.core.wheel.WheelKeyInfo
import com.evolute.evodeck.core.wheel.WheelKeys
import com.evolute.evodeck.core.wheel.WheelLabels
import com.evolute.evodeck.core.wheel.WheelLog
import com.evolute.evodeck.core.wheel.WheelMapping
import com.evolute.evodeck.core.wheel.WheelMappingStore
import com.evolute.evodeck.core.wheel.WheelScreen
import com.evolute.evodeck.core.wheel.WheelVoice
import com.evolute.evodeck.ui.home.LineIcon
import com.evolute.evodeck.ui.home.LineIcons
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoBg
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

/**
 * Экран «Кнопки руля»: назначения на одно, двойное и долгое нажатие, выбор
 * действия и приложения (с иконками), сброс к умолчанию и журнал событий.
 *
 * Настройки применяются сразу: [com.evolute.evodeck.core.wheel.WheelKeyService]
 * читает мапинг на каждое нажатие.
 */
class WheelKeysActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EvoTheme { WheelKeysScreen(onBack = { finish() }) }
        }
    }

    companion object {
        fun intent(ctx: Context): Intent = Intent(ctx, WheelKeysActivity::class.java)
    }
}

private enum class Picker { ACTIONS, APPS, SCREENS, ASSISTANTS, ASSISTANT_APPS }

private data class EditTarget(val keyCode: Int, val gesture: WheelGesture)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WheelKeysScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val store = remember { WheelMappingStore(ctx) }
    var mapping by remember { mutableStateOf(store.load()) }
    var edit by remember { mutableStateOf<EditTarget?>(null) }
    var picker by remember { mutableStateOf(Picker.ACTIONS) }
    var apps by remember { mutableStateOf<List<WheelAppEntry>>(emptyList()) }
    var appsLoaded by remember { mutableStateOf(false) }
    var journal by remember { mutableStateOf(WheelLog.lines()) }
    var confirmReset by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    // Диагностика: клиентская часть обновляется раз в секунду, root-часть — по кнопке.
    var rootOut by remember { mutableStateOf<String?>(null) }
    var rootChecked by remember { mutableStateOf(false) }
    var diagBusy by remember { mutableStateOf(false) }
    var diagNote by remember { mutableStateOf("") }
    var report by remember {
        mutableStateOf(WheelDiagnostics.parse(WheelDiagnostics.local(ctx), null, rootChecked = false))
    }

    fun checkChain() {
        if (diagBusy) return
        diagBusy = true
        diagNote = "проверяю…"
        scope.launch {
            WheelKeyService.ensure(ctx)
            val out = withContext(Dispatchers.IO) { WheelDiagnostics.readRoot(ctx) }
            val ping = withContext(Dispatchers.IO) { WheelDiagnostics.ping() }
            rootOut = out
            rootChecked = true
            diagNote = if (ping) "сокет отвечает (PING ушёл в приёмник)" else "сокет не отвечает: приёмник не слушает"
            diagBusy = false
        }
    }

    fun reapplyAgent() {
        if (diagBusy) return
        diagBusy = true
        diagNote = "включаю агент…"
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val feature = FeatureCatalog.byId("wheel_remap") ?: error("функция не найдена")
                    WheelKeyService.start(ctx)
                    val out = CapabilityExecutor.apply(ctx, feature, true, source = "wheel-screen")
                    ctx.getSharedPreferences("features", Context.MODE_PRIVATE)
                        .edit().putBoolean("f_wheel_remap", true).apply()
                    out
                }
            }
            diagNote = res.fold({ "агент: ${it.take(120)}" }, { "агент: ошибка — ${it.message}" })
            WheelLog.add(diagNote)
            rootOut = withContext(Dispatchers.IO) { WheelDiagnostics.readRoot(ctx) }
            rootChecked = true
            diagBusy = false
        }
    }

    // Журнал: события приходят из сервиса, экран просто перечитывает буфер.
    LaunchedEffect(Unit) {
        WheelKeyService.ensure(ctx)
        while (true) {
            journal = WheelLog.lines()
            report = WheelDiagnostics.parse(WheelDiagnostics.local(ctx), rootOut, rootChecked)
            delay(1_000)
        }
    }

    // Список приложений с иконками грузим только когда он реально нужен.
    LaunchedEffect(picker, edit) {
        if ((picker == Picker.APPS || picker == Picker.ASSISTANT_APPS) && edit != null && !appsLoaded) {
            apps = withContext(Dispatchers.IO) { WheelAppIcons.load(ctx) }
            appsLoaded = true
        }
    }

    // Коды, которые агент видел (agent.log): кнопки руля, ещё не добавленные в редактор.
    var seen by remember { mutableStateOf<List<Int>>(emptyList()) }
    var seenBusy by remember { mutableStateOf(false) }

    fun scanSeen() {
        if (seenBusy) return
        seenBusy = true
        scope.launch {
            seen = withContext(Dispatchers.IO) { WheelAgentSync.readSeen(ctx) }
            seenBusy = false
        }
    }

    fun addKey(code: Int) {
        if (code !in 1..999) return
        val next = mapping.withKey(code)
        if (next != mapping) {
            store.save(next)
            mapping = next
        }
    }

    LaunchedEffect(Unit) { scanSeen() }

    fun assign(binding: WheelBinding) {
        val target = edit ?: return
        val next = mapping.withBinding(target.keyCode, target.gesture, binding)
        store.assignedByUser(target.keyCode, target.gesture)
        store.save(next)
        mapping = next
        edit = null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EvoBgGradient)
            .verticalScroll(rememberScrollState())
            .padding(start = 28.dp, top = 22.dp, end = 28.dp, bottom = 24.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Кнопки руля", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                Text(
                    "Одно, двойное и долгое нажатие. Изменения применяются сразу.",
                    fontSize = 13.sp, color = EvoMuted
                )
            }
            TextButton(onClick = { confirmReset = true }, enabled = !mapping.isDefault()) {
                Text("Сбросить к умолчанию", color = if (mapping.isDefault()) EvoMuted else EvoAccent)
            }
            TextButton(onClick = onBack) { Text("Закрыть", color = EvoMuted) }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            "Двойное: если на кнопку назначено двойное, первое нажатие ждёт ${WheelGestureDetector.DEFAULT_WINDOW_MS} мс; " +
                "пришло второе — выполняется двойное, одиночное отменяется. Без двойного одиночное — сразу. " +
                "Долгое выполняется через 0,7 с удержания, не дожидаясь отпускания.",
            fontSize = 12.sp, color = EvoMuted
        )
        Spacer(Modifier.height(16.dp))

        DiagnosticsCard(
            report = report,
            busy = diagBusy,
            note = diagNote,
            onCheck = { checkChain() },
            onReapply = { reapplyAgent() }
        )
        Spacer(Modifier.height(12.dp))

        // Только реальные кнопки: подтверждённые на машине (каталог), добавленные/назначенные и
        // увиденные агентом (`agent.log`, через «Найти нажатые»). Типовые Android-коды руль F515
        // не шлёт (2026-12-20: ни одного `other key=`), поэтому «выдуманных» кнопок не рисуем.
        val shownCodes = mapping.keyCodes()
        AddKeyCard(
            seen = seen.filter { it !in shownCodes },
            scanning = seenBusy,
            onScan = { scanSeen() },
            onAdd = { code -> addKey(code) }
        )
        Spacer(Modifier.height(12.dp))

        for (code in shownCodes) {
            val info = WheelKeys.infoOrGeneric(code)
            KeyCard(
                ctx = ctx,
                info = info,
                mapping = mapping,
                onEdit = { gesture ->
                    edit = EditTarget(code, gesture)
                    picker = Picker.ACTIONS
                }
            )
            Spacer(Modifier.height(12.dp))
        }

        Spacer(Modifier.height(6.dp))
        JournalCard(
            lines = journal,
            onClear = { WheelLog.clear(); journal = emptyList() }
        )
    }

    val target = edit
    if (target != null) {
        val current = mapping.binding(target.keyCode, target.gesture)
        ModalBottomSheet(
            onDismissRequest = { edit = null },
            sheetState = sheetState,
            containerColor = EvoBg
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .padding(horizontal = 22.dp)
            ) {
                Text(
                    "${WheelKeys.title(target.keyCode)} · ${target.gesture.title} нажатие",
                    fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = EvoFg
                )
                Text(
                    "Сейчас: ${WheelLabels.describe(ctx, current)}",
                    fontSize = 13.sp, color = EvoMuted
                )
                Spacer(Modifier.height(10.dp))
                LazyColumn(Modifier.fillMaxWidth()) {
                    when (picker) {
                        Picker.ACTIONS -> actionItems(
                            onNone = { assign(WheelBinding.EMPTY) },
                            onAction = { action ->
                                when (action) {
                                    WheelAction.APP -> picker = Picker.APPS
                                    WheelAction.SCREEN -> picker = Picker.SCREENS
                                    WheelAction.VOICE -> picker = Picker.ASSISTANTS
                                    else -> assign(WheelBinding(action))
                                }
                            }
                        )
                        Picker.APPS -> {
                            item {
                                BackRow("‹ Назад к действиям") { picker = Picker.ACTIONS }
                            }
                            if (apps.isEmpty()) {
                                item {
                                    NoteText(
                                        if (appsLoaded) "Приложения не найдены"
                                        else "Читаю список приложений…"
                                    )
                                }
                            } else {
                                items(apps, key = { it.packageName }) { app ->
                                    AppRow(app) {
                                        assign(WheelBinding(WheelAction.APP, app.packageName))
                                    }
                                }
                            }
                        }
                        Picker.SCREENS -> {
                            item {
                                BackRow("‹ Назад к действиям") { picker = Picker.ACTIONS }
                            }
                            items(WheelScreen.entries) { screen ->
                                WheelScreenRow(screen.title, screen.token) {
                                    assign(WheelBinding(WheelAction.SCREEN, screen.token))
                                }
                            }
                        }
                        Picker.ASSISTANTS -> {
                            item {
                                BackRow("‹ Назад к действиям") { picker = Picker.ACTIONS }
                            }
                            item {
                                ActionRow(
                                    title = "Как в настройках EvoDeck",
                                    hint = "Сейчас: ${WheelVoice.configuredLabel(ctx)}" + (WheelVoice.problem(ctx, "")?.let { " — $it" } ?: ""),
                                    enabled = true
                                ) { assign(WheelBinding(WheelAction.VOICE)) }
                            }
                            item {
                                ActionRow(
                                    title = "Штатный помощник (Sera)",
                                    hint = WheelVoice.problem(ctx, WheelVoice.TARGET_SYSTEM) ?: "Всегда Sera, без общей настройки; нужен root ADB",
                                    enabled = true
                                ) { assign(WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_SYSTEM)) }
                            }
                            item {
                                ActionRow(
                                    title = "Алиса",
                                    hint = WheelVoice.problem(ctx, WheelVoice.TARGET_ALICE) ?: "Приложение Яндекса с Алисой",
                                    enabled = true
                                ) { assign(WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_ALICE)) }
                            }
                            item {
                                ActionRow(
                                    title = "Алиса в Навигаторе",
                                    hint = WheelVoice.problem(ctx, WheelVoice.TARGET_NAVI) ?: "Навигатор открывается сразу с Алисой",
                                    enabled = true
                                ) { assign(WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_NAVI)) }
                            }
                            item {
                                ActionRow(
                                    title = "Голос EvoDeck",
                                    hint = WheelVoice.problem(ctx, WheelVoice.TARGET_BRIDGE)
                                        ?: "Без Sera: маршруты, музыка, окна, климат. Настройки — «Звук и голос» → «Голос EvoDeck»",
                                    enabled = true
                                ) { assign(WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_BRIDGE)) }
                            }
                            item {
                                ActionRow(
                                    title = "Другой помощник…",
                                    hint = "Только с голосовым вызовом; просто открыть приложение — «Запустить приложение»",
                                    enabled = true
                                ) { picker = Picker.ASSISTANT_APPS }
                            }
                        }
                        Picker.ASSISTANT_APPS -> {
                            item {
                                BackRow("‹ Назад к помощникам") { picker = Picker.ASSISTANTS }
                            }
                            if (apps.isEmpty()) {
                                item {
                                    NoteText(
                                        if (appsLoaded) "Приложения не найдены"
                                        else "Читаю список приложений…"
                                    )
                                }
                            } else {
                                items(apps, key = { it.packageName }) { app ->
                                    AppRow(app) {
                                        assign(
                                            WheelBinding(
                                                WheelAction.VOICE,
                                                WheelVoice.argForPackage(app.packageName)
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Сбросить назначения?") },
            text = {
                Text(
                    "Все кнопки вернутся к умолчанию: медиа — Яндекс Музыка, " +
                        "голос — выбранный ассистент."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    mapping = store.reset()
                    confirmReset = false
                }) { Text("Сбросить", color = EvoDanger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text("Отмена", color = EvoMuted) }
            }
        )
    }
}

/** Куда ведёт действие, если ему нужен аргумент. */
private fun WheelAction.whenNeedsArg(): Picker? = when {
    this == WheelAction.APP -> Picker.APPS
    this == WheelAction.SCREEN -> Picker.SCREENS
    else -> null
}

private fun androidx.compose.foundation.lazy.LazyListScope.actionItems(
    onNone: () -> Unit,
    onAction: (WheelAction) -> Unit
) {
    item {
        ActionRow(
            title = "Не назначено",
            hint = "Если у кнопки не назначено ни одно нажатие — она работает штатно",
            enabled = true,
            onClick = onNone
        )
    }
    val order = listOf(
        WheelActionGroup.MEDIA,
        WheelActionGroup.VOICE,
        WheelActionGroup.VOLUME,
        WheelActionGroup.CLIMATE,
        WheelActionGroup.APP,
        WheelActionGroup.SCREEN
    )
    for (group in order) {
        val actions = WheelAction.assignable.filter { it.group == group }
        if (actions.isEmpty()) continue
        item { GroupHeader(group.title) }
        items(actions) { action ->
            val enabled = action.confirmed &&
                (action.climate == null || WheelClimate.hasCommand(action))
            ActionRow(
                title = action.title,
                hint = action.hint,
                enabled = enabled,
                onClick = { onAction(action) }
            )
        }
    }
}

@Composable
private fun KeyCard(
    ctx: Context,
    info: WheelKeyInfo,
    mapping: WheelMapping,
    onEdit: (WheelGesture) -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoGlass)
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(info.title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
            Spacer(Modifier.width(10.dp))
            Text("keyCode ${info.code}", fontSize = 12.sp, color = EvoMuted)
        }
        Text(info.hint, fontSize = 12.sp, color = EvoMuted)
        Spacer(Modifier.height(8.dp))
        for (gesture in WheelGesture.entries) {
            val binding = mapping.binding(info.code, gesture)
            val label = WheelLabels.describe(ctx, binding)
            GestureRow(
                gesture = gesture,
                label = label,
                assigned = !binding.isNone,
                onClick = { onEdit(gesture) }
            )
        }
    }
}

@Composable
private fun GestureRow(
    gesture: WheelGesture,
    label: String,
    assigned: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            gesture.title.replaceFirstChar { it.uppercase() },
            fontSize = 12.sp,
            color = EvoMuted,
            modifier = Modifier.width(82.dp)
        )
        Text(
            label,
            fontSize = 15.sp,
            color = if (assigned) EvoFg else EvoMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        LineIcon(LineIcons.chevronRight, EvoAccent, 20.dp)
    }
}

/**
 * Добавить кнопку руля в редактор: коды, которые агент видел в `agent.log`
 * (нажатия неназначенных кнопок уходят штатно и пишутся как `other key=`), или ручной ввод.
 */
@Composable
private fun AddKeyCard(
    seen: List<Int>,
    scanning: Boolean,
    onScan: () -> Unit,
    onAdd: (Int) -> Unit
) {
    var manual by remember { mutableStateOf("") }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard)
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Добавить кнопку", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onScan, enabled = !scanning) {
                Text(if (scanning) "ищу…" else "Найти нажатые", color = if (scanning) EvoMuted else EvoAccent)
            }
        }
        Text(
            "Подтверждены ⏯ ⏭ ⏮, голос и ★. ГУ знает ещё громкость +/−, без звука, ответить/сбросить " +
                "вызов, AVM, MODE, OK приборки — нажмите кнопку на руле, затем «Найти нажатые»: если ГУ её " +
                "получает, она появится ниже. Не появилась — кнопка идёт мимо ГУ (круиз и т.п.), " +
                "перехватить её нельзя.",
            fontSize = 12.sp, color = EvoMuted
        )
        if (seen.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            for (code in seen) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onAdd(code) }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(WheelKeys.title(code), fontSize = 15.sp, color = EvoFg, modifier = Modifier.weight(1f))
                    Text("keyCode $code", fontSize = 12.sp, color = EvoMuted)
                    Spacer(Modifier.width(10.dp))
                    Text("+ добавить", fontSize = 13.sp, color = EvoAccent)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = manual,
                onValueChange = { v -> manual = v.filter { it.isDigit() }.take(3) },
                label = { Text("keyCode вручную") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(220.dp)
            )
            Spacer(Modifier.width(10.dp))
            val code = manual.toIntOrNull()
            TextButton(
                onClick = { if (code != null) { onAdd(code); manual = "" } },
                enabled = code != null && code in 1..999
            ) { Text("Добавить", color = if (code != null) EvoAccent else EvoMuted) }
        }
    }
}

/** Самопроверка цепочки: где рвётся путь «кнопка → агент → сокет → сервис → действие». */
@Composable
private fun DiagnosticsCard(
    report: WheelDiagnostics.Report,
    busy: Boolean,
    note: String,
    onCheck: () -> Unit,
    onReapply: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard)
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Самопроверка", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
            Spacer(Modifier.width(10.dp))
            val problem = report.firstProblem
            Text(
                if (problem == null) "разрывов не видно" else "разрыв: ${problem.title}",
                fontSize = 12.sp,
                color = if (problem == null) EvoOk else EvoDanger,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onCheck, enabled = !busy) {
                Text("Проверить цепочку", color = if (busy) EvoMuted else EvoAccent)
            }
            TextButton(onClick = onReapply, enabled = !busy) {
                Text("Включить агент заново", color = if (busy) EvoMuted else EvoAccent)
            }
        }
        if (note.isNotBlank()) Text(note, fontSize = 12.sp, color = EvoMuted)
        Spacer(Modifier.height(6.dp))
        for (check in report.checks) {
            Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.Top) {
                Text(
                    when (check.ok) { true -> "✓"; false -> "✗"; null -> "•" },
                    fontSize = 13.sp,
                    color = when (check.ok) { true -> EvoOk; false -> EvoDanger; null -> EvoMuted },
                    modifier = Modifier.width(20.dp)
                )
                Text(check.title, fontSize = 13.sp, color = EvoFg, modifier = Modifier.width(300.dp))
                Text(check.detail, fontSize = 12.sp, color = EvoMuted, modifier = Modifier.weight(1f))
            }
        }
        if (report.agentLog.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text("agent.log", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = EvoMuted)
            Text(
                report.agentLog.takeLast(12).joinToString("\n"),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = EvoMuted
            )
        }
    }
}

@Composable
private fun JournalCard(lines: List<String>, onClear: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard)
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Журнал", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
            Spacer(Modifier.width(10.dp))
            Text("${lines.size} событий", fontSize = 12.sp, color = EvoMuted)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onClear) { Text("Очистить", color = EvoMuted) }
        }
        if (lines.isEmpty()) {
            NoteText("Пока пусто: нажмите кнопку на руле.")
        } else {
            Text(
                lines.takeLast(24).joinToString("\n"),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = EvoMuted
            )
        }
    }
}

@Composable
private fun GroupHeader(title: String) {
    Text(
        title.uppercase(),
        fontSize = 11.sp,
        letterSpacing = 1.sp,
        fontWeight = FontWeight.SemiBold,
        color = EvoAccent,
        modifier = Modifier.padding(start = 6.dp, top = 12.dp, bottom = 4.dp)
    )
}

@Composable
private fun ActionRow(
    title: String,
    hint: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                fontSize = 15.sp,
                color = if (enabled) EvoFg else EvoMuted
            )
            if (hint.isNotBlank()) {
                Text(
                    if (enabled) hint else "недоступно: $hint",
                    fontSize = 11.sp,
                    color = if (enabled) EvoMuted else EvoDanger
                )
            }
        }
        if (enabled) LineIcon(LineIcons.chevronRight, EvoAccent, 20.dp)
    }
}

@Composable
private fun AppRow(app: WheelAppEntry, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(app.icon)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(app.label, fontSize = 15.sp, color = EvoFg, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(app.packageName, fontSize = 11.sp, color = EvoMuted, maxLines = 1)
        }
        LineIcon(LineIcons.chevronRight, EvoAccent, 20.dp)
    }
}

@Composable
private fun WheelScreenRow(title: String, token: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, color = EvoFg)
            Text(token, fontSize = 11.sp, color = EvoMuted)
        }
        LineIcon(LineIcons.chevronRight, EvoAccent, 20.dp)
    }
}

@Composable
private fun BackRow(title: String, onClick: () -> Unit) {
    Text(
        title,
        fontSize = 13.sp,
        color = EvoAccent,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp)
    )
}

@Composable
private fun NoteText(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        color = EvoMuted,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
    )
}

@Composable
private fun AppIcon(icon: ImageBitmap?) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(EvoBg),
        contentAlignment = Alignment.Center
    ) {
        if (icon != null) {
            Image(bitmap = icon, contentDescription = null, modifier = Modifier.size(28.dp))
        } else {
            LineIcon(LineIcons.apps, EvoOk, 20.dp)
        }
    }
}
