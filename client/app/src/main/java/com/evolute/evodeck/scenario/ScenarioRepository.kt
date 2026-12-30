package com.evolute.evodeck.scenario

import android.content.Context
import com.evolute.evodeck.profile.ProfileStore
import java.io.File

/**
 * Вставка/замена правила по id (чистая функция, JVM-тест). Правка остаётся на месте,
 * новое правило — в конец; дубликаты id (старые файлы) схлопываются на месте первого.
 */
internal fun upsertRule(list: List<Rule>, rule: Rule): List<Rule> {
    val i = list.indexOfFirst { it.id == rule.id }
    if (i < 0) return list + rule
    return list.filterIndexed { j, r -> j == i || r.id != rule.id }
        .map { if (it.id == rule.id) rule else it }
}

/**
 * Хранение правил сценариев в filesDir/scenarios_<profile>.json
 * с атомарной записью и резервной копией. У каждого профиля водителя набор.
 */
class ScenarioRepository(private val ctx: Context, profileId: String? = null) {

    private val pid = profileId ?: ProfileStore.active(ctx).id
    private val files = RuleFiles(
        file = File(ctx.filesDir, "scenarios_$pid.json"),
        backup = File(ctx.filesDir, "scenarios_${pid}.bak.json"),
        legacy = if (pid == "p1") File(ctx.filesDir, "scenarios.json") else null
    )

    /** Ошибки последнего [load]: пропущенные битые правила или порча файла (см. [RuleFiles]). */
    val lastLoadErrors: List<String> get() = files.lastLoadErrors

    /** Битые элементы пропускаются, валидные правила читаются (см. [RuleStore.decodeLenient]). */
    fun load(): List<Rule> = files.load()

    /** @return false — запись не удалась; UI не должен писать «сохранено». */
    fun save(rules: List<Rule>): Boolean = files.save(rules)

    /**
     * Новое правило — в конец, правка существующего — на прежнее место: движок выполняет
     * правила по порядку списка, раньше пересохранение переносило правило в конец.
     */
    fun add(rule: Rule): Boolean = save(upsertRule(load(), rule))

    /**
     * Пак готовых сценариев из `assets/scenario-presets.json` без установки.
     * Нужен разделу «Готовые сценарии», чтобы показать список до добавления.
     * null — ассет отсутствует или не разбирается.
     */
    fun presets(): ScenarioPresetPack? = runCatching {
        val text = ctx.assets.open(ScenarioPresets.ASSET).bufferedReader().use { it.readText() }
        ScenarioPresets.parse(text)
    }.getOrNull()

    /**
     * Добавить готовые сценарии из `assets/scenario-presets.json`.
     * Существующие правила с теми же id не трогаются, новые добавляются выключенными.
     * @return id добавленных и пропущенных сценариев.
     */
    fun addPresets(): PresetInstall {
        val pack = presets() ?: return PresetInstall(emptyList(), emptyList())
        val current = load()
        val have = current.map { it.id }.toSet()
        val added = pack.presets.map { it.rule.id }.filterNot { it in have }
        if (added.isEmpty()) return PresetInstall(emptyList(), pack.presets.map { it.rule.id })
        if (!save(ScenarioPresets.merge(current, pack))) {
            return PresetInstall(emptyList(), emptyList(), saveFailed = true)
        }
        return PresetInstall(added = added, skipped = pack.presets.map { it.rule.id }.filter { it in have })
    }

    /**
     * Добавить один пресет по id. Уже добавленный не дублируется и не перезаписывается.
     * @return true — правило добавлено выключенным, false — уже было, пресета нет или запись не удалась.
     */
    fun addPreset(id: String): Boolean {
        val pack = presets() ?: return false
        val preset = pack.byId(id) ?: return false
        val current = load()
        if (current.any { it.id == preset.rule.id }) return false
        return save(current + preset.rule.copy(enabled = false))
    }

    /** Результат установки пака; [saveFailed] — файл правил не записан. */
    data class PresetInstall(
        val added: List<String>,
        val skipped: List<String>,
        val saveFailed: Boolean = false
    )

    /**
     * Обновить неизменённые старые копии встроенных пресетов ([ScenarioPresets.migrate]).
     * Файл переписывается, только если что-то обновлено; ошибки чтения файла правил
     * (битые элементы) — повод ничего не трогать, чтобы не потерять пропущенные правила.
     * @return id обновлённых правил (пусто — ничего не менялось или запись не удалась).
     */
    fun migratePresets(): List<String> {
        val pack = presets() ?: return emptyList()
        val current = load()
        if (lastLoadErrors.isNotEmpty()) return emptyList()
        val m = ScenarioPresets.migrate(current, pack)
        // Один раз на профиль: выключение по температуре — и в правленые копии пресетов.
        val prefs = ctx.getSharedPreferences("evodeck_scenarios", Context.MODE_PRIVATE)
        val once = "until_added_$pid"
        val add = if (prefs.getBoolean(once, false)) PresetMigration(m.rules, emptyList())
        else ScenarioPresets.addUntil(m.rules, pack)
        val updated = (m.updated + add.updated).distinct()
        if (updated.isNotEmpty() && !save(add.rules)) return emptyList()
        prefs.edit().putBoolean(once, true).apply()
        return updated
    }

    fun remove(id: String): Boolean = save(load().filterNot { it.id == id })

    /** Удаляет файлы правил этого профиля (при удалении профиля водителя). */
    fun delete() = files.delete()
}
