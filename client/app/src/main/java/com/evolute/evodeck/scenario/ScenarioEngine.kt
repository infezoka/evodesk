package com.evolute.evodeck.scenario

import java.time.LocalTime

/** Состояние правила в движке. */
enum class RuleState {
    /** Готово к срабатыванию. */
    ARMED,
    /** Сработало, действия выполняются (в т.ч. ожидание Wait). */
    FIRED,
    /** Пауза после выполнения действий. */
    COOLDOWN,
    /** Выключено пользователем или отклонено валидацией/детектором циклов. */
    DISABLED
}

/**
 * Движок сценариев без Android-зависимостей.
 *
 * Обвязка вызывает [tick] на каждое обновление сигналов (или по таймеру) с монотонным
 * временем (например, SystemClock.elapsedRealtime) и локальным временем суток для
 * условий [Condition.TimeRange]. Время, идущее назад, не учитывается.
 * Действия исполняет [sink]; Wait откладывает остаток последовательности до следующих тиков.
 *
 * Триггер, сработавший во время COOLDOWN или при ложных условиях, «расходуется» —
 * пропущенные фронты не копятся и не выстреливают позже.
 *
 * Дерево условий считается [ConditionEvaluator] с гистерезисом правила; сигналы можно
 * адресовать коротким ключом каталога или сырым propId из `VehicleGateway.state.raw`.
 */
class ScenarioEngine(
    private val sink: ActionSink = ActionSink.DRY_RUN,
    private val maxActionsPerMinute: Int = 30
) {
    private class Slot(val rule: Rule, val triggers: List<TriggerState>) {
        var state = if (rule.enabled) RuleState.ARMED else RuleState.DISABLED
        var cooldownFrom = 0L
        val fires = ArrayDeque<Long>()
        var pending: List<Action> = emptyList()
        var resumeAt = 0L
        val evaluator = ConditionEvaluator(rule.hysteresis)
        /** Сигналы, которые правило записало последним выполнением (анти-самозапуск). */
        val writes: Set<String> = LoopGuard.writes(rule)
        var suppressUntil = 0L
    }

    private var slots: List<Slot> = emptyList()
    private var prev: Map<String, Double> = emptyMap()
    private val actionTimes = ArrayDeque<Long>()
    private var lastNow = Long.MIN_VALUE

    /** Пропущенные действия и причины за последний [tick]. */
    var lastSkipped: List<String> = emptyList()
        private set

    /**
     * Загрузить правила. Невалидные, дубликаты id и участники циклов отключаются.
     * Состояние сохраняется для правил, определение которых не изменилось.
     * @return id отклонённых правил → причины.
     */
    fun setRules(rules: List<Rule>): Map<String, List<String>> {
        val rejected = LinkedHashMap<String, MutableList<String>>()
        rules.groupBy { it.id }.filterValues { it.size > 1 }.keys
            .forEach { rejected.getOrPut(it) { ArrayList() } += "дубликат id" }
        rules.forEach { r ->
            RuleValidator.validate(r).takeIf { it.isNotEmpty() }
                ?.let { rejected.getOrPut(r.id) { ArrayList() } += it }
        }
        CycleDetector.findCycles(rules).forEach { rejected.getOrPut(it) { ArrayList() } += "цикл «запись сигнала → триггер»" }

        val old = slots.associateBy { it.rule }
        slots = rules.map { r ->
            old[r]?.takeIf { r.id !in rejected && it.state != RuleState.DISABLED } ?: Slot(r, r.triggers.map(::TriggerState)).also {
                if (r.id in rejected) it.state = RuleState.DISABLED
            }
        }
        return rejected
    }

    /** Текущее состояние правила или null, если такого нет. */
    fun state(ruleId: String): RuleState? = slots.firstOrNull { it.rule.id == ruleId }?.state

    /**
     * Один шаг движка.
     * @param signalValues значения по ключам [SignalCatalog] и/или сырым propId; неизвестные ключи и NaN игнорируются.
     * @param events системные события, произошедшие с прошлого тика.
     * @param time локальное время суток для условий [Condition.TimeRange].
     * @return описания выполненных действий вида `ruleId: Action(...)`.
     */
    fun tick(
        nowMs: Long,
        signalValues: Map<String, Double>,
        events: List<EngineEvent> = emptyList(),
        time: LocalTime = LocalTime.now()
    ): List<String> {
        val now = maxOf(nowMs, lastNow)
        lastNow = now
        val cur = signalValues.filter { (k, v) -> SignalCatalog.known(k) && !v.isNaN() }
        val done = ArrayList<String>()
        val skipped = ArrayList<String>()

        for (s in slots) {
            if (s.state == RuleState.DISABLED) continue
            if (s.state == RuleState.FIRED && now >= s.resumeAt) {
                run(s, now, done, skipped)
            }
            if (s.state == RuleState.COOLDOWN && now - s.cooldownFrom >= s.rule.cooldownMs) {
                s.state = RuleState.ARMED
            }
            // Триггеры обновляются всегда, чтобы не терять историю значений.
            val fired = s.triggers.filter { it.update(now, prev, cur, events) }
            if (fired.isEmpty()) continue
            // Анти-самозапуск: сигнал, который правило только что записало, не будит его же.
            if (now < s.suppressUntil && fired.any { LoopGuard.suppress(s.writes, it.trigger) }) {
                skipped += "${s.rule.id}: само-запись сигнала, пропуск в cooldown"
                continue
            }
            when {
                s.state != RuleState.ARMED -> skipped += "${s.rule.id}: ${s.state}"
                !s.evaluator.eval(Condition.All(s.rule.conditions), cur, time) -> Unit
                !hourBudget(s, now) -> skipped += "${s.rule.id}: лимит ${s.rule.maxPerHour}/ч"
                else -> {
                    s.fires.addLast(now)
                    s.state = RuleState.FIRED
                    s.pending = s.rule.actions
                    s.resumeAt = now
                    run(s, now, done, skipped)
                }
            }
        }
        prev = cur
        lastSkipped = skipped
        return done
    }

    private fun hourBudget(s: Slot, now: Long): Boolean {
        while (s.fires.isNotEmpty() && now - s.fires.first() >= HOUR_MS) s.fires.removeFirst()
        return s.rule.maxPerHour == 0 || s.fires.size < s.rule.maxPerHour
    }

    /** Выполнять действия до первого Wait; по завершении перейти в COOLDOWN. */
    private fun run(s: Slot, now: Long, done: MutableList<String>, skipped: MutableList<String>) {
        val id = s.rule.id
        while (s.pending.isNotEmpty()) {
            val a = s.pending.first()
            s.pending = s.pending.drop(1)
            if (a is Action.Wait) {
                s.resumeAt = now + a.ms
                if (a.ms > 0) return else continue
            }
            if (!globalBudget(now)) {
                skipped += "$id: глобальный лимит $maxActionsPerMinute/мин, последовательность прервана"
                s.pending = emptyList()
                break
            }
            if (a is Action.SetSignal) {
                val spec = SignalCatalog.byKey(a.signal) ?: SignalCatalog.byId(a.signal)
                if (spec == null || !spec.writable || !spec.accepts(a.value)) {
                    skipped += "$id: ${a.describe()} запрещено"
                    continue
                }
            }
            actionTimes.addLast(now)
            val ok = runCatching { sink.execute(id, a) }
                .getOrElse { skipped += "$id: ${a.describe()} ошибка ${it.message}"; null }
            when (ok) {
                true -> done += "$id: ${a.describe()}"
                // Причина из исполнителя — на карточку правила и в журнал, а не только «не выполнено».
                false -> skipped += "$id: ${a.describe()} не выполнено" +
                    (runCatching { sink.lastDetail() }.getOrNull()?.let { " — $it" } ?: "")
                null -> Unit
            }
        }
        s.state = RuleState.COOLDOWN
        s.cooldownFrom = now
        s.suppressUntil = now + s.rule.cooldownMs
    }

    private fun globalBudget(now: Long): Boolean {
        while (actionTimes.isNotEmpty() && now - actionTimes.first() >= MINUTE_MS) actionTimes.removeFirst()
        return actionTimes.size < maxActionsPerMinute
    }

    private companion object {
        const val MINUTE_MS = 60_000L
        const val HOUR_MS = 3_600_000L
    }
}
