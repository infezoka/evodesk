package com.evolute.evodeck.scenario

import java.time.LocalTime

/** Состояние триггера/условия на кнопке «Проверить». */
enum class CheckState {
    /** Выполнено сейчас (условие истинно / порог пройден). */
    OK,
    /** Не выполнено сейчас. */
    NO,
    /** По сигналу нет данных (поток не идёт, датчик молчит) — сравнение ложно. */
    NO_DATA,
    /** Событие или переход: «сейчас» не проверяется, только ждётся. */
    WAIT
}

/** Триггер правила и его состояние на текущих данных; [value] — текущее значение сигнала. */
data class TriggerCheck(val trigger: Trigger, val state: CheckState, val value: Double?)

/** Условие правила (лист дерева или Any/Not целиком) и его состояние; [value] — значение сигнала. */
data class ConditionCheck(val condition: Condition, val state: CheckState, val value: Double?)

/** Диагностика правила: что сейчас мешает срабатыванию. */
data class RuleCheck(
    val triggers: List<TriggerCheck>,
    val conditions: List<ConditionCheck>,
    /** Все условия правила истинны прямо сейчас (пустой список — истина). */
    val conditionsOk: Boolean
)

/** Результат одного шага ручного запуска. */
data class StepResult(
    val index: Int,
    val action: Action,
    val ok: Boolean,
    /** Пояснение исполнителя или причина отказа (по-русски). */
    val detail: String,
    val durationMs: Long
)

/**
 * Кнопка «Проверить» в редакторе сценариев (чистая логика, JVM-тесты).
 *
 * Пользователь жаловался «сценарии не запускаются» и не видел почему: карточка писала только
 * «Ещё не срабатывало». Теперь можно (1) увидеть, какие триггеры/условия выполнены на текущих
 * данных машины ([inspect]) и (2) реально выполнить действия правила прямо сейчас тем же
 * исполнителем, что и рантайм ([runActions]), с результатом по каждому шагу.
 */
object ScenarioCheck {

    /** Пауза в ручном запуске не дольше этого (валидатор и так ограничивает 60 с). */
    const val MAX_MANUAL_WAIT_MS = RuleValidator.MAX_WAIT_MS

    fun inspect(rule: Rule, values: Map<String, Double>, time: LocalTime = LocalTime.now()): RuleCheck {
        val triggers = rule.triggers.map { t ->
            when (t) {
                is Trigger.Event -> TriggerCheck(t, CheckState.WAIT, null)
                is Trigger.Change -> {
                    val v = value(values, t.signal)
                    TriggerCheck(t, if (v == null) CheckState.NO_DATA else CheckState.WAIT, v)
                }
                is Trigger.Threshold -> {
                    val v = value(values, t.signal)
                    val st = when {
                        v == null -> CheckState.NO_DATA
                        t.op.test(v, t.value) -> CheckState.OK
                        else -> CheckState.NO
                    }
                    TriggerCheck(t, st, v)
                }
            }
        }
        val leaves = rule.conditions.flatMap(::flatten)
        val evaluator = ConditionEvaluator(rule.hysteresis)
        val conditions = leaves.map { c ->
            val signals = c.signals()
            val v = (c as? Condition.Compare)?.let { value(values, it.signal) }
                ?: (c as? Condition.Signal)?.let { value(values, it.id) }
                ?: (c as? Condition.GearP)?.let { value(values, SignalCatalog.GEAR_SELECTOR_ID) }
            val noData = signals.isNotEmpty() && signals.all { value(values, it) == null }
            val ok = runCatching { evaluator.eval(c, values, time) }.getOrDefault(false)
            val st = when {
                ok -> CheckState.OK
                noData -> CheckState.NO_DATA
                else -> CheckState.NO
            }
            ConditionCheck(c, st, v)
        }
        val all = runCatching {
            ConditionEvaluator(rule.hysteresis).eval(Condition.All(rule.conditions), values, time)
        }.getOrDefault(false)
        return RuleCheck(triggers, conditions, all)
    }

    /**
     * Реально выполнить действия правила по порядку через [sink] (на машине —
     * `AndroidActionSink`: те же проверки «непроверенные команды»/«владелец климата», что и
     * у рантайма). Ошибка одного шага не прерывает остальные — пользователь видит все причины.
     * [onStep] вызывается после каждого шага (живой прогресс в диалоге).
     */
    fun runActions(
        rule: Rule,
        sink: ActionSink,
        onStep: (StepResult) -> Unit = {},
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        clock: () -> Long = System::currentTimeMillis
    ): List<StepResult> {
        val out = ArrayList<StepResult>(rule.actions.size)
        rule.actions.forEachIndexed { i, a ->
            val t0 = clock()
            val r = when (a) {
                is Action.Wait -> {
                    val ms = a.ms.coerceIn(0L, MAX_MANUAL_WAIT_MS)
                    runCatching { sleep(ms) }
                    StepResult(i, a, true, "пауза $ms мс", clock() - t0)
                }
                is Action.SetSignal -> StepResult(i, a, false, "запись сигналов запрещена каталогом", clock() - t0)
                else -> {
                    val res = runCatching { sink.execute(rule.id, a) }
                    val detail = runCatching { sink.lastDetail() }.getOrNull()
                    res.fold(
                        onSuccess = { ok ->
                            StepResult(i, a, ok, detail ?: if (ok) "выполнено" else "не выполнено", clock() - t0)
                        },
                        onFailure = { e ->
                            StepResult(i, a, false, "ошибка: ${e.message ?: e.javaClass.simpleName}", clock() - t0)
                        }
                    )
                }
            }
            out += r
            runCatching { onStep(r) }
        }
        return out
    }

    /** Запись для карточки/файла: строки в формате движка (`Action(...)` + пояснение). */
    internal fun toEntry(steps: List<StepResult>, atMs: Long): RuleActivity.Entry =
        RuleActivity.Entry(
            atMs = atMs,
            ok = steps.isNotEmpty() && steps.all { it.ok },
            lines = steps.map { s ->
                s.action.describe() + (if (s.ok) " — ${s.detail}" else " не выполнено — ${s.detail}")
            },
            manual = true
        )

    /** Условия-«И» раскрываются до листьев, Any/Not показываются целиком. */
    private fun flatten(c: Condition): List<Condition> =
        if (c is Condition.All) c.items.flatMap(::flatten) else listOf(c)

    private fun value(values: Map<String, Double>, signal: String): Double? =
        readSignal(values, signal)?.takeIf { !it.isNaN() }
}
