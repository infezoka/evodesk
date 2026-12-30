package com.evolute.evodeck.scenario

import java.util.concurrent.ConcurrentHashMap

/**
 * Последнее срабатывание каждого правила (для карточки редактора).
 *
 * Раньше узнать, срабатывало ли правило, можно было только по `journal.log`. Рантайм после
 * каждого тика передаёт сюда строки движка (`ruleId: …`): выполненные действия — успех,
 * пропуски с ошибкой/«не выполнено»/лимитом ([ScenarioTiming.isJournalWorthy]) — неудача.
 * COOLDOWN/ARMED-пропуски не пишутся: TIME раз в минуту затёр бы полезную запись.
 *
 * С 1.80 записи переживают перезапуск процесса и ребут ГУ: рантайм сохраняет их в
 * `filesDir/scenario_activity_<профиль>.json` ([encode]/[restore]), а ручной запуск кнопкой
 * «Проверить» пишется как [Entry.manual]. Раньше после каждой загрузки карточки
 * показывали «Ещё не срабатывало после запуска EvoDeck», даже если правило работало вчера.
 */
internal class RuleActivity {

    /**
     * [atMs] — настенное время, [ok] — все действия выполнены, [lines] — что именно,
     * [manual] — запуск кнопкой «Проверить», а не триггером.
     */
    data class Entry(val atMs: Long, val ok: Boolean, val lines: List<String>, val manual: Boolean = false)

    private val map = ConcurrentHashMap<String, Entry>()

    /** Счётчик изменений: рантайм сохраняет файл, только когда он вырос. */
    @Volatile
    var version: Long = 0L
        private set

    /** Записать итоги одного тика. */
    fun record(done: List<String>, skipped: List<String>, atMs: Long) {
        val ok = group(done)
        val bad = group(skipped.filter(ScenarioTiming::isJournalWorthy))
        (ok.keys + bad.keys).forEach { id ->
            val failures = bad[id].orEmpty()
            map[id] = Entry(atMs, failures.isEmpty(), trim(ok[id].orEmpty() + failures))
            version++
        }
    }

    /** Ручной запуск правила (кнопка «Проверить» → «Выполнить действия»). */
    fun recordManual(ruleId: String, entry: Entry) {
        map[ruleId] = entry.copy(manual = true, lines = trim(entry.lines))
        version++
    }

    fun get(ruleId: String): Entry? = map[ruleId]

    fun snapshot(): Map<String, Entry> = HashMap(map)

    /** Смена профиля: у другого водителя другие правила. */
    fun clear() {
        map.clear()
        version++
    }

    /** JSON для файла профиля. */
    fun encode(): String = MiniJson.write(
        linkedMapOf(
            "v" to 1,
            "rules" to map.entries.sortedBy { it.key }.associate { (id, e) ->
                id to linkedMapOf(
                    "at" to e.atMs,
                    "ok" to e.ok,
                    "manual" to e.manual,
                    "lines" to e.lines
                )
            }
        )
    )

    /**
     * Подхватить сохранённые записи (старт рантайма). Свежие записи этого процесса не
     * перетираются. Битый файл — молча пусто: это только статус карточки.
     */
    fun restore(json: String?) {
        decode(json).forEach { (id, e) ->
            val cur = map[id]
            if (cur == null || cur.atMs < e.atMs) map[id] = e
        }
    }

    private fun group(lines: List<String>): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        lines.forEach { line ->
            val i = line.indexOf(": ")
            if (i <= 0) return@forEach
            out.getOrPut(line.substring(0, i)) { ArrayList() } += line.substring(i + 2)
        }
        return out
    }

    companion object {
        /** Сколько строк одной записи хранить (правило — до 16 действий). */
        const val MAX_LINES = 16
        private const val MAX_LINE = 240

        private fun trim(lines: List<String>): List<String> = lines.take(MAX_LINES).map { it.take(MAX_LINE) }

        fun decode(json: String?): Map<String, Entry> {
            if (json.isNullOrBlank()) return emptyMap()
            val root = runCatching { MiniJson.parse(json) as? Map<*, *> }.getOrNull() ?: return emptyMap()
            val rules = root["rules"] as? Map<*, *> ?: return emptyMap()
            val out = LinkedHashMap<String, Entry>()
            rules.forEach { (k, v) ->
                val id = k as? String ?: return@forEach
                val m = v as? Map<*, *> ?: return@forEach
                val at = (m["at"] as? Number)?.toLong() ?: return@forEach
                out[id] = Entry(
                    atMs = at,
                    ok = m["ok"] as? Boolean ?: false,
                    lines = trim((m["lines"] as? List<*>)?.mapNotNull { it as? String }.orEmpty()),
                    manual = m["manual"] as? Boolean ?: false
                )
            }
            return out
        }
    }
}
