package com.evolute.evodeck.ui.scenario

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.profile.ProfileStore
import com.evolute.evodeck.scenario.Action
import com.evolute.evodeck.scenario.ActionSink
import com.evolute.evodeck.scenario.CmpOp
import com.evolute.evodeck.scenario.CycleDetector
import com.evolute.evodeck.scenario.EngineEvent
import com.evolute.evodeck.scenario.FeatureAvailability
import com.evolute.evodeck.scenario.FeatureCategory
import com.evolute.evodeck.scenario.FeatureIcon
import com.evolute.evodeck.scenario.MediaCommand
import com.evolute.evodeck.scenario.PresetEntry
import com.evolute.evodeck.scenario.Risk
import com.evolute.evodeck.scenario.Rule
import com.evolute.evodeck.scenario.RuleValidator
import com.evolute.evodeck.scenario.ScenarioEngine
import com.evolute.evodeck.scenario.ScenarioFeature
import com.evolute.evodeck.scenario.ScenarioFeatures
import com.evolute.evodeck.scenario.ScenarioLabels
import com.evolute.evodeck.scenario.ScenarioPresets
import com.evolute.evodeck.scenario.ScenarioRepository
import com.evolute.evodeck.scenario.ScenarioRuntime
import com.evolute.evodeck.scenario.ScenarioSafety
import com.evolute.evodeck.scenario.SignalCatalog
import com.evolute.evodeck.scenario.SystemEvent
import com.evolute.evodeck.scenario.Trigger
import com.evolute.evodeck.ui.home.AppIcon
import com.evolute.evodeck.ui.home.AppIcons
import com.evolute.evodeck.ui.home.ClimateIcons
import com.evolute.evodeck.ui.home.LineIcon
import com.evolute.evodeck.ui.home.LineIcons
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccentSoft
import com.evolute.evodeck.ui.theme.EvoBg2
import com.evolute.evodeck.ui.theme.EvoBgGradient
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoCardGradient
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoOnAccent
import com.evolute.evodeck.ui.theme.EvoTheme
import com.evolute.evodeck.ui.theme.EvoWarn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Редактор сценариев активного профиля водителя: список правил, форма правила,
 * диагностика (отклонённые правила и циклы) и сухой прогон без исполнения действий.
 */
class ScenarioEditorActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EvoTheme { ScenarioEditorScreen(onBack = { finish() }) }
        }
    }
}

// Локальные алиасы на токены космической палитры (без HEX).
private val EvoErr = EvoDanger
private val FieldBg = EvoBg2
/** Выделенная граница: акцент приглушён, без «свечения». */
private val SelectedLine = EvoAccent.copy(alpha = 0.55f)

// Модель формы (RuleForm, build/toForm, fmt) — в RuleForm.kt: её проверяют JVM-тесты.

// ---------------------------------------------------------------- описания

private fun eventTitle(e: SystemEvent): String = when (e) {
    SystemEvent.BOOT_READY -> "Запуск системы"
    SystemEvent.ACC_ON -> "Зажигание (пробуждение ГУ)"
    // Источника нет: остались только в старых правилах, редактор их не предлагает.
    SystemEvent.READY -> "Готов к движению (не поддерживается)"
    SystemEvent.APP_FOREGROUND -> "Приложение на экране (не поддерживается)"
    SystemEvent.TIME -> "Время"
}

private const val SAVE_FAILED = "Не удалось сохранить правила (ошибка записи файла). Изменение не применено."

/** Предупреждение о пропущенных при чтении правилах (битые элементы файла). */
private fun loadErrorsNotice(errors: List<String>): String? =
    if (errors.isEmpty()) null
    else "Часть правил не прочитана и будет потеряна при сохранении " +
        "(копия файла — scenarios_*.json.corrupt): ${errors.joinToString("; ")}"

private fun mediaTitle(m: MediaCommand): String = ScenarioLabels.mediaTitle(m)

/** Подпись функции каталога с её значением: «Обдув стекла: вкл». */
private fun describeFeature(featureId: String, value: Double): String =
    ScenarioLabels.featureText(featureId, value)

private fun describeTrigger(t: Trigger): String = when (t) {
    is Trigger.Change -> ScenarioLabels.title(t.signal) + ": " +
        (t.from?.let { "${ScenarioLabels.valueText(t.signal, it)} → " } ?: "→ ") +
        ScenarioLabels.valueText(t.signal, t.to)
    is Trigger.Threshold -> buildString {
        append(
            "${ScenarioLabels.title(t.signal)} ${t.op.symbol} " +
                ScenarioLabels.valueText(t.signal, t.value)
        )
        if (t.hysteresis > 0) append(", гист. ${fmt(t.hysteresis)}")
        if (t.debounceMs > 0) append(", ${t.debounceMs} мс")
    }
    is Trigger.Event -> if (t.kind == SystemEvent.TIME) {
        t.arg?.let { "Ежедневно в $it" } ?: "Каждую минуту"
    } else eventTitle(t.kind) + (t.arg?.let { " ($it)" } ?: "")
}

private fun describeAction(a: Action): String = when (a) {
    is Action.Notify -> "Уведомление «${a.text}»"
    is Action.LaunchApp -> when (a.packages.size) {
        0 -> "Запустить приложения"
        1 -> "Запустить ${appLabel(a.packages.first())}"
        else -> "Запустить ${a.packages.size} прил.: ${a.packages.joinToString(", ") { appLabel(it) }}"
    }
    is Action.Media -> "Медиа: ${mediaTitle(a.command)}"
    is Action.Feature -> "Функция: ${ScenarioLabels.featureActionText(a)}"
    is Action.Capability -> "Функция ${a.id}: ${if (a.on) "вкл" else "выкл"}"
    is Action.SetSignal -> "Записать «${ScenarioLabels.title(a.signal)}» = " +
        ScenarioLabels.valueText(a.signal, a.value)
    is Action.Assistant -> "Вызвать штатного помощника"
    is Action.SearchYandexMusic -> "Поиск в Яндекс Музыке"
    is Action.Wait -> "Пауза ${fmt(a.ms / 1000.0)} с"
}

// ---------------------------------------------------------------- приложения

private data class AppEntry(val pkg: String, val label: String)

/** Подписи приложений для описаний правил (пакет → человеческое имя). */
private val appLabels = androidx.compose.runtime.mutableStateMapOf<String, String>()

private fun appLabel(pkg: String): String = appLabels[pkg] ?: pkg

/** Установленные приложения с иконкой и названием (Main/Launcher), без самого EvoDeck. */
private fun loadApps(ctx: Context): List<AppEntry> = runCatching {
    val pm = ctx.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    @Suppress("DEPRECATION")
    val resolved = if (Build.VERSION.SDK_INT >= 33) {
        pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
    } else {
        pm.queryIntentActivities(intent, 0)
    }
    resolved.asSequence()
        .map { it.loadLabel(pm).toString().trim() to it.activityInfo.packageName }
        .filter { (_, pkg) -> pkg != ctx.packageName }
        .distinctBy { it.second }
        .sortedBy { it.first.lowercase() }
        .map { AppEntry(it.second, it.first.ifBlank { it.second }) }
        .toList()
}.getOrDefault(emptyList()).also { list -> list.forEach { appLabels[it.pkg] = it.label } }

// ---------------------------------------------------------------- диагностика и сухой прогон

private data class Diagnostics(val rejected: Map<String, List<String>>, val cycles: List<String>)

private fun diagnose(rules: List<Rule>): Diagnostics =
    Diagnostics(ScenarioEngine(ActionSink.DRY_RUN).setRules(rules), CycleDetector.findCycles(rules))

private data class DryRun(
    val values: Map<String, Double>,
    val events: List<EngineEvent>,
    val done: List<String>,
    val skipped: List<String>,
    /** Включённое правило → сигналы без данных (почему порог/условие сейчас «немые»). */
    val missing: Map<String, List<String>> = emptyMap()
)

/**
 * Свежий движок с DRY_RUN: ничего не исполняется. Для выбранных событий подаются
 * аргументы из триггеров правил (например, время «08:30»), чтобы их можно было проверить.
 * Значения — те же, что у рантайма (ключи + сырые propId): иначе условия готовых
 * сценариев (`0x214004bc` и т.п.) в сухом прогоне всегда были ложны.
 */
private fun dryRun(rules: List<Rule>, kinds: Set<SystemEvent>): DryRun {
    val values = ScenarioRuntime.signalValues(VehicleGateway.state.value)
    val eventTriggers = rules.flatMap { it.triggers }.filterIsInstance<Trigger.Event>()
    val events = kinds.sortedBy { it.ordinal }.flatMap { k ->
        val args = eventTriggers.filter { it.kind == k }.map { it.arg }.distinct()
        args.ifEmpty { listOf(null) }.map { EngineEvent(k, it) }
    }
    // Отдельный sink: строки движка содержат технический `Action(...)`, а в отчёте нужен
    // русский текст действия. Ничего не исполняется — sink только собирает описание.
    val done = ArrayList<String>()
    val engine = ScenarioEngine(ActionSink { id, a -> done += "$id: ${describeAction(a)}"; true })
    engine.setRules(rules)
    engine.tick(SystemClock.elapsedRealtime(), values, events)
    val missing = rules.filter { it.enabled }
        .associate { it.id to missingSignals(it, values) }
        .filterValues { it.isNotEmpty() }
    return DryRun(values, events, done, engine.lastSkipped, missing)
}

// ---------------------------------------------------------------- экран

@Composable
private fun ScenarioEditorScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val profile = remember { ProfileStore.active(ctx) }
    val repo = remember { ScenarioRepository(ctx, profile.id) }
    // Старые неизменённые копии встроенных пресетов — до показа списка обновить до текущей
    // версии пака (рантайм делает то же при старте; здесь — если он стартовал до обновления).
    val migrated = remember { runCatching { repo.migratePresets() }.getOrDefault(emptyList()) }
    var rules by remember { mutableStateOf(repo.load()) }
    var diag by remember { mutableStateOf(diagnose(rules)) }
    var form by remember { mutableStateOf<RuleForm?>(null) }
    var formErrors by remember { mutableStateOf<List<String>>(emptyList()) }
    var notice by remember {
        mutableStateOf(
            loadErrorsNotice(repo.lastLoadErrors)
                ?: migrated.takeIf { it.isNotEmpty() }?.let { ids ->
                    "Готовые сценарии обновлены до новой версии: " +
                        ids.joinToString { id -> rules.firstOrNull { it.id == id }?.name ?: id } +
                        ". Включённые остались включёнными."
                }
        )
    }
    LaunchedEffect(migrated) { if (migrated.isNotEmpty()) ScenarioRuntime.reload() }
    var confirmDelete by remember { mutableStateOf<Rule?>(null) }
    var checking by remember { mutableStateOf<Rule?>(null) }
    var dry by remember { mutableStateOf<DryRun?>(null) }
    var dryEvents by remember { mutableStateOf(setOf<SystemEvent>()) }
    var allowUnverified by remember { mutableStateOf(ScenarioSafety.allowUnverified(ctx)) }
    // Пак читается один раз на экран; добавление меняет только rules, поэтому список
    // «добавлен/не добавлен» пересчитывается от правил, а не от отдельного состояния.
    val presetPack = remember { repo.presets() }
    var presetNotice by remember { mutableStateOf<String?>(null) }
    // Подписи приложений для описаний правил — заранее, чтобы не показывать package name.
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { loadApps(ctx) } }
    // Без подтверждения владельца климата исполнитель не пишет ни климат, ни сиденья/окна/двери.
    val ownerConfirmed = remember { com.evolute.evodeck.core.climate.ClimateRuntime.ownerPref(ctx) }
    // Последние срабатывания правил из работающего рантайма; обновляются раз в 2 с.
    var activity by remember { mutableStateOf(ScenarioRuntime.activity.snapshot()) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(2_000)
            activity = ScenarioRuntime.activity.snapshot()
        }
    }

    fun reload() {
        rules = repo.load()
        diag = diagnose(rules)
        dry = null
        // Работающий рантайм должен увидеть правку сразу, не после пересоздания Home.
        ScenarioRuntime.reload()
    }

    Row(Modifier.fillMaxSize().background(EvoBgGradient).padding(start = 24.dp, end = 32.dp, top = 20.dp, bottom = 24.dp)) {
        // ---- левая колонка: правила и готовые сценарии
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
                BigButton("←  Назад", onClick = onBack)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text("Сценарии", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                    Text("Профиль: ${profile.name}", fontSize = 13.sp, color = EvoAccent)
                }
                BigButton("+  Новое правило", primary = true) {
                    form = RuleForm(); formErrors = emptyList(); notice = null
                }
            }
            Spacer(Modifier.height(14.dp))
            val presetEntries = remember(presetPack, rules) {
                presetPack?.let { ScenarioPresets.entries(rules, it) } ?: emptyList()
            }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (rules.isEmpty()) {
                    item("rules-empty") {
                        Box(
                            Modifier.fillMaxWidth().height(110.dp).clip(RoundedCornerShape(18.dp))
                                .background(EvoCardGradient).border(1.dp, EvoLine, RoundedCornerShape(18.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "Правил пока нет — добавьте готовый сценарий ниже или создайте новое правило.",
                                fontSize = 16.sp, color = EvoMuted
                            )
                        }
                    }
                }
                // Включённые правила с непроверенными командами при выключенном разрешении
                // «срабатывают» без видимого эффекта — показываем переключатель сразу в списке.
                val blockedRules = rules.filter { it.enabled && ScenarioSafety.blockedFeatures(it, allowUnverified).isNotEmpty() }
                if (blockedRules.isNotEmpty() || allowUnverified) {
                    item("allow-unverified") {
                        UnverifiedBanner(
                            blockedCount = blockedRules.size,
                            allowUnverified = allowUnverified,
                            onAllowUnverified = {
                                allowUnverified = it
                                ScenarioSafety.setAllowUnverified(ctx, it)
                            }
                        )
                    }
                }
                val conflicts = presetPack?.let { ScenarioPresets.conflicts(rules, it) } ?: emptyMap()
                val ruleNames = rules.associate { it.id to it.name }
                items(rules, key = { "rule:" + it.id }) { r ->
                    RuleCard(
                        rule = r,
                        blocked = ScenarioSafety.blockedFeatures(r, allowUnverified),
                        ownerBlocked = ScenarioSafety.ownerBlocked(r, ownerConfirmed),
                        conflicts = conflicts[r.id].orEmpty().map { ruleNames[it] ?: it },
                        activity = activity[r.id],
                        problems = diag.rejected[r.id].orEmpty(),
                        selected = form?.id == r.id,
                        onToggle = { on ->
                            val ok = repo.save(rules.map { if (it.id == r.id) it.copy(enabled = on) else it })
                            reload()
                            if (!ok) notice = SAVE_FAILED
                        },
                        presetTag = presetPack?.let { pack ->
                            when {
                                pack.byId(r.id) == null -> null
                                ScenarioPresets.isModified(r, pack) -> "готовый сценарий · изменён"
                                else -> "готовый сценарий"
                            }
                        },
                        onOpen = {
                            // Сложные правила (несколько триггеров/действий, паузы) тоже открываются:
                            // форма правит каждый элемент по выбору в списке.
                            form = r.toForm(); formErrors = emptyList(); notice = null
                        },
                        onCheck = { checking = r },
                        onDelete = { confirmDelete = r }
                    )
                }
                if (presetEntries.isNotEmpty()) {
                    item("presets-head") {
                        PresetsHeader(
                            total = presetEntries.size,
                            installed = presetEntries.count { it.installed },
                            notice = presetNotice,
                            onAddAll = {
                                val result = repo.addPresets()
                                reload()
                                presetNotice = if (result.saveFailed) {
                                    SAVE_FAILED
                                } else if (result.added.isEmpty()) {
                                    "Все готовые сценарии уже добавлены."
                                } else {
                                    "Добавлено сценариев: ${result.added.size}. " +
                                        "Они выключены — включите нужный в списке правил."
                                }
                                notice = presetNotice
                            }
                        )
                    }
                    items(presetEntries, key = { "preset:" + it.preset.rule.id }) { entry ->
                        PresetCard(
                            entry,
                            onEdit = {
                                form = ScenarioPresets.editable(rules, entry.preset).toForm()
                                formErrors = emptyList()
                                notice = null
                            }
                        ) {
                            val already = rules.any { it.id == entry.preset.rule.id }
                            val added = repo.addPreset(entry.preset.rule.id)
                            reload()
                            presetNotice = if (added) {
                                "Добавлен сценарий «${entry.preset.rule.name}». Включите его в списке правил."
                            } else if (!already) {
                                SAVE_FAILED
                            } else {
                                "«${entry.preset.rule.name}» уже добавлен."
                            }
                            notice = presetNotice
                        }
                    }
                    item("presets-foot") {
                        Text(
                            "Готовые сценарии добавляются выключенными и не дублируются: " +
                                "правило с тем же именем уже есть — повторно оно не добавится. " +
                                "«Изменить» открывает сценарий в редакторе: сохранение добавит его " +
                                "с правками, а обновления пака изменённый сценарий не перезапишут. " +
                                "Метка «не проверено» — команды на машине ещё не подтверждены.",
                            fontSize = 13.sp, color = EvoMuted
                        )
                    }
                }
            }
        }

        Spacer(Modifier.width(24.dp))

        // ---- правая колонка: форма или диагностика
        Column(Modifier.weight(1f).fillMaxHeight()) {
            val f = form
            if (f != null) {
                val editedPreset = f.id?.let { id -> presetPack?.byId(id) }
                RuleEditor(
                    form = f,
                    errors = formErrors,
                    allowUnverified = allowUnverified,
                    presetTitle = editedPreset?.let {
                        if (rules.any { r -> r.id == it.rule.id }) "Готовый сценарий" else "Готовый сценарий (ещё не добавлен)"
                    },
                    onChange = { form = it },
                    onErrors = { formErrors = it },
                    onAllowUnverified = {
                        allowUnverified = it
                        ScenarioSafety.setAllowUnverified(ctx, it)
                    },
                    onCancel = { form = null; formErrors = emptyList() },
                    onSave = {
                        val (rule, errs) = f.build()
                        if (rule == null) {
                            formErrors = errs
                        } else if (!repo.add(rule)) {
                            // Форму не закрываем: правка не потеряна, можно повторить.
                            formErrors = listOf(SAVE_FAILED)
                        } else {
                            reload()
                            form = null
                            formErrors = emptyList()
                            val rej = diag.rejected[rule.id]
                            val head = if (editedPreset != null) {
                                "Готовый сценарий «${rule.name}» сохранён" +
                                    (if (presetPack != null && ScenarioPresets.isModified(rule, presetPack))
                                        " с изменениями — обновления пака его не перезапишут" else "") +
                                    (if (!rule.enabled) ". Включите его в списке правил" else "")
                            } else "Правило «${rule.name}» сохранено"
                            notice = if (rej == null) "$head."
                            else "$head, но движок его отклонил: ${rej.joinToString()}"
                        }
                    }
                )
            } else {
                DiagnosticsPanel(
                    rules = rules,
                    diag = diag,
                    notice = notice,
                    dry = dry,
                    dryEvents = dryEvents,
                    onToggleEvent = { e -> dryEvents = if (e in dryEvents) dryEvents - e else dryEvents + e },
                    onDryRun = { dry = dryRun(rules, dryEvents) }
                )
            }
        }
    }

    checking?.let { r ->
        RuleCheckDialog(
            rule = r,
            // Ручной запуск игнорирует выключенность правила, но не разрешения исполнителя.
            blocked = ScenarioSafety.blockedFeatures(r, allowUnverified),
            ownerBlocked = ScenarioSafety.ownerBlocked(r, ownerConfirmed),
            onDismiss = { checking = null },
            onFinished = { activity = ScenarioRuntime.activity.snapshot() }
        )
    }

    confirmDelete?.let { r ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            containerColor = EvoCard,
            title = { Text("Удалить правило?", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = EvoFg) },
            text = { Text("«${r.name}» будет удалено из профиля ${profile.name}.", fontSize = 16.sp, color = EvoMuted) },
            confirmButton = {
                TextButton(onClick = {
                    val ok = repo.remove(r.id)
                    if (ok && form?.id == r.id) form = null
                    confirmDelete = null
                    reload()
                    notice = if (ok) "Правило «${r.name}» удалено." else SAVE_FAILED
                }) { Text("Удалить", fontSize = 17.sp, color = EvoErr) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("Отмена", fontSize = 17.sp, color = EvoMuted) }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PresetsHeader(total: Int, installed: Int, notice: String?, onAddAll: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Готовые сценарии", fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                Text(
                    "Добавлено $installed из $total · добавляются выключенными",
                    fontSize = 13.sp, color = EvoMuted
                )
            }
            Spacer(Modifier.width(12.dp))
            BigButton("Добавить все", onClick = onAddAll)
        }
        notice?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, fontSize = 14.sp, color = EvoAccent)
        }
    }
}

/** Глобальное разрешение непроверенных команд — в списке правил, а не только в форме. */
@Composable
private fun UnverifiedBanner(
    blockedCount: Int,
    allowUnverified: Boolean,
    onAllowUnverified: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(EvoWarn.copy(alpha = 0.10f))
            .border(1.dp, EvoWarn.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Разрешить непроверенные команды", fontSize = 17.sp, color = EvoFg, fontWeight = FontWeight.SemiBold)
            Text(
                if (allowUnverified) {
                    "Включено: окна, люк и двери выполняются, хотя на машине не проверены."
                } else {
                    "Выключено: у $blockedCount вкл. правил команды окон/люка/дверей только пишутся в журнал."
                },
                fontSize = 13.sp, color = EvoWarn
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = allowUnverified,
            onCheckedChange = onAllowUnverified,
            colors = SwitchDefaults.colors(
                checkedTrackColor = EvoAccent, checkedThumbColor = EvoFg,
                uncheckedTrackColor = EvoCard2, uncheckedThumbColor = EvoMuted, uncheckedBorderColor = EvoLine
            )
        )
    }
}

/** Готовый сценарий: что делает, метка проверки и кнопка «Добавить». */
@Composable
private fun PresetCard(entry: PresetEntry, onEdit: () -> Unit, onAdd: () -> Unit) {
    val preset = entry.preset
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(EvoCardGradient)
            .border(
                1.dp,
                if (entry.installed) EvoOk.copy(alpha = 0.4f) else EvoLine,
                RoundedCornerShape(18.dp)
            )
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                preset.rule.name, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                modifier = Modifier.weight(1f)
            )
            PresetBadge(preset.verified)
        }
        Spacer(Modifier.height(6.dp))
        Text(preset.description, fontSize = 14.sp, color = EvoMuted)
        Text(
            "Делает: " + preset.rule.actions.joinToString(", ", transform = ::describeAction),
            fontSize = 13.sp, color = EvoMuted
        )
        if (preset.tags.isNotEmpty()) {
            Text(preset.tags.joinToString(" · "), fontSize = 12.sp, color = EvoAccent)
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (entry.installed) {
                Text(
                    if (entry.modified) "добавлен ✓ · изменён" else "добавлен ✓",
                    fontSize = 14.sp, color = EvoOk, fontWeight = FontWeight.Medium
                )
            } else {
                Box(
                    Modifier.height(44.dp).clip(RoundedCornerShape(12.dp)).background(EvoAccent)
                        .clickable { onAdd() }.padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center
                ) { Text("Добавить", fontSize = 15.sp, color = EvoOnAccent, fontWeight = FontWeight.SemiBold) }
            }
            Spacer(Modifier.width(10.dp))
            // «Изменить»: открыть в редакторе; сохранение добавит сценарий с правками или обновит его.
            Box(
                Modifier.height(44.dp).clip(RoundedCornerShape(12.dp)).background(EvoAccent.copy(alpha = 0.16f))
                    .border(1.dp, SelectedLine, RoundedCornerShape(12.dp))
                    .clickable { onEdit() }.padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center
            ) { Text("Изменить", fontSize = 15.sp, color = EvoFg, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
private fun PresetBadge(verified: Boolean) {
    val color = if (verified) EvoOk else EvoWarn
    Box(
        Modifier.clip(RoundedCornerShape(8.dp)).background(color.copy(alpha = 0.16f))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(if (verified) "проверено" else "не проверено", fontSize = 11.sp, color = color)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleCard(
    rule: Rule,
    blocked: List<ScenarioFeature>,
    ownerBlocked: List<ScenarioFeature>,
    conflicts: List<String>,
    activity: com.evolute.evodeck.scenario.RuleActivity.Entry?,
    problems: List<String>,
    selected: Boolean,
    presetTag: String? = null,
    onToggle: (Boolean) -> Unit,
    onOpen: () -> Unit,
    onCheck: () -> Unit,
    onDelete: () -> Unit
) {
    val apps = rule.actions.filterIsInstance<Action.LaunchApp>().flatMap { it.packages }.distinct()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 96.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (selected) SolidColor(EvoAccentSoft) else EvoCardGradient)
            .border(1.dp, if (selected) SelectedLine else if (problems.isNotEmpty()) EvoErr.copy(alpha = 0.6f) else EvoLine, RoundedCornerShape(18.dp))
            .clickable { onOpen() }
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                rule.name, fontSize = 19.sp, fontWeight = FontWeight.SemiBold,
                color = if (rule.enabled) EvoFg else EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            presetTag?.let { Text(it, fontSize = 12.sp, color = EvoAccent) }
            Text(
                "Когда: " + rule.triggers.joinToString(" или ", transform = ::describeTrigger) +
                    if (rule.conditions.isNotEmpty()) " (+${rule.conditions.size} усл.)" else "",
                fontSize = 14.sp, color = EvoMuted, maxLines = 2, overflow = TextOverflow.Ellipsis
            )
            Text(
                "Делать: " + rule.actions.joinToString(", ", transform = ::describeAction),
                fontSize = 14.sp, color = EvoMuted, maxLines = 2, overflow = TextOverflow.Ellipsis
            )
            if (apps.isNotEmpty()) {
                FlowRow(
                    Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    apps.forEach { pkg -> AppChip(pkg) }
                }
            }
            if (problems.isNotEmpty()) {
                Text("Отклонено: " + problems.joinToString("; "), fontSize = 13.sp, color = EvoErr, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (blocked.isNotEmpty()) {
                Text(
                    "Не выполнится: " + blocked.joinToString(", ") { it.title } +
                        " — непроверенные команды выключены",
                    fontSize = 13.sp, color = EvoWarn, maxLines = 3, overflow = TextOverflow.Ellipsis
                )
            }
            if (rule.enabled && ownerBlocked.isNotEmpty()) {
                Text(
                    "Не выполнится: " + ownerBlocked.joinToString(", ") { it.title } +
                        " — управление климатом не подтверждено владельцем (карточка климата)",
                    fontSize = 13.sp, color = EvoWarn, maxLines = 3, overflow = TextOverflow.Ellipsis
                )
            }
            if (conflicts.isNotEmpty()) {
                Text(
                    "Спорит с «${conflicts.joinToString("», «")}» за ту же функцию — оставьте включённым одно",
                    fontSize = 13.sp, color = EvoWarn, maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
            // Статус и у выключенного правила, если его запускали вручную кнопкой «Проверить».
            if (rule.enabled || activity != null) {
                Text(
                    activityText(activity),
                    fontSize = 13.sp,
                    color = when {
                        activity == null -> EvoMuted
                        activity.ok -> EvoOk
                        else -> EvoErr
                    },
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = rule.enabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = EvoFg,
                checkedTrackColor = EvoAccent,
                uncheckedThumbColor = EvoMuted,
                uncheckedTrackColor = EvoCard2,
                uncheckedBorderColor = EvoLine
            )
        )
        Spacer(Modifier.width(12.dp))
        // «Проверить»: условия сейчас + реальный запуск действий (RuleCheckDialog).
        Box(
            Modifier.height(52.dp).clip(RoundedCornerShape(13.dp)).background(EvoAccent.copy(alpha = 0.16f))
                .border(1.dp, SelectedLine, RoundedCornerShape(13.dp))
                .clickable { onCheck() }.padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center
        ) { Text("Проверить", fontSize = 15.sp, color = EvoFg, fontWeight = FontWeight.SemiBold) }
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier.height(52.dp).clip(RoundedCornerShape(13.dp)).background(EvoErr.copy(alpha = 0.13f))
                .clickable { onDelete() }.padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center
        ) { Text("Удалить", fontSize = 15.sp, color = EvoErr, fontWeight = FontWeight.Medium) }
    }
}

/** Этап диалога «Проверить». */
private enum class CheckPhase { VIEW, CONFIRM, RUNNING, DONE }

/**
 * Диалог «Проверить»: живое состояние триггеров и условий на данных машины (раз в секунду)
 * и реальный запуск действий правила с результатом по каждому шагу. Перед запуском команд
 * в машину — подтверждение со списком того, что будет сделано.
 */
@Composable
private fun RuleCheckDialog(
    rule: Rule,
    blocked: List<ScenarioFeature>,
    ownerBlocked: List<ScenarioFeature>,
    onDismiss: () -> Unit,
    onFinished: () -> Unit
) {
    val ctx = LocalContext.current
    var phase by remember(rule.id) { mutableStateOf(CheckPhase.VIEW) }
    val steps = remember(rule.id) { androidx.compose.runtime.mutableStateListOf<com.evolute.evodeck.scenario.StepResult>() }
    var runError by remember(rule.id) { mutableStateOf<String?>(null) }
    // Живые данные машины: тот же снимок, что получает рантайм.
    val live by produceState(initialValue = liveCheck(rule), rule) {
        while (true) {
            kotlinx.coroutines.delay(1_000)
            value = liveCheck(rule)
        }
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val carActions = remember(rule) { carActionsForConfirm(rule) }

    fun runNow() {
        phase = CheckPhase.RUNNING
        steps.clear()
        runError = null
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    ScenarioRuntime.runNow(ctx, rule) { s ->
                        // Прогресс по шагам — в главный поток.
                        scope.launch(Dispatchers.Main) { if (steps.none { it.index == s.index }) steps += s }
                    }
                }
            }
            result.onSuccess { all ->
                steps.clear(); steps.addAll(all)
            }.onFailure { runError = it.message ?: it.javaClass.simpleName }
            phase = CheckPhase.DONE
            onFinished()
        }
    }

    AlertDialog(
        onDismissRequest = { if (phase != CheckPhase.RUNNING) onDismiss() },
        containerColor = EvoCard,
        title = {
            Text("Проверка: ${rule.name}", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (!rule.enabled) {
                    Text("Правило выключено — само оно не сработает. Запустить вручную можно.", fontSize = 14.sp, color = EvoWarn)
                }
                if (!live.fresh) {
                    Text(
                        "Нет свежих данных машины (поток не идёт или ГУ спит) — условия по сигналам сейчас ложны.",
                        fontSize = 14.sp, color = EvoWarn
                    )
                }
                Label("Когда (триггеры, обновление раз в секунду)")
                live.check.triggers.forEach { t ->
                    val color = when (t.state) {
                        com.evolute.evodeck.scenario.CheckState.OK -> EvoOk
                        com.evolute.evodeck.scenario.CheckState.NO_DATA -> EvoWarn
                        else -> EvoMuted
                    }
                    Text(
                        "• ${describeTrigger(t.trigger)} — ${checkStateText(t.state)}" +
                            (t.value?.let { v -> t.trigger.signalKey?.let { " (сейчас ${ScenarioLabels.valueText(it, v)})" } } ?: ""),
                        fontSize = 15.sp, color = color
                    )
                }
                Label("Условия")
                if (live.check.conditions.isEmpty()) {
                    Text("Нет — достаточно триггера.", fontSize = 15.sp, color = EvoMuted)
                }
                live.check.conditions.forEach { c ->
                    val mark = when (c.state) {
                        com.evolute.evodeck.scenario.CheckState.OK -> "✓"
                        com.evolute.evodeck.scenario.CheckState.NO_DATA -> "?"
                        else -> "✗"
                    }
                    val now = c.value?.let { v ->
                        val sig = (c.condition as? com.evolute.evodeck.scenario.Condition.Compare)?.signal
                            ?: (c.condition as? com.evolute.evodeck.scenario.Condition.Signal)?.id
                        sig?.let { " (сейчас ${ScenarioLabels.valueText(it, v)})" }
                    } ?: ""
                    Text(
                        "$mark ${conditionText(c.condition)} — ${checkStateText(c.state)}$now",
                        fontSize = 15.sp,
                        color = when (c.state) {
                            com.evolute.evodeck.scenario.CheckState.OK -> EvoOk
                            com.evolute.evodeck.scenario.CheckState.NO_DATA -> EvoWarn
                            else -> EvoErr
                        }
                    )
                }
                Text(
                    if (live.check.conditionsOk) "Условия сейчас выполнены: при срабатывании триггера правило выполнит действия."
                    else "Условия сейчас не выполнены: триггер сработает, но действия не запустятся.",
                    fontSize = 14.sp, color = if (live.check.conditionsOk) EvoOk else EvoWarn
                )
                if (blocked.isNotEmpty()) {
                    Text(
                        "Не выполнится: " + blocked.joinToString { it.title } + " — непроверенные команды выключены.",
                        fontSize = 14.sp, color = EvoWarn
                    )
                }
                if (ownerBlocked.isNotEmpty()) {
                    Text(
                        "Не выполнится: " + ownerBlocked.joinToString { it.title } +
                            " — управление климатом не подтверждено владельцем (карточка климата).",
                        fontSize = 14.sp, color = EvoWarn
                    )
                }

                Spacer(Modifier.height(6.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(EvoLine))
                Label("Действия")
                rule.actions.forEachIndexed { i, a ->
                    val s = steps.firstOrNull { it.index == i }
                    val (mark, color) = when {
                        s == null && phase == CheckPhase.RUNNING -> "…" to EvoMuted
                        s == null -> "${i + 1}." to EvoFg
                        s.ok -> "✓" to EvoOk
                        else -> "✗" to EvoErr
                    }
                    Text("$mark ${describeAction(a)}", fontSize = 16.sp, color = color)
                    if (s != null) {
                        Text("   ${s.detail} · ${s.durationMs} мс", fontSize = 13.sp, color = if (s.ok) EvoMuted else EvoErr)
                    }
                }
                when (phase) {
                    CheckPhase.CONFIRM -> {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (carActions.isEmpty()) "Выполнить действия правила сейчас?"
                            else "Машина реально выполнит: ${carActions.joinToString(", ")}. " +
                                "Убедитесь, что это безопасно (люк, двери, климат).",
                            fontSize = 15.sp, color = EvoWarn, fontWeight = FontWeight.Medium
                        )
                    }
                    CheckPhase.RUNNING -> Text(
                        "Выполняю… Команды машины идут по одной, каждая до нескольких секунд.",
                        fontSize = 14.sp, color = EvoAccent
                    )
                    CheckPhase.DONE -> {
                        val ok = steps.count { it.ok }
                        Text(
                            runError?.let { "Запуск прерван: $it" }
                                ?: "Итог: выполнено $ok из ${rule.actions.size}. Результат записан на карточку и в журнал.",
                            fontSize = 15.sp,
                            color = if (runError == null && ok == rule.actions.size) EvoOk else EvoErr,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    CheckPhase.VIEW -> Unit
                }
            }
        },
        confirmButton = {
            when (phase) {
                CheckPhase.VIEW -> TextButton(onClick = { phase = CheckPhase.CONFIRM }) {
                    Text("Выполнить действия сейчас", fontSize = 17.sp, color = EvoAccent)
                }
                CheckPhase.CONFIRM -> TextButton(onClick = { runNow() }) {
                    Text("Да, выполнить", fontSize = 17.sp, color = EvoErr)
                }
                CheckPhase.RUNNING -> Text("Выполняю…", fontSize = 17.sp, color = EvoMuted)
                CheckPhase.DONE -> TextButton(onClick = { phase = CheckPhase.CONFIRM }) {
                    Text("Ещё раз", fontSize = 17.sp, color = EvoAccent)
                }
            }
        },
        dismissButton = {
            if (phase != CheckPhase.RUNNING) {
                TextButton(onClick = { if (phase == CheckPhase.CONFIRM) phase = CheckPhase.VIEW else onDismiss() }) {
                    Text(if (phase == CheckPhase.CONFIRM) "Отмена" else "Закрыть", fontSize = 17.sp, color = EvoMuted)
                }
            }
        }
    )
}

/** Снимок для диалога «Проверить»: диагностика правила и свежесть данных машины. */
private data class LiveCheck(val check: com.evolute.evodeck.scenario.RuleCheck, val fresh: Boolean)

private fun liveCheck(rule: Rule): LiveCheck {
    val s = VehicleGateway.state.value
    val fresh = s.receivedAtMs?.let { SystemClock.elapsedRealtime() - it in 0..3_000L } ?: false
    val values = if (fresh) ScenarioRuntime.signalValues(s) else emptyMap()
    return LiveCheck(com.evolute.evodeck.scenario.ScenarioCheck.inspect(rule, values), fresh)
}

/** Иконка приложения с названием: список шагов и выбранные приложения в форме. */
@Composable
private fun AppChip(pkg: String, onRemove: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    Row(
        Modifier.clip(RoundedCornerShape(11.dp)).background(EvoCard2)
            .border(1.dp, EvoLine, RoundedCornerShape(11.dp))
            .padding(start = 6.dp, end = if (onRemove == null) 10.dp else 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(pkg, 26.dp, fallback = AppIcons.label(ctx, pkg))
        Spacer(Modifier.width(8.dp))
        Text(
            AppIcons.label(ctx, pkg), fontSize = 14.sp, color = EvoFg,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        if (onRemove != null) {
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier.size(26.dp).clip(RoundedCornerShape(8.dp)).background(EvoErr.copy(alpha = 0.14f))
                    .clickable { onRemove() },
                contentAlignment = Alignment.Center
            ) { Text("✕", fontSize = 13.sp, color = EvoErr) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppPickerDialog(
    selected: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit
) {
    val ctx = LocalContext.current
    val apps by produceState(initialValue = emptyList<AppEntry>()) {
        value = withContext(Dispatchers.IO) { loadApps(ctx) }
    }
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(selected.distinct()) }
    val filtered = remember(apps, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) apps else apps.filter {
            it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = EvoCard,
        title = { Text("Приложения в шаге", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = EvoFg) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Field(query, "Поиск по названию") { query = it }
                Spacer(Modifier.height(10.dp))
                if (apps.isEmpty()) {
                    Text("Приложения не найдены (нет разрешения видеть пакеты?)", fontSize = 15.sp, color = EvoWarn)
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(filtered, key = { it.pkg }) { app ->
                            val on = app.pkg in picked
                            AppPickerRow(app, on) {
                                picked = when {
                                    on -> picked - app.pkg
                                    picked.size < RuleValidator.MAX_APPS -> picked + app.pkg
                                    else -> picked
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Выбрано: ${picked.size} из ${RuleValidator.MAX_APPS}. Приложения откроются подряд в порядке выбора.",
                    fontSize = 13.sp, color = EvoMuted
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(picked) }) {
                Text("Сохранить (${picked.size})", fontSize = 17.sp, color = EvoAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена", fontSize = 17.sp, color = EvoMuted) }
        }
    )
}

@Composable
private fun AppPickerRow(app: AppEntry, checked: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
            .background(if (checked) EvoAccentSoft else EvoCard2)
            .border(1.dp, if (checked) SelectedLine else EvoLine, RoundedCornerShape(12.dp))
            .clickable { onToggle() }.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(app.pkg, 34.dp, fallback = app.label)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(app.label, fontSize = 16.sp, color = EvoFg, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(app.pkg, fontSize = 12.sp, color = EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(
            Modifier.size(28.dp).clip(RoundedCornerShape(8.dp))
                .background(if (checked) EvoAccent else Color.Transparent)
                .border(1.dp, if (checked) Color.Transparent else EvoLine, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (checked) Text("✓", fontSize = 16.sp, color = EvoOnAccent, fontWeight = FontWeight.SemiBold)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleEditor(
    form: RuleForm,
    errors: List<String>,
    allowUnverified: Boolean,
    presetTitle: String? = null,
    onChange: (RuleForm) -> Unit,
    onErrors: (List<String>) -> Unit = {},
    onAllowUnverified: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit
) {
    var appPicker by remember { mutableStateOf(false) }
    var manualPkg by remember { mutableStateOf("") }
    // Переключение/добавление элемента: сначала проверяется текущий, ошибки — в общий список.
    fun apply(r: Pair<RuleForm, List<String>>) {
        onErrors(r.second)
        if (r.second.isEmpty()) onChange(r.first)
    }

    Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            presetTitle ?: if (form.id == null) "Новое правило" else "Правило",
            fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = EvoFg, modifier = Modifier.weight(1f)
        )
        BigButton("Отмена", onClick = onCancel)
        Spacer(Modifier.width(10.dp))
        BigButton("Сохранить", primary = true, onClick = onSave)
    }
    Spacer(Modifier.height(14.dp))
    Column(
        Modifier.fillMaxSize().clip(RoundedCornerShape(18.dp)).background(EvoCardGradient)
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (errors.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(EvoErr.copy(alpha = 0.13f))
                    .border(1.dp, EvoErr.copy(alpha = 0.5f), RoundedCornerShape(14.dp)).padding(14.dp)
            ) {
                Text("Правило не сохранено:", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoErr)
                errors.forEach { Text("• $it", fontSize = 15.sp, color = EvoFg) }
            }
        }

        Label("Название")
        Field(form.name, "Например: Низкий заряд") { onChange(form.copy(name = it.take(60))) }

        Label(if (form.triggerCount > 1) "Триггеры (срабатывает любой)" else "Триггер")
        ItemList(
            items = form.triggerPreview().map { t -> t?.let(::describeTrigger) ?: "заполните поля ниже" },
            selected = form.triggerIndex,
            addTitle = "+ Триггер (время)",
            onSelect = { apply(form.selectTrigger(it)) },
            onRemove = { onChange(form.removeTrigger(it)) },
            onAdd = { apply(form.addTrigger()) }
        )
        Chips(TriggerKind.values().toList(), form.triggerKind, { it.title }) { onChange(form.copy(triggerKind = it)) }

        when (form.triggerKind) {
            TriggerKind.CHANGE, TriggerKind.THRESHOLD -> {
                Label("Сигнал")
                // Готовые сценарии адресуют сигнал propId — чип и подсказка ищут его в каталоге.
                val spec = form.signalSpec()
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SignalCatalog.ALL.forEach { s ->
                        Chip(
                            ScenarioLabels.titled(s),
                            selected = spec?.key == s.key
                        ) { onChange(form.copy(signal = s.key)) }
                    }
                }
                spec?.let { s ->
                    val hint = buildString {
                        append(
                            "Допустимо ${fmt(s.min)}…${fmt(s.max)}${ScenarioLabels.unitSuffix(s)}, " +
                                "тип ${ScenarioLabels.typeTitle(s.type)}"
                        )
                        if (s.risk != Risk.LOW) {
                            append(" · риск ${ScenarioLabels.riskTitle(s.risk)}: семантика не подтверждена")
                        }
                        ScenarioLabels.hint(s)?.let { append(" · $it") }
                        append(" · ${ScenarioLabels.expert(s)}")
                    }
                    Text(hint, fontSize = 13.sp, color = if (s.risk != Risk.LOW) EvoWarn else EvoMuted)
                }
                if (form.triggerKind == TriggerKind.CHANGE) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Label("Из значения (необязательно)")
                            Field(form.changeFrom, "любое", numeric = true) { onChange(form.copy(changeFrom = it)) }
                        }
                        Column(Modifier.weight(1f)) {
                            Label("В значение")
                            Field(form.changeTo, "0", numeric = true) { onChange(form.copy(changeTo = it)) }
                        }
                    }
                } else {
                    Label("Условие")
                    Chips(
                        CmpOp.values().toList(), form.op,
                        { "${ScenarioLabels.opTitle(it)}  ${it.symbol}" }
                    ) { onChange(form.copy(op = it)) }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Label("Значение")
                            Field(form.value, "20", numeric = true) { onChange(form.copy(value = it)) }
                        }
                        Column(Modifier.weight(1f)) {
                            Label("Гистерезис")
                            Field(form.hysteresis, "0", numeric = true) { onChange(form.copy(hysteresis = it)) }
                        }
                        Column(Modifier.weight(1f)) {
                            Label("Задержка, мс")
                            Field(form.debounceMs, "0", numeric = true) { onChange(form.copy(debounceMs = it)) }
                        }
                    }
                    Text(
                        "Срабатывает при переходе в условие; если оно уже выполнено на первом значении — ждёт выхода из него.",
                        fontSize = 13.sp, color = EvoMuted
                    )
                }
            }
            TriggerKind.EVENT -> {
                Label("Событие")
                // Только события, которые реально выпускает ScenarioRuntime (см. SystemEvent.RUNTIME).
                Chips(editorEvents(), form.event, ::eventTitle) { onChange(form.copy(event = it)) }
                when (form.event) {
                    SystemEvent.TIME -> TimePicker(
                        value = form.eventArg,
                        everyMinute = form.everyMinute,
                        onEveryMinute = { onChange(form.copy(everyMinute = it)) }
                    ) { onChange(form.copy(eventArg = it, everyMinute = false)) }
                    else -> Unit
                }
            }
        }

        if (form.keepConditions.isNotEmpty()) {
            Text(
                "Дополнительные условия (${form.keepConditions.size}) сохранятся без изменений: " +
                    form.keepConditions.joinToString("; ", transform = ::conditionText),
                fontSize = 13.sp, color = EvoWarn
            )
        }

        Label(if (form.actionCount > 1) "Действия (по порядку)" else "Действие")
        ItemList(
            items = form.actionPreview().map { a -> a?.let(::describeAction) ?: "заполните поля ниже" },
            selected = form.actionIndex,
            addTitle = "+ Действие",
            onSelect = { apply(form.selectAction(it)) },
            onRemove = { onChange(form.removeAction(it)) },
            onAdd = { apply(form.addAction()) }
        )
        val kinds = if (form.actionKind == ActionKind.SIGNAL) ActionKind.EDITABLE + ActionKind.SIGNAL else ActionKind.EDITABLE
        Chips(kinds, form.actionKind, { it.title }) { onChange(form.copy(actionKind = it)) }
        when (form.actionKind) {
            ActionKind.NOTIFY -> {
                Label("Текст уведомления (до 200 символов)")
                Field(form.notifyText, "Заряд ниже 20%") { onChange(form.copy(notifyText = it.take(200))) }
            }
            ActionKind.LAUNCH -> {
                Label("Приложения шага")
                if (form.pkgs.isEmpty()) {
                    Text("Ничего не выбрано: откройте список и отметьте приложения.", fontSize = 14.sp, color = EvoMuted)
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        form.pkgs.forEach { pkg ->
                            AppChip(pkg) { onChange(form.copy(pkgs = form.pkgs - pkg)) }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BigButton("Выбрать приложения", primary = true) { appPicker = true }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        if (form.pkgs.isEmpty()) "иконка и название — из системы" else "порядок = порядок запуска",
                        fontSize = 13.sp, color = EvoMuted
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        Field(manualPkg, "Пакет вручную: ru.yandex.music") { manualPkg = it.trim() }
                    }
                    Spacer(Modifier.width(8.dp))
                    BigButton("+") {
                        val p = manualPkg.trim()
                        if (p.isNotEmpty() && form.pkgs.size < RuleValidator.MAX_APPS) {
                            onChange(form.copy(pkgs = (form.pkgs + p).distinct()))
                            manualPkg = ""
                        }
                    }
                }
                Text(
                    "Одним шагом открывается до ${RuleValidator.MAX_APPS} приложений; недоступные пакеты пропускаются.",
                    fontSize = 13.sp, color = EvoMuted
                )
            }
            ActionKind.MEDIA -> {
                Label("Команда")
                Chips(MediaCommand.values().toList(), form.media, ::mediaTitle) { onChange(form.copy(media = it)) }
            }
            ActionKind.FEATURE -> {
                FeaturePicker(
                    featureId = form.featureId,
                    value = form.featureValue,
                    allowUnverified = allowUnverified,
                    // Другая функция — другое условие выключения: у вентиляции порог в обратную сторону.
                    onFeature = { f ->
                        val off = if (f.id == form.featureId) form.featureOffTemp else ""
                        val keep = if (f.id == form.featureId) form.keepUntil else null
                        onChange(form.copy(featureId = f.id, featureValue = f.values.first().value, featureOffTemp = off, keepUntil = keep))
                    },
                    onValue = { v -> onChange(form.copy(featureValue = v)) },
                    onAllowUnverified = onAllowUnverified
                )
                DurationPicker(form.featureId, form.featureValue, form.featureDurationMs) {
                    onChange(form.copy(featureDurationMs = it))
                }
                OffTempField(form, onChange)
            }
            ActionKind.ASSISTANT -> Text(
                "Вызовет Sera так же, как её кнопка. Нужен root ADB; не вышло — причина на карточке правила, другое " +
                    "приложение вместо помощника не откроется.",
                fontSize = 13.sp, color = EvoMuted
            )
            ActionKind.MUSIC_SEARCH -> Text(
                "Откроет вкладку поиска поверх текущего экрана. Если поиск не открылся — просто приложение.",
                fontSize = 13.sp, color = EvoMuted
            )
            ActionKind.WAIT -> {
                Label("Пауза перед следующим действием, секунд (до ${RuleValidator.MAX_WAIT_MS / 1000})")
                Field(form.waitSec, "1", numeric = true) { onChange(form.copy(waitSec = it)) }
            }
            ActionKind.SIGNAL -> {
                Text(
                    form.keepSignalAction?.let { "Шаг сохранится без изменений: ${describeAction(it)}" }
                        ?: "Новый шаг записи сигнала не создаётся — выберите другой вид действия.",
                    fontSize = 14.sp, color = EvoWarn
                )
            }
            ActionKind.CAPABILITY -> {
                Label("Идентификатор функции")
                Field(form.capId, "autostart") { onChange(form.copy(capId = it.trim())) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Включить", fontSize = 17.sp, color = EvoFg, modifier = Modifier.weight(1f))
                    Switch(
                        checked = form.capOn,
                        onCheckedChange = { onChange(form.copy(capOn = it)) },
                        colors = SwitchDefaults.colors(checkedTrackColor = EvoAccent, checkedThumbColor = EvoFg)
                    )
                }
                Text("Исполнитель пока не подключён: действие будет только записано в журнал.", fontSize = 13.sp, color = EvoWarn)
            }
        }

        Label("Пауза после срабатывания, мс")
        Field(form.cooldownMs, "5000", numeric = true) { onChange(form.copy(cooldownMs = it)) }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Правило включено", fontSize = 17.sp, color = EvoFg, modifier = Modifier.weight(1f))
            Switch(
                checked = form.enabled,
                onCheckedChange = { onChange(form.copy(enabled = it)) },
                colors = SwitchDefaults.colors(checkedTrackColor = EvoAccent, checkedThumbColor = EvoFg)
            )
        }
    }

    if (appPicker) {
        AppPickerDialog(
            selected = form.pkgs,
            onDismiss = { appPicker = false },
            onConfirm = { picked ->
                onChange(form.copy(pkgs = picked.take(RuleValidator.MAX_APPS)))
                appPicker = false
            }
        )
    }
}

/**
 * Список триггеров или действий правила: выбор элемента для правки, «Убрать» и «Добавить».
 * Нужен встроенным сценариям с несколькими триггерами/действиями.
 */
@Composable
private fun ItemList(
    items: List<String>,
    selected: Int,
    addTitle: String,
    onSelect: (Int) -> Unit,
    onRemove: (Int) -> Unit,
    onAdd: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEachIndexed { i, text ->
            val sel = i == selected
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(if (sel) EvoAccentSoft else FieldBg)
                    .border(1.dp, if (sel) SelectedLine else EvoLine, RoundedCornerShape(12.dp))
                    .clickable { onSelect(i) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "${i + 1}. $text", fontSize = 15.sp, color = EvoFg,
                    modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis
                )
                if (sel) Text("правится", fontSize = 12.sp, color = EvoAccent)
                if (items.size > 1) {
                    Spacer(Modifier.width(10.dp))
                    Box(
                        Modifier.clip(RoundedCornerShape(10.dp)).background(EvoErr.copy(alpha = 0.13f))
                            .clickable { onRemove(i) }.padding(horizontal = 12.dp, vertical = 6.dp)
                    ) { Text("Убрать", fontSize = 13.sp, color = EvoErr) }
                }
            }
        }
        Box(
            Modifier.height(40.dp).clip(RoundedCornerShape(12.dp)).background(EvoAccent.copy(alpha = 0.16f))
                .border(1.dp, SelectedLine, RoundedCornerShape(12.dp))
                .clickable { onAdd() }.padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center
        ) { Text(addTitle, fontSize = 14.sp, color = EvoFg, fontWeight = FontWeight.Medium) }
    }
}

/** Ежедневное время запуска: ввод ЧЧ:ММ, кнопки сдвига и быстрый выбор. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimePicker(
    value: String,
    everyMinute: Boolean,
    onEveryMinute: (Boolean) -> Unit,
    onChange: (String) -> Unit
) {
    Label("Когда запускать")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Chip("В заданное время", selected = !everyMinute) { onEveryMinute(false) }
        Chip("Каждую минуту (по условиям)", selected = everyMinute) { onEveryMinute(true) }
    }
    if (everyMinute) {
        Text(
            "Раз в минуту проверяются условия правила; срабатывание ограничено паузой после срабатывания и лимитом в час.",
            fontSize = 13.sp, color = EvoMuted
        )
        return
    }
    Label("Время запуска, ежедневно (ЧЧ:ММ)")
    Row(verticalAlignment = Alignment.CenterVertically) {
        BigButton("−1 ч") { onChange(shiftTime(value, -60)) }
        Spacer(Modifier.width(8.dp))
        BigButton("−5 мин") { onChange(shiftTime(value, -5)) }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.width(120.dp)) { Field(value, "08:30") { onChange(it.take(5)) } }
        Spacer(Modifier.width(8.dp))
        BigButton("+5 мин") { onChange(shiftTime(value, 5)) }
        Spacer(Modifier.width(8.dp))
        BigButton("+1 ч") { onChange(shiftTime(value, 60)) }
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        TIME_PRESETS.forEach { t -> Chip(t, selected = value.trim() == t) { onChange(t) } }
    }
    Text(
        "Срабатывает каждый день в ${value.trim().ifBlank { "—" }}, если ГУ включено; " +
            "условия правила (если есть) тоже должны выполняться.",
        fontSize = 13.sp, color = EvoMuted
    )
}

/** Быстрый выбор времени в редакторе. */
private val TIME_PRESETS = listOf("06:30", "07:00", "07:30", "08:00", "08:30", "09:00", "17:00", "18:00", "19:00")

/** Выбор длительности «включить на время»: бессрочно, 10 или 20 минут. */
@Composable
private fun DurationPicker(featureId: String, value: Double, durationMs: Long, onChange: (Long) -> Unit) {
    val f = ScenarioFeatures.byId(featureId) ?: return
    Label("Длительность")
    if (!ScenarioFeatures.supportsDuration(f, value)) {
        Text(
            if (ScenarioFeatures.accepts(f, value) && ScenarioFeatures.revertValue(f, value) == null &&
                f.values.any { it.label == ScenarioFeatures.OFF_LABEL }
            ) "Выбрано «${ScenarioFeatures.OFF_LABEL}» — длительность не нужна."
            else "Бессрочно: у этой функции нет значения «${ScenarioFeatures.OFF_LABEL}» для автоматического " +
                "возврата (нажатие клавиши, уставка, окна и люк).",
            fontSize = 13.sp, color = EvoMuted
        )
        return
    }
    val options = if (durationMs in DURATION_CHOICES_MS) DURATION_CHOICES_MS else DURATION_CHOICES_MS + durationMs
    Chips(options, durationMs, ::durationChoiceTitle) { onChange(it) }
    if (durationMs > 0) {
        Text(
            "Через ${durationChoiceTitle(durationMs)} функция вернётся в «${ScenarioFeatures.OFF_LABEL}». " +
                "Новая команда этой же функции отменяет прежний таймер.",
            fontSize = 13.sp, color = EvoMuted
        )
    }
}

/** «Выключить, когда в салоне…»: правило только включает, выключение задаётся здесь. */
@Composable
private fun OffTempField(form: RuleForm, onChange: (RuleForm) -> Unit) {
    val f = ScenarioFeatures.byId(form.featureId) ?: return
    if (!ScenarioFeatures.supportsDuration(f, form.featureValue)) return
    val cooled = offOp(form.featureId) == com.evolute.evodeck.scenario.CmpOp.LE
    Label(if (cooled) "Выключить, когда в салоне остынет до, °C" else "Выключить, когда в салоне нагреется до, °C")
    Field(form.featureOffTemp, "не выключать", numeric = true) { onChange(form.copy(featureOffTemp = it, keepUntil = null)) }
    val kept = form.keepUntil
    Text(
        when {
            kept != null -> "Сейчас: ${conditionText(kept)}. Число выше заменит это условие."
            form.featureOffTemp.isBlank() -> "Пусто — функция останется включённой, пока её не выключат."
            else -> "Выключит через несколько секунд после порога, даже если правило уже выключено. Выключили сами — " +
                "сценарий больше не вмешивается, пока не сработает снова."
        },
        fontSize = 13.sp, color = EvoMuted
    )
}

/** Выбор функции автомобиля: категория → функция с иконкой → значение параметра. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeaturePicker(
    featureId: String,
    value: Double,
    allowUnverified: Boolean,
    onFeature: (ScenarioFeature) -> Unit,
    onValue: (Double) -> Unit,
    onAllowUnverified: (Boolean) -> Unit
) {
    val current = ScenarioFeatures.byId(featureId)
    var category by remember { mutableStateOf(current?.category ?: FeatureCategory.CLIMATE) }

    Label("Категория")
    Chips(FeatureCategory.values().toList(), category, { it.title }) { category = it }

    Label("Функция")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ScenarioFeatures.byCategory(category).forEach { f ->
            FeatureRow(f, selected = f.id == featureId) { onFeature(f) }
        }
    }

    if (current != null && current.selectable) {
        Label("Значение")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            current.values.forEach { v ->
                Chip(v.label, selected = Math.abs(v.value - value) < 1e-9) { onValue(v.value) }
            }
        }
    }

    current?.note?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 13.sp, color = EvoMuted) }

    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Разрешить непроверенные команды", fontSize = 17.sp, color = EvoFg)
            Text(
                "Окна, люк и двери есть в прошивке, но на машине не проверены. " +
                    "Пока выключено — такие действия только пишутся в журнал.",
                fontSize = 13.sp, color = EvoWarn
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = allowUnverified,
            onCheckedChange = onAllowUnverified,
            colors = SwitchDefaults.colors(
                checkedTrackColor = EvoAccent, checkedThumbColor = EvoFg,
                uncheckedTrackColor = EvoCard2, uncheckedThumbColor = EvoMuted, uncheckedBorderColor = EvoLine
            )
        )
    }
}

@Composable
private fun FeatureRow(feature: ScenarioFeature, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(13.dp))
            .background(if (selected) EvoAccentSoft else EvoCard2)
            .border(1.dp, if (selected) SelectedLine else EvoLine, RoundedCornerShape(13.dp))
            .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FeatureGlyph(feature.icon, if (selected) EvoFg else EvoMuted, 24.dp)
        Spacer(Modifier.width(12.dp))
        Text(
            feature.title, fontSize = 16.sp, color = if (selected) EvoFg else EvoMuted,
            fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f),
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        if (feature.availability != FeatureAvailability.VERIFIED) {
            Box(
                Modifier.clip(RoundedCornerShape(8.dp)).background(EvoWarn.copy(alpha = 0.16f))
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) { Text("не проверено", fontSize = 11.sp, color = EvoWarn) }
        }
    }
}

// ---------------------------------------------------------------- иконки функций

@Composable
private fun FeatureGlyph(icon: FeatureIcon, tint: Color, size: Dp) {
    LineIcon(FeatureGlyphs.path(icon), tint, size)
}

/** Линейные иконки функций 24×24; климат переиспользует иконки карточки климата. */
private object FeatureGlyphs {
    private fun svg(vararg d: String): Path = Path().apply {
        d.forEach { addPath(PathParser().parsePathString(it).toPath()) }
    }

    private val temp by lazy {
        svg(
            "M12 4.2a2 2 0 0 1 2 2v6.6a4.2 4.2 0 1 1-4 0V6.2a2 2 0 0 1 2-2z",
            "M12 9.5v7.2"
        )
    }
    private val seat by lazy {
        svg(
            "M8 4.5h3.4a2 2 0 0 1 2 2v8.2H8z",
            "M6.5 14.7h9.2v3.8H6.5z"
        )
    }
    private val seatHeat by lazy {
        svg(
            "M7 4.8h3.2a1.9 1.9 0 0 1 1.9 1.9v7.6H7z",
            "M5.8 14.3h8.4v3.6H5.8z",
            "M15.8 5.4c1 1.2 1 2.4 0 3.6",
            "M18 7.6c1 1.2 1 2.4 0 3.6"
        )
    }
    private val seatVent by lazy {
        svg(
            "M7 4.8h3.2a1.9 1.9 0 0 1 1.9 1.9v7.6H7z",
            "M5.8 14.3h8.4v3.6H5.8z",
            "M15.8 5.2v3.3",
            "M18.2 6.6v3.3",
            "M20.4 5.2v3.3"
        )
    }
    private val windowPath by lazy {
        svg(
            "M4.5 7.5h15v9h-15z",
            "M4.5 12h15",
            "M12 7.5v9"
        )
    }
    private val auto by lazy { svg("M4.6 18 9.4 6.2 14.2 18", "M6.7 14.2h5.4") }

    fun path(icon: FeatureIcon): Path = when (icon) {
        FeatureIcon.TEMP -> temp
        FeatureIcon.FAN -> ClimateIcons.fan
        FeatureIcon.AIRFLOW -> ClimateIcons.airflow
        FeatureIcon.RECIRC -> ClimateIcons.recirc
        FeatureIcon.DEFROST -> ClimateIcons.defrost
        FeatureIcon.AUTO -> auto
        FeatureIcon.AC -> LineIcons.snow
        FeatureIcon.SEAT_HEAT -> seatHeat
        FeatureIcon.SEAT_VENT -> seatVent
        FeatureIcon.WINDOW -> windowPath
        FeatureIcon.MODE -> LineIcons.car
        FeatureIcon.POWER -> LineIcons.power
    }
}

// ---------------------------------------------------------------- диагностика

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticsPanel(
    rules: List<Rule>,
    diag: Diagnostics,
    notice: String?,
    dry: DryRun?,
    dryEvents: Set<SystemEvent>,
    onToggleEvent: (SystemEvent) -> Unit,
    onDryRun: () -> Unit
) {
    val names = rules.associate { it.id to it.name }
    Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Диагностика", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = EvoFg, modifier = Modifier.weight(1f))
        BigButton("Сухой прогон", primary = true, onClick = onDryRun)
    }
    Spacer(Modifier.height(14.dp))
    Column(
        Modifier.fillMaxSize().clip(RoundedCornerShape(18.dp)).background(EvoCardGradient)
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        notice?.let {
            Text(it, fontSize = 16.sp, color = EvoAccent)
        }
        val active = rules.count { it.enabled && it.id !in diag.rejected }
        Text("Правил: ${rules.size} · активно: $active · отклонено: ${diag.rejected.size}", fontSize = 16.sp, color = EvoFg)

        Label("Отклонённые правила")
        if (diag.rejected.isEmpty()) {
            Text("Нет — все правила приняты движком.", fontSize = 15.sp, color = EvoOk)
        } else {
            diag.rejected.forEach { (id, why) ->
                Text("• ${names[id] ?: id}: ${why.joinToString("; ")}", fontSize = 15.sp, color = EvoErr)
            }
        }

        Label("Циклы")
        if (diag.cycles.isEmpty()) {
            Text("Не найдены.", fontSize = 15.sp, color = EvoOk)
        } else {
            Text(
                "Правила в цикле «запись сигнала → триггер»: " + diag.cycles.joinToString { names[it] ?: it },
                fontSize = 15.sp, color = EvoErr
            )
        }

        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(EvoLine))
        Label("Функции автомобиля")
        Text(
            "Климат (температура, вентилятор, обдув, AUTO, A/C) и сиденья проверены на машине. " +
                "Окна, люк и двери помечены «не проверено» и выполняются только при включённом разрешении.",
            fontSize = 13.sp, color = EvoMuted
        )

        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(EvoLine))
        Label("Сухой прогон: события, которые подать вместе с текущими данными")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            editorEvents().forEach { e -> Chip(eventTitle(e), e in dryEvents) { onToggleEvent(e) } }
        }
        Text(
            "Ничего не исполняется. Триггеры «Изменение» и «Порог» на свежем движке не срабатывают " +
                "по первому значению — один шаг проверяет в основном события и условия.",
            fontSize = 13.sp, color = EvoMuted
        )

        if (dry != null) {
            Label("Поданные значения")
            val shown = dryRunShown(dry.values)
            if (shown.isNotEmpty()) {
                Text(
                    shown.joinToString("  ·  ") { (s, v) ->
                        ScenarioLabels.title(s) + " = " + ScenarioLabels.valueText(s, v)
                    },
                    fontSize = 15.sp, color = EvoFg
                )
            } else {
                Text("Нет данных автомобиля (шина не отдаёт значения).", fontSize = 13.sp, color = EvoWarn)
            }
            Text(
                "События: " + dry.events.joinToString { eventTitle(it.kind) + (it.arg?.let { a -> " ($a)" } ?: "") }
                    .ifEmpty { "нет" },
                fontSize = 15.sp, color = EvoFg
            )
            Label("Выполнились бы действия")
            if (dry.done.isEmpty()) {
                Text("Ни одно правило не сработало.", fontSize = 15.sp, color = EvoMuted)
            } else {
                dry.done.forEach { line -> Text("✓ ${prettyLine(line, names)}", fontSize = 16.sp, color = EvoOk) }
            }
            if (dry.skipped.isNotEmpty()) {
                Label("Пропущено")
                dry.skipped.forEach { line -> Text("• ${prettyLine(line, names)}", fontSize = 15.sp, color = EvoWarn) }
            }
            if (dry.missing.isNotEmpty()) {
                Label("Нет данных по сигналам (условие ложно, порог не сработает)")
                dry.missing.forEach { (id, keys) ->
                    Text(
                        "• ${names[id] ?: id}: " + keys.joinToString { ScenarioLabels.title(it) },
                        fontSize = 15.sp, color = EvoWarn
                    )
                }
            }
        }
    }
}

/** `ruleId: Action(...)` → `Имя правила: Action(...)`; состояния движка — по-русски. */
private fun prettyLine(line: String, names: Map<String, String>): String {
    val i = line.indexOf(": ")
    if (i <= 0) return line
    val id = line.substring(0, i)
    val rest = line.substring(i + 2)
    val state = when {
        rest.endsWith("ARMED") -> "готово"
        rest.endsWith("FIRED") -> "выполняется"
        rest.endsWith("COOLDOWN") -> "пауза после срабатывания"
        rest.endsWith("DISABLED") -> "выключено"
        else -> null
    }
    val text = if (state != null) rest.removeSuffix(rest.takeLastWhile { it in 'A'..'Z' }) + state else rest
    return (names[id] ?: id) + ": " + text
}

// ---------------------------------------------------------------- элементы

@Composable
private fun Label(text: String) {
    Text(text, fontSize = 14.sp, color = EvoMuted, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun Field(value: String, hint: String, numeric: Boolean = false, onChange: (String) -> Unit) {
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TextStyle(color = EvoFg, fontSize = 19.sp),
        cursorBrush = SolidColor(EvoAccent),
        keyboardOptions = if (numeric) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        modifier = Modifier.fillMaxWidth(),
        decorationBox = { inner ->
            Box(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp)).background(FieldBg)
                    .border(1.dp, EvoLine, RoundedCornerShape(12.dp)).padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (value.isEmpty()) Text(hint, fontSize = 19.sp, color = EvoMuted.copy(alpha = 0.6f))
                inner()
            }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Chips(options: List<T>, selected: T, title: (T) -> String, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { o -> Chip(title(o), o == selected) { onSelect(o) } }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.height(52.dp).clip(RoundedCornerShape(13.dp))
            .background(if (selected) EvoAccentSoft else EvoCard2)
            .border(1.dp, if (selected) SelectedLine else EvoLine, RoundedCornerShape(13.dp))
            .clickable { onClick() }.padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 16.sp, color = if (selected) EvoFg else EvoMuted, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun BigButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.height(56.dp).clip(RoundedCornerShape(14.dp))
            .background(if (primary) EvoAccent else EvoCard)
            .border(1.dp, if (primary) Color.Transparent else EvoLine, RoundedCornerShape(14.dp))
            .clickable { onClick() }.padding(horizontal = 22.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = if (primary) EvoOnAccent else EvoFg)
    }
}
