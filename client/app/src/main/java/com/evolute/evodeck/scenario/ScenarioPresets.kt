package com.evolute.evodeck.scenario

/** Готовый сценарий из пака: правило + описание для списка и метка проверки. */
data class ScenarioPreset(
    val rule: Rule,
    val description: String,
    /** Команды сценария проверены на машине; по умолчанию false — «не проверено». */
    val verified: Boolean,
    val tags: List<String> = emptyList(),
    /**
     * Пресеты, с которыми этот спорит за одну функцию с разными значениями в пересекающихся
     * условиях (например, подогрев водителя 2 при < 18 °C и 3 при < 10 °C): включённые вместе,
     * они перезаписывают друг друга и итог зависит от порядка правил.
     */
    val conflicts: List<String> = emptyList()
)

/** Разобранный пак. Все правила выключены: пользователь включает нужные сам. */
class ScenarioPresetPack(
    val presets: List<ScenarioPreset>,
    /** Старые версии встроенных пресетов (id → версии) для [ScenarioPresets.migrate]. */
    val legacy: Map<String, List<Rule>> = emptyMap()
) {

    val rules: List<Rule> get() = presets.map { it.rule }

    fun byId(id: String): ScenarioPreset? = presets.firstOrNull { it.rule.id == id }
}

/** Итог миграции: новый список и id обновлённых правил (пусто — файл не трогать). */
data class PresetMigration(val rules: List<Rule>, val updated: List<String>)

/** Строка списка «Готовые сценарии»: пресет и признак «уже добавлен в правила». */
data class PresetEntry(val preset: ScenarioPreset, val installed: Boolean, val modified: Boolean = false)

/**
 * Пак готовых сценариев `assets/scenario-presets.json`.
 *
 * Файл — обычный документ правил ([RuleStore]): корень `{schemaVersion, presets, rules}`.
 * `presets` — метаданные (`id`, `description`, `verified`, `tags`), `rules` — сами правила.
 * Старые версии RuleStore ключ `presets` игнорируют, поэтому файл читается и как правила.
 *
 * Все сценарии автором выключены (`enabled=false`); при установке [ScenarioRepository]
 * выключенность выставляется ещё раз — пак нельзя активировать случайно.
 */
object ScenarioPresets {

    const val ASSET = "scenario-presets.json"

    /** Разбирает и проверяет пак. Любая ошибка → IllegalArgumentException. */
    fun parse(json: String): ScenarioPresetPack {
        val root = MiniJson.parse(json) as? Map<*, *>
            ?: throw IllegalArgumentException("presets: ожидался объект")
        val rules = RuleStore.decode(json)
        val meta = LinkedHashMap<String, Meta>()
        val list = root["presets"] as? List<*> ?: emptyList<Any?>()
        list.forEach { item ->
            val m = item as? Map<*, *> ?: throw IllegalArgumentException("presets[]: ожидался объект")
            val id = m["id"] as? String ?: throw IllegalArgumentException("presets[]: нет id")
            meta[id] = Meta(
                description = m["description"] as? String ?: "",
                verified = m["verified"] as? Boolean ?: false,
                tags = (m["tags"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
                conflicts = (m["conflicts"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
            )
        }
        val ids = HashSet<String>()
        rules.forEach { rule ->
            require(ids.add(rule.id)) { "preset ${rule.id}: дубликат id" }
            val errors = RuleValidator.validate(rule)
            require(errors.isEmpty()) { "preset ${rule.id}: ${errors.joinToString()}" }
        }
        meta.forEach { (id, m) ->
            m.conflicts.forEach { other ->
                require(other in ids && other != id) { "preset $id: конфликт с неизвестным '$other'" }
            }
        }
        return ScenarioPresetPack(rules.map { rule ->
            val m = meta[rule.id]
            ScenarioPreset(
                rule = rule.copy(enabled = false),
                description = m?.description ?: rule.name,
                verified = m?.verified ?: false,
                tags = m?.tags ?: emptyList(),
                conflicts = m?.conflicts ?: emptyList()
            )
        }, legacy(root))
    }

    /**
     * Раздел `legacy` пака: старые версии пресетов (история git). Разбирается тем же
     * [RuleStore], что и файл правил пользователя, — сравнение идёт по моделям, а не по тексту.
     */
    private fun legacy(root: Map<*, *>): Map<String, List<Rule>> {
        val list = root["legacy"] as? List<*> ?: return emptyMap()
        if (list.isEmpty()) return emptyMap()
        // Битая старая версия не должна ломать весь пак: она просто не участвует в миграции.
        return runCatching {
            val doc = MiniJson.write(linkedMapOf("schemaVersion" to RuleStore.SCHEMA_VERSION, "rules" to list))
            RuleStore.decodeLenient(doc).rules.groupBy { it.id }
        }.getOrDefault(emptyMap())
    }

    /**
     * Обновить неизменённые копии встроенных пресетов до текущей версии пака.
     *
     * У пользователя в `scenarios_<p>.json` остаются копии пресетов на момент добавления
     * (например, «подогрев по посадке» с мёртвым датчиком массы `0x21400248` или «люк и окна»):
     * новые версии пака их не меняли, правило так и не срабатывало. Правило заменяется, только
     * если оно (без учёта «включено») совпадает с одной из версий `legacy` с тем же id; правки
     * пользователя не трогаются. Флаг «включено» и место в списке сохраняются. Повторный вызов
     * ничего не меняет (новая версия не входит в `legacy`).
     */
    fun migrate(existing: List<Rule>, pack: ScenarioPresetPack): PresetMigration {
        val updated = ArrayList<String>()
        val out = existing.map { r ->
            val current = pack.byId(r.id)?.rule ?: return@map r
            val norm = r.copy(enabled = false)
            if (norm == current) return@map r
            val old = pack.legacy[r.id].orEmpty()
            if (old.none { it.copy(enabled = false) == norm }) return@map r
            updated += r.id
            current.copy(enabled = r.enabled)
        }
        return PresetMigration(out, updated)
    }

    /**
     * Дописать «выключить, когда…» в копии пресетов, изменённые пользователем: [migrate] их не
     * трогает, и подогрев с правленым уровнем руля так и не выключался бы. Меняется только
     * [Action.Feature.until] и только если условия правила — как в паке, а у действия нет ни
     * своего условия выключения, ни длительности. Уровни, имя, триггеры и «включено» — как были.
     * Вызывается один раз на профиль ([ScenarioRepository]): если пользователь потом уберёт
     * выключение, оно не вернётся.
     */
    fun addUntil(existing: List<Rule>, pack: ScenarioPresetPack): PresetMigration {
        val updated = ArrayList<String>()
        val out = existing.map { r ->
            val preset = pack.byId(r.id)?.rule ?: return@map r
            if (r.conditions != preset.conditions) return@map r
            val until = preset.actions.filterIsInstance<Action.Feature>()
                .mapNotNull { a -> a.until?.let { a.feature to it } }.toMap()
            val actions = r.actions.map { a ->
                val u = (a as? Action.Feature)?.let { until[it.feature] }
                val f = (a as? Action.Feature)?.let { ScenarioFeatures.byId(it.feature) }
                if (a !is Action.Feature || u == null || f == null || a.until != null || a.durationMs != 0L ||
                    ScenarioFeatures.revertValue(f, a.value) == null
                ) a else a.copy(until = u)
            }
            if (actions == r.actions) return@map r
            updated += r.id
            r.copy(actions = actions)
        }
        return PresetMigration(out, updated)
    }

    /**
     * Включённые правила профиля, которые конфликтуют между собой по метаданным пака
     * (симметрично): id → id «соперников». Пусто — конфликтов нет. Правила пользователя
     * вне пака не учитываются.
     */
    fun conflicts(rules: List<Rule>, pack: ScenarioPresetPack): Map<String, List<String>> {
        val enabled = rules.filter { it.enabled }.map { it.id }.toSet()
        val out = LinkedHashMap<String, LinkedHashSet<String>>()
        pack.presets.forEach { p ->
            p.conflicts.forEach { other ->
                if (p.rule.id in enabled && other in enabled) {
                    out.getOrPut(p.rule.id) { LinkedHashSet() } += other
                    out.getOrPut(other) { LinkedHashSet() } += p.rule.id
                }
            }
        }
        return out.mapValues { it.value.toList() }
    }

    /**
     * Добавить пак к существующим правилам без дублей по id.
     * Пак не перезаписывает правило пользователя с тем же id и всегда добавляет выключенным.
     */
    fun merge(existing: List<Rule>, pack: ScenarioPresetPack): List<Rule> {
        val taken = existing.map { it.id }.toMutableSet()
        val out = existing.toMutableList()
        pack.presets.forEach { preset ->
            if (taken.add(preset.rule.id)) out += preset.rule.copy(enabled = false)
        }
        return out
    }

    /**
     * Строки для раздела «Готовые сценарии»: порядок пака сохраняется,
     * [PresetEntry.installed] — правило с этим id уже есть у профиля,
     * [PresetEntry.modified] — установленная копия изменена пользователем.
     */
    fun entries(existing: List<Rule>, pack: ScenarioPresetPack): List<PresetEntry> {
        val have = existing.associateBy { it.id }
        return pack.presets.map { p ->
            val r = have[p.rule.id]
            PresetEntry(p, r != null, r != null && isModified(r, pack))
        }
    }

    /**
     * Правило — копия встроенного сценария, изменённая пользователем: отличается (без учёта
     * «включено») и от текущей версии пака, и от всех старых версий `legacy`. Такое правило
     * [migrate] не трогает. Правило вне пака — false.
     */
    fun isModified(rule: Rule, pack: ScenarioPresetPack): Boolean {
        val current = pack.byId(rule.id)?.rule ?: return false
        val norm = rule.copy(enabled = false)
        if (norm == current) return false
        return pack.legacy[rule.id].orEmpty().none { it.copy(enabled = false) == norm }
    }

    /**
     * Правило для правки встроенного сценария: установленная копия (с правками и флагом
     * «включено») или, если сценарий ещё не добавлен, правило из пака (выключенное).
     * Сохранение формы с тем же id добавляет или обновляет правило ([ScenarioRepository.add]).
     */
    fun editable(existing: List<Rule>, preset: ScenarioPreset): Rule =
        existing.firstOrNull { it.id == preset.rule.id } ?: preset.rule.copy(enabled = false)

    private class Meta(
        val description: String,
        val verified: Boolean,
        val tags: List<String>,
        val conflicts: List<String>
    )
}
