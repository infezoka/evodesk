package com.evolute.evodeck.ui.scenario

import com.evolute.evodeck.scenario.Action
import com.evolute.evodeck.scenario.CmpOp
import com.evolute.evodeck.scenario.Condition
import com.evolute.evodeck.scenario.MediaCommand
import com.evolute.evodeck.scenario.Rule
import com.evolute.evodeck.scenario.RuleValidator
import com.evolute.evodeck.scenario.ScenarioFeatures
import com.evolute.evodeck.scenario.SignalCatalog
import com.evolute.evodeck.scenario.SignalSpec
import com.evolute.evodeck.scenario.SystemEvent
import com.evolute.evodeck.scenario.Trigger
import com.evolute.evodeck.scenario.readSignal
import com.evolute.evodeck.scenario.signals

/*
 * Модель формы редактора сценариев: без Compose и Android, поэтому проверяется JVM-тестами.
 * Экран — ScenarioEditorActivity.
 */

internal enum class TriggerKind(val title: String) { CHANGE("Изменение"), THRESHOLD("Порог"), EVENT("Событие") }

internal enum class ActionKind(val title: String) {
    NOTIFY("Уведомление"), LAUNCH("Приложения"), MEDIA("Медиа"), FEATURE("Функция авто"), CAPABILITY("Функция EvoDeck"),
    ASSISTANT("Штатный помощник"), MUSIC_SEARCH("Поиск в Яндекс Музыке"),
    WAIT("Пауза"),
    /** Запись сигнала: только из старых/импортированных правил; в форме сохраняется как есть. */
    SIGNAL("Запись сигнала");

    companion object {
        /** Виды, которые редактор предлагает для нового шага; SIGNAL — только у существующего. */
        val EDITABLE: List<ActionKind> = listOf(NOTIFY, LAUNCH, MEDIA, FEATURE, ASSISTANT, MUSIC_SEARCH, CAPABILITY, WAIT)
    }
}

/** Варианты длительности «включить на время» в редакторе: бессрочно, 10 и 20 минут. */
internal val DURATION_CHOICES_MS: List<Long> = listOf(0L, 10 * 60_000L, 20 * 60_000L)

internal data class RuleForm(
    val id: String? = null,
    val name: String = "",
    val enabled: Boolean = true,
    val triggerKind: TriggerKind = TriggerKind.THRESHOLD,
    val signal: String = SignalCatalog.ALL.first().key,
    val changeTo: String = "",
    val changeFrom: String = "",
    val op: CmpOp = CmpOp.GT,
    val value: String = "",
    val hysteresis: String = "0",
    val debounceMs: String = "0",
    val event: SystemEvent = SystemEvent.ACC_ON,
    val eventArg: String = "",
    val actionKind: ActionKind = ActionKind.NOTIFY,
    val notifyText: String = "",
    /** Пакеты шага «Запуск приложений»: несколько приложений, порядок сохраняется. */
    val pkgs: List<String> = emptyList(),
    val media: MediaCommand = MediaCommand.PLAY_PAUSE,
    /** Функция автомобиля из [ScenarioFeatures] и выбранное значение параметра. */
    val featureId: String = ScenarioFeatures.ALL.first().id,
    val featureValue: Double = ScenarioFeatures.ALL.first().values.first().value,
    val capId: String = "",
    val capOn: Boolean = true,
    val cooldownMs: String = "5000",
    /** Сохраняются без изменений при редактировании существующего правила. */
    val keepConditions: List<Condition> = emptyList(),
    /**
     * Гистерезис условий правила ([Rule.hysteresis]). В форме не правится, но и не теряется:
     * иначе пересохранение готового сценария («жарко в салоне») обнуляло полосу ±°C.
     */
    val keepHysteresis: Double = 0.0,
    val maxPerHour: Int = 20,
    /**
     * Событие «Время» без конкретного ЧЧ:ММ — проверка раз в минуту (так устроены готовые
     * сценарии с условиями: «подогрев при посадке» и т.п.). Выбирается явно, пустое поле — ошибка.
     */
    val everyMinute: Boolean = false,
    /** Длительность «включить на время» для функции авто; 0 — бессрочно. */
    val featureDurationMs: Long = 0L,
    /** «Выключить, когда в салоне…», °C; пусто — не выключать. Сторона — [offOp]. */
    val featureOffTemp: String = "",
    /** Условие выключения сложнее одного порога салона: в форме не правится и не теряется. */
    val keepUntil: Condition? = null,
    /** Пауза между шагами, секунды (шаг «Пауза»). */
    val waitSec: String = "1",
    /** Шаг «Запись сигнала» сохраняется без изменений. */
    val keepSignalAction: Action.SetSignal? = null,
    /**
     * Все триггеры правила. Редактируется один — [triggerIndex]: его поля — плоские поля
     * формы выше, элемент списка на этом месте при сборке заменяется ими. Пусто — один триггер.
     */
    val triggers: List<Trigger> = emptyList(),
    val triggerIndex: Int = 0,
    /** Все действия правила; редактируемое — [actionIndex] (как у триггеров). */
    val actions: List<Action> = emptyList(),
    val actionIndex: Int = 0
)

/** Сколько триггеров в форме (редактируемый слот считается всегда). */
internal val RuleForm.triggerCount: Int get() = maxOf(triggers.size, 1)

/** Сколько действий в форме. */
internal val RuleForm.actionCount: Int get() = maxOf(actions.size, 1)

/**
 * События, которые редактор предлагает (выбор триггера и сухой прогон):
 * ровно те, что выпускает ScenarioRuntime. READY/APP_FOREGROUND источника не имеют.
 */
internal fun editorEvents(): List<SystemEvent> = SystemEvent.RUNTIME

private val TIME_RE = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")

private fun parseNum(s: String): Double? =
    s.trim().replace(',', '.').toDoubleOrNull()?.takeIf { !it.isNaN() && !it.isInfinite() }

/**
 * Сигнал формы из каталога. Готовые сценарии адресуют сигнал propId (`0x21600102`),
 * форма — коротким ключом (`soc`): оба написания — один сигнал.
 */
internal fun RuleForm.signalSpec(): SignalSpec? =
    SignalCatalog.byKey(signal) ?: SignalCatalog.byId(signal)

/** Триггер из плоских полей формы (редактируемый слот) или null с ошибками в [err]. */
internal fun RuleForm.buildTrigger(err: MutableList<String>): Trigger? = when (triggerKind) {
    TriggerKind.CHANGE -> {
        val to = parseNum(changeTo)
        val from = if (changeFrom.isBlank()) null else parseNum(changeFrom)
        if (to == null) err += "Изменение: «в значение» должно быть числом"
        if (changeFrom.isNotBlank() && from == null) err += "Изменение: «из значения» должно быть числом"
        if (to != null && (changeFrom.isBlank() || from != null)) Trigger.Change(signal, to, from) else null
    }
    TriggerKind.THRESHOLD -> {
        val v = parseNum(value)
        val h = parseNum(hysteresis)
        val d = debounceMs.trim().toLongOrNull()
        if (v == null) err += "Порог: значение должно быть числом"
        if (h == null) err += "Порог: гистерезис должен быть числом"
        if (d == null) err += "Порог: задержка (мс) должна быть целым числом"
        if (v != null && h != null && d != null) Trigger.Threshold(signal, op, v, h, d) else null
    }
    TriggerKind.EVENT -> if (event == SystemEvent.TIME && everyMinute) Trigger.Event(SystemEvent.TIME, null) else {
        val arg = eventArg.trim().ifBlank { null }
        val before = err.size
        if (event !in SystemEvent.RUNTIME) err += "Событие: «${event.name}» пока не поддерживается — выберите другое"
        if (event == SystemEvent.TIME && arg == null) err += "Время: укажите ЧЧ:ММ"
        if (event == SystemEvent.TIME && arg != null && !TIME_RE.matches(arg)) err += "Время: формат ЧЧ:ММ, например 08:30"
        if (err.size > before) null
        else Trigger.Event(event, if (event == SystemEvent.TIME || event == SystemEvent.APP_FOREGROUND) arg else null)
    }
}

/** Вентиляцию выключаем, когда остыло, всё остальное — когда нагрелось. */
internal fun offOp(featureId: String): CmpOp = if (featureId.startsWith("seat.vent.")) CmpOp.LE else CmpOp.GE

/** Порог салона из условия выключения, если его можно показать одним числом; иначе null. */
internal fun offTempOf(featureId: String, until: Condition?): String? =
    (until as? Condition.Signal)?.takeIf { it.id == ScenarioFeatures.CABIN_TEMP_ID && it.op == offOp(featureId) }?.let { fmt(it.value) }

private fun RuleForm.buildUntil(f: com.evolute.evodeck.scenario.ScenarioFeature, err: MutableList<String>): Condition? {
    if (!ScenarioFeatures.supportsDuration(f, featureValue)) return null
    if (featureOffTemp.isBlank()) return keepUntil
    val t = parseNum(featureOffTemp)
    if (t == null || t !in OFF_TEMP_RANGE) {
        err += "Выключить по салону: от ${fmt(OFF_TEMP_RANGE.start)} до ${fmt(OFF_TEMP_RANGE.endInclusive)} °C"
        return null
    }
    return Condition.Signal(ScenarioFeatures.CABIN_TEMP_ID, offOp(featureId), t)
}

/** Разумные пороги салона для выключения. */
internal val OFF_TEMP_RANGE = 5.0..45.0

/** Действие из плоских полей формы (редактируемый слот) или null с ошибками в [err]. */
internal fun RuleForm.buildAction(err: MutableList<String>): Action? = when (actionKind) {
    ActionKind.NOTIFY -> Action.Notify(notifyText.trim())
    ActionKind.LAUNCH -> {
        if (pkgs.isEmpty()) err += "Приложения: ничего не выбрано"
        Action.LaunchApp(pkgs.map { it.trim() }.filter { it.isNotEmpty() }.distinct())
    }
    ActionKind.MEDIA -> Action.Media(media)
    ActionKind.FEATURE -> {
        val f = ScenarioFeatures.byId(featureId)
        if (f == null) err += "Функция: не выбрана"
        if (f != null && !ScenarioFeatures.accepts(f, featureValue)) {
            err += "Функция: значение ${fmt(featureValue)} не из каталога"
        }
        // Длительность — только там, где есть «выкл» для возврата; иначе бессрочно.
        val dur = if (f != null && ScenarioFeatures.supportsDuration(f, featureValue)) featureDurationMs else 0L
        Action.Feature(featureId, featureValue, dur, if (f == null) null else buildUntil(f, err))
    }
    ActionKind.CAPABILITY -> Action.Capability(capId.trim(), capOn)
    ActionKind.ASSISTANT -> Action.Assistant
    ActionKind.MUSIC_SEARCH -> Action.SearchYandexMusic
    ActionKind.WAIT -> {
        val s = parseNum(waitSec)
        if (s == null || s < 0) {
            err += "Пауза: число секунд"
            null
        } else Action.Wait(Math.round(s * 1000.0))
    }
    ActionKind.SIGNAL -> keepSignalAction ?: run {
        err += "Запись сигнала: новый шаг такого вида не создаётся"
        null
    }
}

private fun <T> List<T>.replaceSlot(index: Int, item: T): List<T> =
    if (isEmpty()) listOf(item) else mapIndexed { i, x -> if (i == index) item else x }

/**
 * Записать редактируемые триггер и действие в списки формы. Нужен перед переключением на
 * другой элемент: правка текущего не теряется. Ошибка — форма прежняя и список ошибок.
 */
internal fun RuleForm.commit(): Pair<RuleForm, List<String>> {
    val err = ArrayList<String>()
    val t = buildTrigger(err)
    val a = buildAction(err)
    if (t == null || a == null) return this to err
    return copy(triggers = triggers.replaceSlot(triggerIndex, t), actions = actions.replaceSlot(actionIndex, a)) to emptyList()
}

/** Триггеры для показа списком: редактируемый — из полей формы (null, если пока с ошибкой). */
internal fun RuleForm.triggerPreview(): List<Trigger?> {
    val cur = buildTrigger(ArrayList())
    return if (triggers.isEmpty()) listOf(cur) else triggers.mapIndexed { i, t -> if (i == triggerIndex) cur else t }
}

/** Действия для показа списком (как [triggerPreview]). */
internal fun RuleForm.actionPreview(): List<Action?> {
    val cur = buildAction(ArrayList())
    return if (actions.isEmpty()) listOf(cur) else actions.mapIndexed { i, a -> if (i == actionIndex) cur else a }
}

/** Перейти к правке триггера [i] (текущий сначала сохраняется в список). */
internal fun RuleForm.selectTrigger(i: Int): Pair<RuleForm, List<String>> {
    if (i == triggerIndex) return this to emptyList()
    val (c, err) = commit()
    if (err.isNotEmpty()) return this to err
    val t = c.triggers.getOrNull(i) ?: return this to emptyList()
    return c.loadTrigger(t).copy(triggerIndex = i) to emptyList()
}

/** Перейти к правке действия [i]. */
internal fun RuleForm.selectAction(i: Int): Pair<RuleForm, List<String>> {
    if (i == actionIndex) return this to emptyList()
    val (c, err) = commit()
    if (err.isNotEmpty()) return this to err
    val a = c.actions.getOrNull(i) ?: return this to emptyList()
    return c.loadAction(a).copy(actionIndex = i) to emptyList()
}

/** Добавить триггер (по умолчанию — ежедневно в 08:00) и открыть его. */
internal fun RuleForm.addTrigger(t: Trigger = Trigger.Event(SystemEvent.TIME, "08:00")): Pair<RuleForm, List<String>> {
    val (c, err) = commit()
    if (err.isNotEmpty()) return this to err
    val list = c.triggers + t
    return c.copy(triggers = list).loadTrigger(t).copy(triggerIndex = list.lastIndex) to emptyList()
}

/** Добавить действие (по умолчанию — уведомление) и открыть его. */
internal fun RuleForm.addAction(a: Action = Action.Notify("")): Pair<RuleForm, List<String>> {
    if (actionCount >= RuleValidator.MAX_ACTIONS) return this to listOf("Действия: не больше ${RuleValidator.MAX_ACTIONS}")
    val (c, err) = commit()
    if (err.isNotEmpty()) return this to err
    val list = c.actions + a
    return c.copy(actions = list).loadAction(a).copy(actionIndex = list.lastIndex) to emptyList()
}

/** Удалить триггер [i]; последний не удаляется. Открытым остаётся соседний. */
internal fun RuleForm.removeTrigger(i: Int): RuleForm {
    if (triggers.size <= 1 || i !in triggers.indices) return this
    if (i != triggerIndex) {
        return copy(triggers = triggers.filterIndexed { j, _ -> j != i }, triggerIndex = if (i < triggerIndex) triggerIndex - 1 else triggerIndex)
    }
    val list = triggers.filterIndexed { j, _ -> j != i }
    val next = (i - 1).coerceAtLeast(0)
    return copy(triggers = list).loadTrigger(list[next]).copy(triggerIndex = next)
}

/** Удалить действие [i]; последнее не удаляется. */
internal fun RuleForm.removeAction(i: Int): RuleForm {
    if (actions.size <= 1 || i !in actions.indices) return this
    if (i != actionIndex) {
        return copy(actions = actions.filterIndexed { j, _ -> j != i }, actionIndex = if (i < actionIndex) actionIndex - 1 else actionIndex)
    }
    val list = actions.filterIndexed { j, _ -> j != i }
    val next = (i - 1).coerceAtLeast(0)
    return copy(actions = list).loadAction(list[next]).copy(actionIndex = next)
}

/** Собрать правило из формы. Возвращает правило или список ошибок. */
internal fun RuleForm.build(): Pair<Rule?, List<String>> {
    val err = ArrayList<String>()
    if (name.isBlank()) err += "Имя: не задано"
    val trigger = buildTrigger(err)
    val action = buildAction(err)
    val cd = cooldownMs.trim().toLongOrNull()
    if (cd == null) err += "Пауза (мс): целое число"
    if (trigger == null || action == null || cd == null) return null to err
    val rule = Rule(
        id = id ?: "r${System.currentTimeMillis()}",
        name = name.trim(),
        enabled = enabled,
        triggers = triggers.replaceSlot(triggerIndex, trigger),
        conditions = keepConditions,
        actions = actions.replaceSlot(actionIndex, action),
        cooldownMs = cd,
        maxPerHour = maxPerHour,
        hysteresis = keepHysteresis
    )
    err += RuleValidator.validate(rule)
    return (if (err.isEmpty()) rule else null) to err
}

/** Плоские поля триггера из [t]. */
internal fun RuleForm.loadTrigger(t: Trigger): RuleForm = when (t) {
    is Trigger.Change -> copy(
        triggerKind = TriggerKind.CHANGE, signal = t.signal,
        changeTo = fmt(t.to), changeFrom = t.from?.let(::fmt) ?: ""
    )
    is Trigger.Threshold -> copy(
        triggerKind = TriggerKind.THRESHOLD, signal = t.signal, op = t.op, value = fmt(t.value),
        hysteresis = fmt(t.hysteresis), debounceMs = t.debounceMs.toString()
    )
    is Trigger.Event -> copy(
        triggerKind = TriggerKind.EVENT, event = t.kind, eventArg = t.arg ?: "",
        everyMinute = t.kind == SystemEvent.TIME && t.arg == null
    )
}

/** Плоские поля действия из [a]. */
internal fun RuleForm.loadAction(a: Action): RuleForm = when (a) {
    is Action.Notify -> copy(actionKind = ActionKind.NOTIFY, notifyText = a.text)
    is Action.LaunchApp -> copy(actionKind = ActionKind.LAUNCH, pkgs = a.packages)
    is Action.Media -> copy(actionKind = ActionKind.MEDIA, media = a.command)
    is Action.Feature -> copy(
        actionKind = ActionKind.FEATURE,
        featureId = a.feature,
        featureValue = ScenarioFeatures.byId(a.feature)?.let { f2 ->
            if (ScenarioFeatures.accepts(f2, a.value)) a.value else f2.values.first().value
        } ?: a.value,
        featureDurationMs = a.durationMs,
        featureOffTemp = offTempOf(a.feature, a.until) ?: "",
        keepUntil = a.until?.takeIf { offTempOf(a.feature, it) == null }
    )
    is Action.Capability -> copy(actionKind = ActionKind.CAPABILITY, capId = a.id, capOn = a.on)
    is Action.Assistant -> copy(actionKind = ActionKind.ASSISTANT)
    is Action.SearchYandexMusic -> copy(actionKind = ActionKind.MUSIC_SEARCH)
    is Action.Wait -> copy(actionKind = ActionKind.WAIT, waitSec = fmt(a.ms / 1000.0))
    is Action.SetSignal -> copy(actionKind = ActionKind.SIGNAL, keepSignalAction = a)
}

/**
 * Форма для существующего правила, в том числе встроенного сценария с несколькими
 * триггерами/действиями, паузами и записью сигнала: редактируется первый триггер и первое
 * действие, остальные — выбором в списке формы. Условия и гистерезис сохраняются как есть.
 */
internal fun Rule.toForm(): RuleForm {
    var f = RuleForm(
        id = id, name = name, enabled = enabled, cooldownMs = cooldownMs.toString(),
        keepConditions = conditions, keepHysteresis = hysteresis, maxPerHour = maxPerHour,
        triggers = triggers, actions = actions
    )
    triggers.firstOrNull()?.let { f = f.loadTrigger(it) }
    actions.firstOrNull()?.let { f = f.loadAction(it) }
    return f
}

/**
 * Сдвиг времени «ЧЧ:ММ» на [deltaMin] минут по кругу суток (кнопки ±1 ч/±10 мин в редакторе).
 * Пустое или неверное время считается 08:00.
 */
internal fun shiftTime(arg: String, deltaMin: Int): String {
    val base = arg.trim().takeIf { TIME_RE.matches(it) } ?: "08:00"
    val total = base.substring(0, 2).toInt() * 60 + base.substring(3, 5).toInt()
    val m = Math.floorMod(total + deltaMin, 24 * 60)
    return String.format(java.util.Locale.ROOT, "%02d:%02d", m / 60, m % 60)
}

/** Подпись варианта длительности: 0 → «Бессрочно», 10 мин → «10 минут». */
internal fun durationChoiceTitle(ms: Long): String = when {
    ms <= 0 -> "Бессрочно"
    ms % 60_000L == 0L -> "${ms / 60_000L} минут"
    else -> "${fmt(ms / 1000.0)} с"
}

/** Время из часа и минуты: 7, 5 → «07:05». */
internal fun timeOf(hour: Int, minute: Int): String = String.format(java.util.Locale.ROOT, "%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))

/**
 * Значения сухого прогона для показа: каждый сигнал каталога один раз, только с данными.
 * Карта движка содержит и ключи, и сырые propId — их не выводим «неизвестными сигналами».
 */
internal fun dryRunShown(values: Map<String, Double>): List<Pair<SignalSpec, Double>> =
    SignalCatalog.ALL.mapNotNull { s ->
        (values[s.key] ?: values[s.id])?.takeIf { !it.isNaN() }?.let { s to it }
    }

/**
 * Сигналы триггеров и условий правила, по которым сейчас нет данных (ключи каталога).
 * Отсутствующий сигнал делает сравнение ложным, а порог/изменение — немым: это частая
 * причина «правило не срабатывает» (датчик массы сиденья, статус A/C до первого кадра).
 */
internal fun missingSignals(rule: Rule, values: Map<String, Double>): List<String> =
    (rule.triggers.mapNotNull { it.signalKey } + rule.conditions.flatMap { it.signals() })
        .map { (SignalCatalog.byKey(it) ?: SignalCatalog.byId(it))?.key ?: it }
        .distinct()
        .filter { readSignal(values, it)?.takeIf { v -> !v.isNaN() } == null }

/**
 * Строка статуса на карточке правила: последнее срабатывание в работающем рантайме.
 * Неудача показывает первую причину (ошибка, «не выполнено», лимит).
 */
internal fun activityText(
    e: com.evolute.evodeck.scenario.RuleActivity.Entry?,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    nowMs: Long = System.currentTimeMillis()
): String {
    // С 1.80 записи сохраняются в файл профиля и переживают перезапуск/ребут.
    if (e == null) return "Ещё не срабатывало — нажмите «Проверить», чтобы увидеть условия и запустить"
    val instant = java.time.Instant.ofEpochMilli(e.atMs).atZone(zone)
    val time = instant.toLocalTime().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
    val today = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val at = if (instant.toLocalDate() == today) "в $time"
    else instant.toLocalDate().format(java.time.format.DateTimeFormatter.ofPattern("dd.MM")) + " в $time"
    val head = if (e.manual) "Запущено вручную $at" else "Сработало $at"
    if (e.ok) return "$head — выполнено действий: ${e.lines.size}"
    val why = e.lines.firstOrNull { line ->
        listOf(" ошибка ", " не выполнено", "лимит ", " запрещено").any { line.contains(it) }
    } ?: e.lines.firstOrNull().orEmpty()
    return "$head — не выполнено: $why"
}

/** Состояние триггера/условия на кнопке «Проверить» — по-русски. */
internal fun checkStateText(s: com.evolute.evodeck.scenario.CheckState): String = when (s) {
    com.evolute.evodeck.scenario.CheckState.OK -> "выполнено сейчас"
    com.evolute.evodeck.scenario.CheckState.NO -> "не выполнено сейчас"
    com.evolute.evodeck.scenario.CheckState.NO_DATA -> "нет данных по сигналу"
    com.evolute.evodeck.scenario.CheckState.WAIT -> "ждёт события/перехода"
}

/** Условие правила по-русски: «Температура в салоне < 18 °C», «селектор в P», «время 06:30–08:00». */
internal fun conditionText(c: Condition): String = com.evolute.evodeck.scenario.ScenarioLabels.conditionText(c)

/**
 * Что именно сделает ручной запуск в машине (для подтверждения): функции авто, которые
 * двигают узлы или меняют климат. Пусто — правило безопасно (уведомление, приложение, медиа).
 */
internal fun carActionsForConfirm(rule: Rule): List<String> =
    rule.actions.filterIsInstance<Action.Feature>().map {
        com.evolute.evodeck.scenario.ScenarioLabels.featureActionText(it)
    }

/** Число без лишних нулей: 17 → «17», 17.5 → «17.5». */
internal fun fmt(d: Double): String =
    if (d == Math.floor(d) && Math.abs(d) < 1e12) d.toLong().toString() else d.toString()
