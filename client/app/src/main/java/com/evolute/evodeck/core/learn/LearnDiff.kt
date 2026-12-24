package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.compat.PropDump
import com.evolute.evodeck.core.compat.PropTables
import kotlin.math.abs

/** Полный снимок свойств машины. Ключ — `0x…` или `0x…@зона`. */
class LearnSnapshot(val atMs: Long, val values: Map<String, Double>, val access: Map<String, Int> = emptyMap()) {
    companion object {
        /** Исключение — снимок обрезан или слишком короткий ([PropDump.parse]): сравнивать его нельзя. */
        fun parse(text: String, atMs: Long): LearnSnapshot =
            LearnSnapshot(atMs, RpmCapture.parseDump(text), PropDump.parse(text, emptySet()).access)
    }
}

/** Изменения сигналов рабочего потока за сеанс: точное время, которого снимки не дают. */
class LiveTracker {
    data class Change(val atMs: Long, val from: Double, val to: Double)

    private val last = HashMap<String, Double>()
    private val changes = HashMap<String, ArrayList<Change>>()

    @Synchronized
    fun feed(atMs: Long, raw: Map<String, Double>) {
        for ((id, v) in raw) {
            val old = last.put(id, v) ?: continue
            if (old == v) continue
            val l = changes.getOrPut(id) { ArrayList() }
            if (l.size < MAX) l += Change(atMs, old, v)
        }
    }

    @Synchronized
    fun snapshot(): Map<String, List<Change>> = changes.mapValues { it.value.toList() }

    companion object {
        /** Человек столько раз за сеанс функцию не переключает: сигнал меняется сам. */
        const val MAX = 12
    }
}

/** Почему изменившееся свойство не предлагается. Скрытое не теряется: экран и отчёт показывают причину. */
enum class NoiseReason(val label: String) {
    JITTER("меняется сам по себе"),
    COUNTER("счётчик или время"),
    NAME("по имени — часы, счётчик, VIN, движение"),
    ANALOG("плавная величина, не переключатель"),
    GONE("значение было не во всех снимках")
}

object LearnNoise {
    /** Больше бывает у времени, пробега и упакованных полей, а не у переключателей и уставок. */
    const val MAX_VALUE = 100_000.0

    /** Группы силовой установки, батареи и ходовой: кнопок салона и света в них нет. */
    private val GROUPS = Regex("^(EMS|BMS|ESP|EPS|EPB|GCU|OBC|MCUF0|MCUR0|VCU|SPEED|FUEL|CHARGE)_.*")

    /** Часы, даты, VIN, пробег, счётчики сообщений, запас хода. VIN и DATE — только целым словом: есть DRIVING и UPDATE. */
    private val WORDS = Regex(
        "(^|_)(VIN|VINCODE|DATE|YEAR|MONTH|DAY|HOURS?|MINUTES?|SECONDS|CLOCK|UTC|ODO|CRC)(_.*|$)" +
            "|.*(TIME|TIMESTAMP|ODOMETER|TOTALODO|MILEAGE|CHECKSUM|ROLLINGCOUNT|ROLLCNT|ALIVECOUNT|COUNTER|HEARTBEAT|SUMOFEDGE|ENDURANCE_RANGE|TEMPERATURE).*"
    )

    /** [drive] — обучаем режимам движения: их сигналы как раз в группах силовой установки и ходовой. */
    fun byName(name: String?, drive: Boolean = false): Boolean =
        name != null && PropTables.aliases(name).all { (!drive && GROUPS.matches(it)) || WORDS.containsMatchIn(it) }
}

/** Насколько изменение связано с действием. */
enum class Evidence(val label: String) {
    /** Изменилось при включении и вернулось при выключении. Только такая привязка влияет на чтение. */
    TOGGLED("изменилось и вернулось"),
    /** Снимка после выключения нет. */
    CHANGED("изменилось, возврат не проверен"),
    NOT_RETURNED("изменилось, но не вернулось")
}

data class LearnCandidate(
    val key: String,
    val name: String?,
    val access: Int?,
    val before: Double,
    /** Значения по положениям, в порядке снимков. */
    val on: List<Double>,
    val off: Double?,
    val evidence: Evidence,
    /** Имя совпало с сигналом этого действия в проверенной прошивке. */
    val expected: Boolean,
    /** Имя похоже на то, что ищем ([LearnAction.hint]); это подсказка, а не совпадение. */
    val hinted: Boolean,
    /** Название другого действия EvoDeck, если по таблице имён это его сигнал. */
    val otherAction: String?,
    val changedAtMs: Long,
    /** true — время из рабочего потока; false — время снимка. */
    val exactTime: Boolean
) {
    val type: String get() = PropId.type(key)

    val line: String get() = "$key: " + (listOf(before) + on + listOfNotNull(off)).joinToString(" → ") { RpmCapture.fmt(it) }

    /** У разных положений разные значения: иначе по сигналу их не различить. */
    val distinct: Boolean get() = on.toSet().size == on.size
}

data class NoiseItem(val key: String, val name: String?, val reason: NoiseReason)

data class LearnReport(
    val candidates: List<LearnCandidate>,
    val noise: List<NoiseItem>,
    /** Номер ожидаемого сигнала по таблице имён этой прошивки; null — таблицы или имени нет. */
    val expectedKey: String?,
    /** Все изменившиеся номера без зон: по ним видно, менялась ли и команда. */
    val changed: Set<String>
) {
    /** Что стало с ожидаемым сигналом; null — ждать было нечего. */
    val expectedNote: String?
        get() {
            val id = expectedKey ?: return null
            if (candidates.any { it.expected }) return "Ожидаемый сигнал $id изменился"
            val hidden = noise.firstOrNull { PropId.base(it.key) == id }
            return if (hidden?.reason == NoiseReason.JITTER) "Ожидаемый сигнал $id скрыт: менялся ещё до начала или слишком часто. " +
                "Начните заново и не трогайте функцию, пока идёт первый снимок"
            else if (hidden != null) "Ожидаемый сигнал $id скрыт: ${hidden.reason.label}"
            else "Ожидаемый сигнал $id не изменился — проверьте, что функция действительно включалась"
        }

    /** Отчёт сеанса для пакета логов. Значения — только групп, которые и так идут в `compat-values.txt`. */
    fun toText(action: LearnAction, profileKey: String): String = buildString {
        append("action ${action.id} «${action.title}» profile=$profileKey\n")
        append("reference ${action.readId ?: "-"} ${action.readName ?: "-"} expected=${expectedKey ?: "-"}\n")
        candidates.take(REPORT_LINES).forEach { c ->
            val shown = if (PropTables.valueAllowed(c.name)) c.line else "${c.key}: изменилось"
            append("CAND $shown ${c.name ?: "-"} ${c.type} access=${c.access ?: "-"} ${c.evidence.name}${if (c.expected) " EXPECTED" else ""}${if (c.hinted) " HINT" else ""}\n")
        }
        if (candidates.size > REPORT_LINES) append("… ещё ${candidates.size - REPORT_LINES}\n")
        noise.groupBy { it.reason }.toSortedMap().forEach { (r, l) ->
            append("NOISE ${r.name} ${l.size}: ${l.take(REPORT_LINES).joinToString(" ") { it.key + "=" + (it.name ?: "-") }}\n")
        }
    }

    private companion object {
        const val REPORT_LINES = 40
    }
}

object LearnDiff {
    /**
     * [idle] — снимки до действия, не меньше двух: что меняется между ними само, к действию не относится.
     * [on] — снимки по положениям (у простой функции один), [off] — всё возвращено (null — шаг пропущен). [names] — таблица имён этой
     * прошивки, [live] — [LiveTracker.snapshot] с номерами машины.
     */
    fun compare(
        action: LearnAction,
        idle: List<LearnSnapshot>,
        on: List<LearnSnapshot>,
        off: LearnSnapshot?,
        names: Map<String, String>,
        live: Map<String, List<LiveTracker.Change>> = emptyMap()
    ): LearnReport {
        require(idle.size >= 2 && on.isNotEmpty()) { "нужно два снимка до действия и один после" }
        val base = idle.last()
        val expected = LearnNames.expected(action, names)
        val others = LearnCatalog.ALL.filter { it.id != action.id }
            .mapNotNull { a -> LearnNames.expected(a, names)?.let { it to a.title } }.toMap()
        val candidates = ArrayList<LearnCandidate>()
        val noise = ArrayList<NoiseItem>()
        val changed = LinkedHashSet<String>()
        for (key in (base.values.keys + on.flatMap { it.values.keys }).sorted()) {
            val a = base.values[key]
            val b = on.map { it.values[key] }
            if (b.all { it == a }) continue
            val id = PropId.base(key)
            changed += id
            val name = names[id]
            val c = off?.values?.get(key)
            val isExpected = id == expected
            val moves = live[key].orEmpty()
            val reason = when {
                a == null || null in b || (off != null && c == null) -> NoiseReason.GONE
                idle.any { it.values[key] != a } || moves.size >= LiveTracker.MAX -> NoiseReason.JITTER
                isExpected || action.hinted(name) -> null
                (b + a + c).any { abs(it ?: 0.0) > LearnNoise.MAX_VALUE } -> NoiseReason.COUNTER
                c != null && growing(listOf(a) + b.filterNotNull() + c) -> NoiseReason.COUNTER
                LearnNoise.byName(name, action.group == LearnGroup.DRIVE) -> NoiseReason.NAME
                PropId.type(key) == "FLOAT" && (action.readId ?: action.writeId)?.let { PropId.type(it) } != "FLOAT" -> NoiseReason.ANALOG
                else -> null
            }
            if (reason != null) {
                noise += NoiseItem(key, name, reason)
                continue
            }
            val values = b.filterNotNull()
            val first = values.indexOfFirst { it != a }
            val at = moves.firstOrNull { it.atMs in base.atMs..on[first].atMs && it.to == values[first] }?.atMs
            candidates += LearnCandidate(
                key, name, on.last().access[id] ?: base.access[id], a!!, values, c,
                when {
                    off == null -> Evidence.CHANGED
                    c == a -> Evidence.TOGGLED
                    else -> Evidence.NOT_RETURNED
                },
                isExpected, action.hinted(name), others[id], at ?: on[first].atMs, at != null
            )
        }
        return LearnReport(candidates.sortedWith(compareByDescending<LearnCandidate> { score(it) }.thenBy { it.key }), noise, expected, changed)
    }

    private fun growing(v: List<Double>): Boolean = v.zipWithNext().all { (x, y) -> x < y }

    /** Порядок показа, не решение: выбирает всегда человек. */
    private fun score(c: LearnCandidate): Int {
        var p = if (c.expected) 100 else 0
        p += when (c.evidence) { Evidence.TOGGLED -> 50; Evidence.CHANGED -> 20; Evidence.NOT_RETURNED -> 0 }
        if (c.hinted) p += 25
        if (!c.distinct) p -= 20
        if ((c.on + listOfNotNull(c.before, c.off)).all { it in 0.0..15.0 && it == Math.rint(it) }) p += 10
        if (c.otherAction != null) p -= 15
        return p
    }
}

/** Поиск наших сигналов по имени в таблице прошивки. Похожих имён и соседних номеров не берём. */
object LearnNames {
    /**
     * Номер ожидаемого сигнала [a] в этой прошивке — только по имени. Подсказка: выбирает и подтверждает человек,
     * к якорям и разрешениям `WriteGate` отношения не имеет.
     */
    fun expected(a: LearnAction, names: Map<String, String>): String? =
        a.readId?.let { resolve(it, names) } ?: a.newName?.let { PropTables.ids(names)[it] }?.takeIf { PropId.type(it) == "INT32" }

    /** Номер, который в этой прошивке носит имя нашего [refId], если тип тот же; иначе null. */
    fun resolve(refId: String, names: Map<String, String>): String? {
        val known = com.evolute.evodeck.core.compat.ReferenceNames.NAMES[refId] ?: return null
        val ids = PropTables.ids(names)
        return PropTables.aliases(known).firstNotNullOfOrNull { ids[it] }?.takeIf { PropId.sameType(it, refId) }
    }
}
