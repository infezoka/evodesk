package com.evolute.evodeck.core.compat

import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.learn.LearnedStore
import java.io.File

/**
 * Перевод номеров: в коде — ID проверенной прошивки ([ReferenceNames]), в машине — номер под тем же именем
 * из её собственной таблицы. **Только чтение**: команды через перевод не идут, их держит [WriteGate].
 *
 * Поток запрашивает настоящие номера, а строка с ответом переводится обратно, поэтому карточки, поездки и
 * CSV видят прежние ID на любой прошивке. Номера совпали или таблицы нет — перевод пустой, ничего не меняется.
 * Таблицы нет, а список свойств говорит о другой раскладке — сдвигавшиеся номера не читаем ([unsure]): лучше «нет данных», чем чужое число.
 * Имени в таблице нет — остаётся исходный номер ([kept]), кроме случая, когда под ним уже другой сигнал ([gone]).
 * Такой номер может дать обучение ([learned]): человек подтвердил сигнал на этой же прошивке.
 */
class CarIds private constructor(
    /** ID в коде → ID в машине, только переехавшие. */
    val moved: Map<String, String>,
    /** Имени нет, а номер занят другим сигналом: не читаем, «нет данных». */
    val gone: Set<String>,
    /** Имени нет, номер в таблице свободен: читаем по исходному. */
    val kept: Set<String> = emptySet(),
    /** Из них подтверждены обучением: ID в коде → ID в машине. */
    val learned: Map<String, String> = emptyMap(),
    /** Часть [gone]: таблицы имён нет, а раскладка чужая ([CarLayout.unsure]) — чей это номер, неизвестно. */
    val unsure: Set<String> = emptySet()
) {
    private val back = moved.entries.associate { it.value to it.key }

    val same: Boolean get() = moved.isEmpty() && gone.isEmpty()

    /** То же, но только по якорям записи: сдвиг сигнала, который мы лишь показываем, запись не закрывает. */
    val sameForWrite: Boolean get() = (moved.keys + gone).none { it in ReferenceNames.ALL }

    /** Добавить выученные номера; отбор — [com.evolute.evodeck.core.learn.LearnedReads]. */
    internal fun withLearned(ids: Map<String, String>): CarIds = if (ids.isEmpty()) this else
        CarIds(moved + ids.filter { it.key != it.value }, gone - ids.keys, kept - ids.keys, ids, unsure - ids.keys)

    /** Какой номер спросить у машины; null — такого сигнала нет. */
    fun actual(id: String): String? = if (id in gone) null else moved[id] ?: id

    /**
     * Строка потока → с нашими номерами. Номер, который теперь значит другое, выбрасывается.
     * [keep] — введённые вручную в ловле номера машины: остаются и под своим номером, если он не наш.
     */
    fun toReference(line: String, keep: Collection<String> = emptyList()): String {
        if (same) return line
        return TOKEN.replace(line) { m ->
            val id = m.groupValues[1].lowercase()
            val ours = back[id]
            when {
                ours != null -> " $ours=${m.groupValues[2]}" + if (id in keep && id !in ReferenceNames.NAMES) m.value else ""
                id in moved || id in gone -> ""
                else -> m.value
            }
        }
    }

    companion object {
        private val TOKEN = Regex(" (0x[0-9a-fA-F]+)=(\\S+)")
        val IDENTITY = CarIds(emptyMap(), emptySet())

        /**
         * Перевод только по целой таблице. Сколько наших имён в ней нашлось, не важно: в другой прошивке имена могли смениться, и
         * номер, занятый чужим именем, читать нельзя. [access] — номера из списка свойств машины, если он уже прочитан.
         */
        fun of(names: Map<String, String>, access: Set<String> = emptySet()): CarIds {
            if (names.size < CarLayout.MIN_TABLE) {
                val unsure = CarLayout.unsure(names, access)
                val taken = ReferenceNames.NAMES.filter { (id, n) -> CarLayout.taken(id, n, names) }.keys
                return if (unsure.isEmpty() && taken.isEmpty()) IDENTITY else CarIds(emptyMap(), taken + unsure, unsure = unsure - taken)
            }
            val ids = PropTables.ids(names)
            val now = ReferenceNames.NAMES.mapValues { (_, n) -> ids[n] }
            // Другой тип — другой формат значения: такой номер не подставляем.
            fun fits(id: String, to: String?) = to != null && to.take(6) == id.take(6)
            val (moved, lost) = now.entries.filter { it.value != it.key }.partition { (id, to) -> fits(id, to) }
            val (gone, kept) = lost.map { it.key }.partition { CarLayout.taken(it, ReferenceNames.NAMES.getValue(it), names) }
            return CarIds(moved.associate { it.key to it.value!! }, gone.toSet(), kept.toSet())
        }

        @Volatile
        var current: CarIds = IDENTITY
            private set
        private var logged: String? = null

        /** Итог для журнала: сколько переведено и каких имён в прошивке нет. */
        internal fun describe(c: CarIds, tableSize: Int): String {
            fun list(ids: Set<String>) = ids.take(10).joinToString(" ") { "${ReferenceNames.NAMES[it]}=$it" } + if (ids.size > 10) " …" else ""
            if (c.unsure.isNotEmpty()) return "таблицы имён нет (имён $tableSize), раскладка другая: не читаем ${c.unsure.size} номеров, " +
                "остальные не подтверждены; номер может дать обучение"
            if (tableSize == 0) return "таблицы имён нет — читаем по исходным номерам, они не подтверждены"
            if (tableSize < CarLayout.MIN_TABLE && c.gone.isEmpty()) return "таблица имён неполная ($tableSize) — читаем по исходным номерам, они не подтверждены"
            if (c.same && c.kept.isEmpty()) return "чтение по именам: перевод не нужен (имён $tableSize)"
            return "чтение по именам: переведено ${c.moved.size} номеров" +
                (if (c.kept.isEmpty()) "" else "; имени нет, номер исходный: ${list(c.kept)}") +
                (if (c.gone.isEmpty()) "" else "; имени нет, номер занят другим сигналом, не читаем: ${list(c.gone)}")
        }

        /** true — перевод изменился, идущий поток надо переподключить. */
        @Synchronized
        fun use(names: Map<String, String>, learned: Map<String, String> = emptyMap(), access: Set<String> = emptySet()): Boolean {
            val next = of(names, access).withLearned(learned)
            val text = describe(next, names.size) +
                if (learned.isEmpty()) "" else "; по обучению: " + learned.entries.joinToString(" ") { "${ReferenceNames.NAMES[it.key]}=${it.value}" }
            if (text != logged) Journal.line("compat: $text")
            logged = text
            if (next.moved == current.moved && next.gone == current.gone) return false
            current = next
            return true
        }

        /** Для процесса `:cluster` и старта потока раньше проверки: таблица с прошлого запуска. Итог — как у [use]. */
        fun load(filesDir: File): Boolean = runCatching {
            val store = CompatStore(filesDir)
            val names = store.names()
            use(names, runCatching { LearnedStore(filesDir).reads(names) }.getOrDefault(emptyMap()), store.access().keys)
        }.getOrDefault(false)

        internal fun resetForTest() {
            current = IDENTITY
            logged = null
        }
    }
}
