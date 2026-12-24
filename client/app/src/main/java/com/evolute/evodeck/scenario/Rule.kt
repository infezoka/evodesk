package com.evolute.evodeck.scenario

/**
 * Правило сценария.
 *
 * Срабатывает, когда сработал любой из [triggers] и истинно дерево [conditions].
 * После срабатывания правило находится в COOLDOWN [cooldownMs] мс
 * и срабатывает не чаще [maxPerHour] раз за скользящий час (0 — без лимита).
 *
 * [hysteresis] — полоса гистерезиса для температурных сравнений в условиях:
 * сравнение, ставшее истинным, остаётся истинным, пока температура не выйдет
 * из полосы `значение ± hysteresis`.
 */
data class Rule(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val triggers: List<Trigger>,
    val conditions: List<Condition> = emptyList(),
    val actions: List<Action>,
    val cooldownMs: Long = 5_000L,
    val maxPerHour: Int = 20,
    val hysteresis: Double = 0.0
) {
    /** То же, что [cooldownMs], в секундах — так поле пишется в JSON v2 и правится в UI. */
    val cooldownSec: Double get() = cooldownMs / 1000.0
}

/** Проверка правила против белого списка и разумных пределов. */
object RuleValidator {

    const val MAX_WAIT_MS = 60_000L
    const val MAX_ACTIONS = 16
    const val MAX_HYSTERESIS = 10.0

    /** Самое долгое «включить на время» (действие функции авто). */
    const val MAX_DURATION_MS = 120 * 60_000L

    /** Сколько приложений можно открыть одним шагом. */
    const val MAX_APPS = 8
    private val PKG = Regex("^[a-zA-Z][\\w]*(\\.[a-zA-Z][\\w]*)+$")
    private val ID = Regex("^[\\w.-]{1,64}$")

    /** Список ошибок; пустой список — правило корректно. */
    fun validate(rule: Rule): List<String> {
        val e = ArrayList<String>()
        if (!ID.matches(rule.id)) e += "идентификатор: недопустимый '${rule.id}'"
        if (rule.triggers.isEmpty()) e += "триггеры: не заданы"
        if (rule.actions.isEmpty()) e += "действия: не заданы"
        if (rule.actions.size > MAX_ACTIONS) e += "действия: больше $MAX_ACTIONS"
        if (rule.cooldownMs < 0) e += "пауза после срабатывания: не может быть меньше 0"
        if (rule.maxPerHour < 0) e += "лимит в час: не может быть меньше 0"
        if (rule.hysteresis < 0 || rule.hysteresis.isNaN() || rule.hysteresis > MAX_HYSTERESIS) {
            e += "гистерезис: 0…$MAX_HYSTERESIS"
        }
        rule.triggers.forEach { t ->
            t.signalKey?.let { if (!SignalCatalog.known(it)) e += "триггер: неизвестный сигнал '$it'" }
            if (t is Trigger.Threshold) {
                if (t.hysteresis < 0) e += "триггер: гистерезис меньше 0"
                if (t.debounceMs < 0) e += "триггер: задержка меньше 0"
            }
        }
        rule.conditions.flatMap { it.signals() }.forEach {
            if (!SignalCatalog.known(it)) e += "условие: неизвестный сигнал '$it'"
        }
        rule.actions.forEach { a -> validateAction(a)?.let { e += it } }
        val talk = rule.actions.filter { it is Action.Assistant || it is Action.SearchYandexMusic }
        if (talk.size != talk.distinct().size) e += "действия: помощник или поиск музыки указан дважды"
        if (talk.distinct().size > 1) e += "действия: помощник и поиск музыки в одном правиле перекроют друг друга — оставьте одно"
        rule.actions.filterIsInstance<Action.Feature>().filter { fightsWithRule(it, rule) }.forEach {
            e += "функция: «${ScenarioFeatures.byId(it.feature)?.title}» выключалась бы, пока условие правила ещё " +
                "выполнено, и включалась снова — разведите значения"
        }
        return e
    }

    /**
     * Выключение по [Action.Feature.until] наступает, когда условия правила ещё истинны: функция
     * включалась бы и выключалась по кругу. Проверяется только пара «один и тот же сигнал».
     */
    private fun fightsWithRule(a: Action.Feature, rule: Rule): Boolean {
        val u = a.until as? Condition.Signal ?: return false
        val same = rule.conditions.flatMap { it.signals() }
        val key = SignalCatalog.tokens(u.id)
        if (same.isEmpty() || same.any { s -> SignalCatalog.tokens(s).none { it in key } }) return false
        return Condition.All(rule.conditions).eval(key.associateWith { u.value })
    }

    private fun validateAction(a: Action): String? = when (a) {
        is Action.SetSignal -> {
            val spec = SignalCatalog.byKey(a.signal)
            when {
                spec == null -> "запись сигнала: неизвестный сигнал '${a.signal}'"
                !spec.writable -> "запись сигнала: '${a.signal}' только для чтения"
                !spec.accepts(a.value) -> "запись сигнала: значение ${a.value} вне диапазона '${a.signal}'"
                else -> null
            }
        }
        is Action.LaunchApp -> when {
            a.packages.isEmpty() -> "приложения: выберите приложение"
            a.packages.size > MAX_APPS -> "приложения: больше $MAX_APPS приложений"
            a.packages.distinct().size != a.packages.size -> "приложения: повтор пакета"
            else -> a.packages.firstOrNull { !PKG.matches(it) }?.let { "приложения: пакет '$it'" }
        }
        is Action.Notify -> if (a.text.isBlank() || a.text.length > 200) "уведомление: текст 1..200" else null
        is Action.Capability -> if (ID.matches(a.id)) null else "функция EvoDeck: недопустимый идентификатор '${a.id}'"
        is Action.Feature -> {
            val f = ScenarioFeatures.byId(a.feature)
            when {
                f == null -> "функция: неизвестная функция '${a.feature}'"
                !ScenarioFeatures.accepts(f, a.value) -> "функция: значение ${a.value} недопустимо для '${a.feature}'"
                a.durationMs < 0 || a.durationMs > MAX_DURATION_MS ->
                    "функция: длительность 0…${MAX_DURATION_MS / 60_000} мин"
                a.durationMs > 0 && ScenarioFeatures.revertValue(f, a.value) == null ->
                    "функция: «${f.title}» нельзя включить на время — нет значения «выкл» для возврата"
                a.until != null && ScenarioFeatures.revertValue(f, a.value) == null ->
                    "функция: «${f.title}» нельзя выключить по условию — нет значения «выкл»"
                a.until != null && (a.until.signals().isEmpty() || a.until.signals().any { !SignalCatalog.known(it) }) ->
                    "функция: условие выключения — неизвестный сигнал"
                else -> null
            }
        }
        is Action.Media, is Action.Assistant, is Action.SearchYandexMusic -> null
        is Action.Wait -> if (a.ms in 0..MAX_WAIT_MS) null else "пауза: 0…$MAX_WAIT_MS мс"
    }
}
