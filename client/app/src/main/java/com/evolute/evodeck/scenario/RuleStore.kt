package com.evolute.evodeck.scenario

/**
 * Сериализация правил в JSON и обратно.
 *
 * Формат: `{"schemaVersion":2,"rules":[...]}`; у полиморфных элементов поле `type`.
 * Версия 2 добавила `hysteresis`, `cooldownSec` и условия `signal`/`timeRange`/`gearP`.
 * Опциональное `durationSec` у действия `feature` («включить на время») версию не меняет:
 * без поля — бессрочно, старые сборки поле игнорируют. Так же с `until` («выключить, когда…»,
 * обычное условие): старая сборка включит функцию и не выключит, как раньше.
 * Файлы версии 1 читаются: `cooldownMs` берётся как есть, `hysteresis` = 0.
 * Чтение файла с schemaVersion новее [SCHEMA_VERSION] запрещено, чтобы не потерять данные.
 * Запись на диск — задача обвязки.
 */
object RuleStore {

    const val SCHEMA_VERSION = 2

    fun encode(rules: List<Rule>): String = MiniJson.write(
        linkedMapOf("schemaVersion" to SCHEMA_VERSION, "rules" to rules.map(::ruleToMap))
    )

    /** Разбирает документ; при любой ошибке бросает IllegalArgumentException. */
    fun decode(json: String): List<Rule> {
        val root = MiniJson.parse(json).asObj("root")
        val ver = root.num("schemaVersion").toInt()
        require(ver in 1..SCHEMA_VERSION) { "schemaVersion $ver не поддерживается" }
        return root.list("rules").map { ruleFromMap(it.asObj("rule"), ver) }
    }

    /** Результат поэлементного разбора: валидные правила и ошибки отброшенных элементов. */
    data class Decoded(val rules: List<Rule>, val errors: List<String>)

    /**
     * Как [decode], но битое правило не обнуляет остальные: оно пропускается,
     * причина — в [Decoded.errors]. Ошибки корня (не JSON, нет `rules`,
     * schemaVersion новее/старее поддерживаемой) по-прежнему бросают
     * IllegalArgumentException — молча прочитать «пустой» новый файл нельзя.
     */
    fun decodeLenient(json: String): Decoded {
        val root = MiniJson.parse(json).asObj("root")
        val ver = root.num("schemaVersion").toInt()
        require(ver in 1..SCHEMA_VERSION) { "schemaVersion $ver не поддерживается" }
        val rules = ArrayList<Rule>()
        val errors = ArrayList<String>()
        root.list("rules").forEachIndexed { i, item ->
            runCatching { ruleFromMap(item.asObj("rule"), ver) }
                .onSuccess { rules += it }
                .onFailure { e ->
                    val id = (item as? Map<*, *>)?.get("id") as? String
                    errors += "правило #$i${id?.let { " ($it)" } ?: ""}: ${e.message ?: e}"
                }
        }
        return Decoded(rules, errors)
    }

    // --- запись ---

    private fun ruleToMap(r: Rule): Map<String, Any?> = linkedMapOf(
        "id" to r.id, "name" to r.name, "enabled" to r.enabled,
        "triggers" to r.triggers.map(::triggerToMap),
        "conditions" to r.conditions.map(::conditionToMap),
        "actions" to r.actions.map(::actionToMap),
        "cooldownSec" to roundSec(r.cooldownMs),
        "maxPerHour" to r.maxPerHour,
        "hysteresis" to r.hysteresis
    )

    private fun triggerToMap(t: Trigger): Map<String, Any?> = when (t) {
        is Trigger.Change -> linkedMapOf<String, Any?>("type" to "change", "signal" to t.signal, "to" to t.to)
            .also { m -> t.from?.let { m["from"] = it } }
        is Trigger.Threshold -> linkedMapOf(
            "type" to "threshold", "signal" to t.signal, "op" to t.op.name, "value" to t.value,
            "hysteresis" to t.hysteresis, "debounceMs" to t.debounceMs
        )
        is Trigger.Event -> linkedMapOf<String, Any?>("type" to "event", "kind" to t.kind.name)
            .also { m -> t.arg?.let { m["arg"] = it } }
    }

    internal fun conditionToMap(c: Condition): Map<String, Any?> = when (c) {
        is Condition.All -> linkedMapOf("type" to "all", "items" to c.items.map(::conditionToMap))
        is Condition.Any -> linkedMapOf("type" to "any", "items" to c.items.map(::conditionToMap))
        is Condition.Not -> linkedMapOf("type" to "not", "item" to conditionToMap(c.item))
        is Condition.Compare -> linkedMapOf(
            "type" to "cmp", "signal" to c.signal, "op" to c.op.name, "value" to c.value
        )
        is Condition.Signal -> linkedMapOf(
            "type" to "signal", "id" to c.id, "op" to c.op.name, "value" to c.value
        )
        is Condition.TimeRange -> linkedMapOf(
            "type" to "timeRange", "from" to c.from, "to" to c.to
        )
        // parkValue раньше не писался: нестандартное значение «P» терялось при пересохранении.
        is Condition.GearP -> linkedMapOf("type" to "gearP", "parkValue" to c.parkValue)
    }

    private fun actionToMap(a: Action): Map<String, Any?> = when (a) {
        is Action.SetSignal -> linkedMapOf("type" to "setSignal", "signal" to a.signal, "value" to a.value)
        is Action.LaunchApp -> linkedMapOf("type" to "launchApps", "pkgs" to a.packages)
        is Action.Media -> linkedMapOf("type" to "media", "command" to a.command.name)
        is Action.Notify -> linkedMapOf("type" to "notify", "text" to a.text)
        is Action.Capability -> linkedMapOf("type" to "capability", "id" to a.id, "on" to a.on)
        // durationSec — опционально (с 1.81): пишется только для «на время», старые файлы без него.
        is Action.Feature -> linkedMapOf<String, Any?>("type" to "feature", "feature" to a.feature, "value" to a.value)
            .also { m ->
                if (a.durationMs > 0) m["durationSec"] = roundSec(a.durationMs)
                a.until?.let { m["until"] = conditionToMap(it) }
            }
        is Action.Assistant -> linkedMapOf("type" to "assistant")
        is Action.SearchYandexMusic -> linkedMapOf("type" to "searchYandexMusic")
        is Action.Wait -> linkedMapOf("type" to "wait", "ms" to a.ms)
    }

    // --- чтение ---

    private fun ruleFromMap(m: Map<String, Any?>, ver: Int) = Rule(
        id = m.str("id"),
        name = m.optStr("name") ?: m.str("id"),
        enabled = m.optBool("enabled") ?: true,
        triggers = m.list("triggers").map { triggerFromMap(it.asObj("trigger")) },
        conditions = m.optList("conditions").map { conditionFromMap(it.asObj("condition")) },
        actions = m.list("actions").map { actionFromMap(it.asObj("action")) },
        cooldownMs = cooldownMs(m, ver),
        maxPerHour = m.optNum("maxPerHour")?.toInt() ?: 20,
        // В версии 1 поля не было; в версии 2 допускаем и старое имя cooldownMs.
        hysteresis = m.optNum("hysteresis") ?: 0.0
    )

    /** v2 пишет секунды; v1 — миллисекунды. Оба варианта читаются. */
    private fun cooldownMs(m: Map<String, Any?>, ver: Int): Long {
        if (ver >= 2) m.optNum("cooldownSec")?.let { return Math.round(it * 1000.0) }
        return m.optNum("cooldownMs")?.toLong() ?: 5_000L
    }

    private fun triggerFromMap(m: Map<String, Any?>): Trigger = when (val t = m.str("type")) {
        "change" -> Trigger.Change(m.str("signal"), m.num("to"), m.optNum("from"))
        "threshold" -> Trigger.Threshold(
            m.str("signal"), CmpOp.parse(m.str("op")), m.num("value"),
            m.optNum("hysteresis") ?: 0.0, m.optNum("debounceMs")?.toLong() ?: 0L
        )
        "event" -> Trigger.Event(enumOf<SystemEvent>(m.str("kind")), m.optStr("arg"))
        else -> throw IllegalArgumentException("trigger type '$t'")
    }

    internal fun conditionFromMap(m: Map<String, Any?>): Condition = when (val t = m.str("type")) {
        "all" -> Condition.All(m.list("items").map { conditionFromMap(it.asObj("item")) })
        "any" -> Condition.Any(m.list("items").map { conditionFromMap(it.asObj("item")) })
        "not" -> Condition.Not(conditionFromMap(m["item"].asObj("item")))
        "cmp" -> Condition.Compare(m.str("signal"), CmpOp.parse(m.str("op")), m.num("value"))
        "signal" -> Condition.Signal(m.str("id"), CmpOp.parse(m.str("op")), m.num("value"))
        "timeRange" -> Condition.TimeRange(m.str("from"), m.str("to"))
        "gearP" -> Condition.GearP(m.optNum("parkValue") ?: 15.0)
        else -> throw IllegalArgumentException("condition type '$t'")
    }

    private fun actionFromMap(m: Map<String, Any?>): Action = when (val t = m.str("type")) {
        "setSignal" -> Action.SetSignal(m.str("signal"), m.num("value"))
        // старый формат: один пакет полем pkg
        "launchApp" -> Action.LaunchApp(m.str("pkg"))
        "launchApps" -> Action.LaunchApp(m.list("pkgs").map { it as? String ?: throw missing("pkgs[]") })
        "media" -> Action.Media(enumOf<MediaCommand>(m.str("command")))
        "notify" -> Action.Notify(m.str("text"))
        "capability" -> Action.Capability(m.str("id"), m.optBool("on") ?: throw missing("on"))
        "feature" -> Action.Feature(
            m.str("feature"), m.num("value"),
            m.optNum("durationSec")?.let { Math.round(it * 1000.0) } ?: 0L,
            m["until"]?.let { conditionFromMap(it.asObj("until")) }
        )
        "assistant" -> Action.Assistant
        "searchYandexMusic" -> Action.SearchYandexMusic
        "wait" -> Action.Wait(m.num("ms").toLong())
        else -> throw IllegalArgumentException("action type '$t'")
    }

    // --- помощники ---

    /** Миллисекунды → секунды; обратное чтение округляет до миллисекунды. */
    private fun roundSec(ms: Long): Double = ms / 1000.0

    private fun missing(k: String) = IllegalArgumentException("нет поля '$k'")

    @Suppress("UNCHECKED_CAST")
    private fun Any?.asObj(what: String): Map<String, Any?> =
        this as? Map<String, Any?> ?: throw IllegalArgumentException("$what: ожидался объект")

    private fun Map<String, Any?>.str(k: String) = optStr(k) ?: throw missing(k)
    private fun Map<String, Any?>.optStr(k: String) = this[k] as? String
    private fun Map<String, Any?>.num(k: String) = optNum(k) ?: throw missing(k)
    private fun Map<String, Any?>.optNum(k: String) = (this[k] as? Number)?.toDouble()
    private fun Map<String, Any?>.optBool(k: String) = this[k] as? Boolean
    private fun Map<String, Any?>.list(k: String) = this[k] as? List<*> ?: throw missing(k)
    private fun Map<String, Any?>.optList(k: String) = this[k] as? List<*> ?: emptyList<Any?>()

    private inline fun <reified E : Enum<E>> enumOf(s: String): E =
        enumValues<E>().firstOrNull { it.name == s }
            ?: throw IllegalArgumentException("${E::class.java.simpleName}: '$s'")
}
