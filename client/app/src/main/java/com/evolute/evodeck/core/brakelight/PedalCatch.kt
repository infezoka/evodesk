package com.evolute.evodeck.core.brakelight

import com.evolute.evodeck.core.GearMapper
import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.learn.PropId

/**
 * «Поймать сигнал педали»: сравнение снимков всех свойств до, во время и после трёх нажатий. Чистая логика без Android,
 * только чтение. Кандидат — сигнал, который каждый раз принимал одно и то же новое значение при нажатии и возвращался при
 * отпускании. Сам источником не становится: выбирает человек ([PedalCatchRuntime.choose]).
 */
object PedalCatch {
    const val PRESSES = 3
    /** Сколько сигналов опрашиваем ради задержки: один круг должен быть короче нажатия. */
    const val POLL_MAX = 12
    /** Круг опроса длиннее — задержку не измеряем: она была бы точнее шага только на вид. */
    const val POLL_STEP_MAX_MS = 1_000L
    const val STALE_MS = 3_000L

    class Press(val on: Map<String, Double>, val off: Map<String, Double>)

    data class Candidate(
        val key: String,
        val name: String?,
        val released: Double,
        val pressed: Double,
        /** Все значения по порядку: до, нажата, отпущена, нажата… */
        val values: List<Double>,
        /** Отставание от сигнала, изменившегося первым; null — не измерено. */
        val delayMs: Int?,
        val stock: Boolean,
        /** Чем сигнал может быть, кроме педали. */
        val warn: String?,
        val selectable: Boolean
    ) {
        /** 0→1→0. */
        val binary: Boolean get() = released == 0.0 && pressed == 1.0
        val line: String get() = values.joinToString("→") { RpmCapture.fmt(it) }
    }

    /** Менялся, но не каждый раз вместе с педалью. */
    data class Partial(val key: String, val name: String?, val values: List<Double?>)

    enum class Stock(val ok: Boolean) { OK(true), MISSING(false), CONSTANT(false), STRANGE(false) }

    data class Report(
        val candidates: List<Candidate>,
        val stock: Stock,
        val stockNote: String,
        val partial: List<Partial>,
        val total: Int,
        /** Менялись сами, без педали. */
        val jitter: Int
    ) {
        /** Штатный сигнал молчал, а другие отвечали: педаль точно нажимали. */
        val stockBroken: Boolean get() = !stock.ok && candidates.any { it.selectable }
    }

    /** Почему ловить сейчас нельзя; null — машина на P и стоит. */
    fun refusal(gear: GearMapper.Gear?, speedKmh: Int?, ageMs: Long?): String? = when {
        ageMs == null || ageMs > STALE_MS -> "Нет свежих данных машины, не вижу передачу"
        gear == null -> "Передача не читается. Ловля работает только на P"
        gear != GearMapper.Gear.P -> "Поставьте P: сейчас ${gear.letter}"
        (speedKmh ?: 0) != 0 -> "Машина движется"
        else -> null
    }

    /** [idle] — снимки с отпущенной педалью до первого нажатия, не меньше двух. [stockKey] — номер штатного сигнала в этой машине. */
    fun compare(
        idle: List<Map<String, Double>>,
        presses: List<Press>,
        names: Map<String, String>,
        stockKey: String?,
        delays: Map<String, Int> = emptyMap()
    ): Report {
        require(idle.size >= 2 && presses.isNotEmpty()) { "нужно два снимка до нажатия и одно нажатие" }
        val base = idle.last()
        val candidates = ArrayList<Candidate>()
        val partial = ArrayList<Partial>()
        var jitter = 0
        val keys = (idle + presses.flatMap { listOf(it.on, it.off) }).flatMapTo(java.util.TreeSet<String>()) { it.keys }
        for (key in keys) {
            val before = base[key]
            if (idle.any { it[key] != before }) {
                jitter++
                continue
            }
            val all = listOf(before) + presses.flatMap { listOf(it.on[key], it.off[key]) }
            if (all.all { it == before }) continue
            val name = names[PropId.base(key)]
            val on = presses.first().on[key]
            val clean = before != null && on != null && on != before && presses.all { it.on[key] == on && it.off[key] == before }
            if (!clean) {
                partial += Partial(key, name, all)
                continue
            }
            val why = unfit(key, name)
            candidates += Candidate(
                key, name, before!!, on!!, all.filterNotNull(), delays[key], key == stockKey, why ?: doubt(name, before, on), why == null
            )
        }
        val (stock, note) = stock(stockKey, idle, presses, candidates)
        return Report(candidates.sortedWith(ORDER), stock, note, partial, keys.size, jitter)
    }

    private val ORDER = compareByDescending<Candidate> { it.stock }.thenByDescending { it.selectable }
        .thenByDescending { it.warn == null }.thenByDescending { byName(it.name) }.thenByDescending { it.binary }
        .thenBy { it.delayMs ?: Int.MAX_VALUE }.thenBy { it.key }

    private fun stock(
        key: String?, idle: List<Map<String, Double>>, presses: List<Press>, found: List<Candidate>
    ): Pair<Stock, String> {
        val name = PedalSource.STOCK_NAME
        if (key == null) return Stock.MISSING to "штатного $name в этой прошивке нет"
        val seen = idle.map { it[key] } + presses.flatMap { listOf(it.on[key], it.off[key]) }
        val got = seen.filterNotNull()
        return when {
            got.isEmpty() -> Stock.MISSING to "штатный $key не приходит"
            found.any { it.key == key } -> Stock.OK to "штатный $key исправен: каждый раз менялся вместе с педалью"
            got.toSet().size == 1 && got.size == seen.size -> Stock.CONSTANT to "штатный $key не меняется: всегда ${RpmCapture.fmt(got[0])}"
            else -> Stock.STRANGE to "штатный $key меняется не вместе с педалью: " + seen.joinToString("→") { v -> v?.let { RpmCapture.fmt(it) } ?: "нет" }
        }
    }

    private val PEDAL = Regex("BRAKE?_?PEDAL|PEDAL.*BRAKE")

    /** Имя говорит о педали тормоза; без таблицы имён — false. */
    private fun byName(name: String?): Boolean = name != null && PropTables.aliases(name).any { PEDAL.containsMatchIn(it) }

    /** Источником быть не может. */
    private fun unfit(key: String, name: String?): String? = when {
        PropId.area(key) != 0 -> "сигнал с зоной: поток такие не читает"
        name != null && PropTables.aliases(name).any { "VALID" in it } -> "признак достоверности, а не положение педали"
        else -> null
    }

    private val HINT = Regex("(^|\\|)WARN_|STEPON|PRESSBRAKE")
    private val LAMP = Regex("LAMP|LIGHT")

    private fun doubt(name: String?, released: Double, pressed: Double): String? = when {
        name == null -> "имени в прошивке нет, что это — неизвестно"
        HINT.containsMatchIn(name) -> "подсказка машины «нажмите тормоз»: на ходу может молчать"
        LAMP.containsMatchIn(name) -> "состояние лампы, а не педали"
        pressed < released -> "наоборот: при нажатии значение падает"
        else -> null
    }

    /** Что опрашивать ради задержки: подошедшие после первого нажатия, вероятные первыми. */
    fun shortlist(idle: List<Map<String, Double>>, first: Press, names: Map<String, String>, stockKey: String?): List<Candidate> =
        compare(idle, listOf(first), names, stockKey).candidates.take(POLL_MAX)

    /** Итог для пакета логов. Значения сигналов вне разрешённых групп не пишем, как и в `compat-values.txt`. */
    fun toText(r: Report, head: String, stepMs: Long?): String = buildString {
        append("=== ловля сигнала педали ").append(head).append('\n')
        append("нажатий $PRESSES, свойств ${r.total}, менялись сами ${r.jitter}\n")
        append(r.stockNote).append('\n')
        append(if (stepMs == null) "задержка не измерена\n" else "задержка — от первого изменившегося сигнала, шаг опроса $stepMs мс\n")
        if (r.candidates.isEmpty()) append("подходящих сигналов нет\n")
        for (c in r.candidates.take(MAX_LINES)) {
            append("CAND ${c.key} ${c.name ?: "-"} ").append(if (PropTables.valueAllowed(c.name)) c.line else "значения скрыты")
            append(" delay=${c.delayMs?.let { "$it" } ?: "-"}").append(if (c.stock) " STOCK" else "")
            c.warn?.let { append(" (").append(it).append(')') }
            append('\n')
        }
        for (p in r.partial.take(MAX_LINES)) {
            append("PART ${p.key} ${p.name ?: "-"} ")
            append(if (PropTables.valueAllowed(p.name)) p.values.joinToString("→") { v -> v?.let { RpmCapture.fmt(it) } ?: "нет" } else "значения скрыты")
            append('\n')
        }
        if (r.partial.size > MAX_LINES) append("… ещё ${r.partial.size - MAX_LINES}\n")
    }

    private const val MAX_LINES = 40
}

/** Задержки по опросу шорт-листа: в каждом нажатии отсчёт — от сигнала, изменившегося первым. */
class PedalTiming(private val targets: Map<String, Double>) {
    private val rounds = ArrayList<MutableMap<String, Long>>()
    private val steps = ArrayList<Long>()

    @Synchronized
    fun begin() {
        rounds += HashMap<String, Long>()
    }

    @Synchronized
    fun see(atMs: Long, key: String, v: Double?) {
        if (v != null && v == targets[key]) rounds.lastOrNull()?.putIfAbsent(key, atMs)
    }

    @Synchronized
    fun step(ms: Long) {
        steps += ms
    }

    /** Типичный круг опроса; null — опроса не было или он слишком редкий. */
    @Synchronized
    fun stepMs(): Long? = steps.sorted().getOrNull(steps.size / 2)?.takeIf { it <= PedalCatch.POLL_STEP_MAX_MS }

    /** Среднее по нажатиям, в которых сигнал замечен. */
    @Synchronized
    fun delays(): Map<String, Int> {
        if (stepMs() == null) return emptyMap()
        val out = HashMap<String, ArrayList<Long>>()
        for (r in rounds) {
            val first = r.values.minOrNull() ?: continue
            r.forEach { (k, at) -> out.getOrPut(k) { ArrayList() } += at - first }
        }
        return out.mapValues { it.value.average().toInt() }
    }
}
