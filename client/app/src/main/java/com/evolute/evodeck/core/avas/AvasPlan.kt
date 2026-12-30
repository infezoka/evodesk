package com.evolute.evodeck.core.avas

import com.evolute.evodeck.core.GearMapper

/** Чистая логика удержания «AVAS выключен» ([AvasKeeper]); JVM-тесты без Android. docs/AVAS.md. */
object AvasPlan {

    /** Почему повторяем `setAvasMode(0)`; [label] уходит в журналы. */
    enum class Trigger(val label: String) {
        START("start"), WAKE("wake"), DRIVE("drive"), VENDOR("vendor"), STATUS("status"),
        MANUAL("manual"), RETRY("retry"), PERIOD("period"),
        /** Только пересчитать ожидание. */
        TICK("tick")
    }

    /** После пробуждения/старта: усилитель и HAL поднимаются не сразу. */
    val WAKE_DELAYS_MS: List<Long> = listOf(5_000L, 30_000L, 120_000L)
    /** Настройки сначала зовут HAL, потом пишут два ключа подряд: ждём всю пачку. */
    const val DEBOUNCE_MS = 300L
    /** Второй раз после чужой записи или начала движения: на случай, если нас обогнали. */
    const val CONFIRM_MS = 10_000L
    /** Чаще — только по кругу. */
    const val MIN_GAP_MS = 2_000L
    /** Страховка на ходу: усилитель может сбросить режим сам, без следа в Android. На стоянке не нужна. */
    const val PERIOD_MS = 3 * 60_000L
    /** То же, если наблюдатель ключей не работает. */
    const val BLIND_PERIOD_MS = 60_000L
    /** Кто-то возвращает AVAS снова и снова: столько раз за [STORM_WINDOW_MS] отвечаем сразу, дальше раз в минуту. */
    const val STORM_COUNT = 5
    const val STORM_WINDOW_MS = 10 * 60_000L
    const val STORM_GAP_MS = 60_000L
    /** Два ключа одной записи — одно событие. */
    const val SAME_RESET_MS = 1_000L
    const val RETRY_MAX_MS = 5 * 60_000L
    /** Данные машины старше — не знаем, едем ли. */
    const val VEHICLE_FRESH_MS = 5_000L

    /** Засчитываем только явный APPLY_OK: запись ключей сама по себе ничего не доказывает. */
    fun applied(out: String?): Boolean = out != null && out.contains("APPLY_OK")

    /** Пауза после неудачи: 15→30→60→120 с, затем 5 мин; [skip] — аварийный выключатель, сразу 5 мин. */
    fun retryDelayMs(fails: Int, skip: Boolean = false): Long = when {
        skip -> RETRY_MAX_MS
        fails <= 1 -> 15_000L
        fails == 2 -> 30_000L
        fails == 3 -> 60_000L
        fails == 4 -> 120_000L
        else -> RETRY_MAX_MS
    }

    /** Едем или готовы ехать (передача не P); null — не знаем. */
    fun driving(speedKmh: Int?, gearSelector: Int?, ageMs: Long?): Boolean? = when {
        ageMs == null || ageMs !in 0..VEHICLE_FRESH_MS -> null
        speedKmh != null && speedKmh > 0 -> true
        gearSelector == null -> null
        else -> GearMapper.label(gearSelector, null) != "P"
    }

    /** Режим 0/1 тумблера: последнее ручное действие важнее prefs (API пишет их уже после применения). */
    fun wanted(manual: Boolean?, pref: Boolean): Boolean = manual ?: pref

    /** Метка источника для скрипта: только безопасные символы. */
    fun source(t: Trigger, detail: String): String =
        (t.label + if (detail.isEmpty()) "" else ":$detail").replace(Regex("[^A-Za-z0-9_.:,=-]"), "_").take(80)
}

/** Когда повторять. Время — любые монотонные часы, мс. Не потокобезопасен: его ведёт один цикл. */
class AvasSchedule {
    private val due = java.util.TreeMap<Long, AvasPlan.Trigger>()
    private val resets = ArrayDeque<Long>()
    private var lastTryAt = Long.MIN_VALUE / 2
    private var lastStatusAt = Long.MIN_VALUE / 2
    var lastOkAt = 0L
        private set
    var fails = 0
        private set

    val storm: Boolean get() = resets.size > AvasPlan.STORM_COUNT

    private fun add(at: Long, t: AvasPlan.Trigger) {
        due.putIfAbsent(at, t)
    }

    /** false — повод пропущен: слишком частый. */
    fun on(t: AvasPlan.Trigger, now: Long): Boolean {
        when (t) {
            AvasPlan.Trigger.START, AvasPlan.Trigger.WAKE -> {
                due.clear()
                fails = 0
                AvasPlan.WAKE_DELAYS_MS.forEach { add(now + it, t) }
            }
            AvasPlan.Trigger.DRIVE -> {
                add(now, t)
                add(now + AvasPlan.CONFIRM_MS, t)
            }
            // Что значит перемена, неизвестно (возможно, просто «едем медленно»): не чаще раза в минуту.
            AvasPlan.Trigger.STATUS -> {
                if (now - lastStatusAt < AvasPlan.STORM_GAP_MS) return false
                lastStatusAt = now
                add(now + AvasPlan.DEBOUNCE_MS, t)
            }
            AvasPlan.Trigger.VENDOR -> {
                while (resets.isNotEmpty() && now - resets.first() > AvasPlan.STORM_WINDOW_MS) resets.removeFirst()
                if (resets.isEmpty() || now - resets.last() > AvasPlan.SAME_RESET_MS) resets.addLast(now)
                if (storm) {
                    // Один ответ в минуту: ожидающий уже есть — не плодим.
                    if (due.values.none { it == t }) add(maxOf(now + AvasPlan.DEBOUNCE_MS, lastTryAt + AvasPlan.STORM_GAP_MS), t)
                } else {
                    add(now + AvasPlan.DEBOUNCE_MS, t)
                    add(now + AvasPlan.CONFIRM_MS, AvasPlan.Trigger.RETRY)
                }
            }
            // Только что применили руками: старое расписание не нужно.
            AvasPlan.Trigger.MANUAL -> {
                due.clear()
                resets.clear()
                fails = 0
                lastTryAt = now
                lastOkAt = now
                add(now + AvasPlan.CONFIRM_MS, t)
                add(now + AvasPlan.WAKE_DELAYS_MS.last(), t)
            }
            // Не сразу: после отказа дашборд ещё возвращает тумблер на место.
            AvasPlan.Trigger.RETRY -> add(now + AvasPlan.MIN_GAP_MS, t)
            AvasPlan.Trigger.PERIOD, AvasPlan.Trigger.TICK -> Unit
        }
        return true
    }

    /** Ближайший повтор; null — ждать события. [driving] == false (передача P) — без страховки: AVAS молчит. */
    fun nextAt(driving: Boolean?, observed: Boolean): Long? {
        val period = if (driving == false || lastOkAt <= 0L) null
        else lastOkAt + if (observed) AvasPlan.PERIOD_MS else AvasPlan.BLIND_PERIOD_MS
        val first = due.firstEntry()?.key
        val at = if (first == null) period else if (period == null) first else minOf(first, period)
        return at?.let { maxOf(it, lastTryAt + AvasPlan.MIN_GAP_MS) }
    }

    /** Забрать всё, чему пришёл срок: несколько поводов — один повтор. Причина — самая важная из них. */
    fun take(now: Long): AvasPlan.Trigger {
        val ready = due.headMap(now + AvasPlan.DEBOUNCE_MS, true)
        val t = ready.values.minByOrNull { ORDER.indexOf(it) } ?: AvasPlan.Trigger.PERIOD
        ready.clear()
        lastTryAt = now
        return t
    }

    fun result(ok: Boolean, skip: Boolean, now: Long) {
        lastTryAt = now
        if (ok) {
            fails = 0
            lastOkAt = now
        } else {
            fails++
            add(now + AvasPlan.retryDelayMs(fails, skip), AvasPlan.Trigger.RETRY)
        }
    }

    private companion object {
        val ORDER = listOf(
            AvasPlan.Trigger.VENDOR, AvasPlan.Trigger.STATUS, AvasPlan.Trigger.MANUAL, AvasPlan.Trigger.DRIVE,
            AvasPlan.Trigger.WAKE, AvasPlan.Trigger.START, AvasPlan.Trigger.RETRY
        )
    }
}

/**
 * Обратная связь машины: что усилитель и машина сами говорят об AVAS. Номера у прошивок разные, поэтому только по
 * имени из её таблицы (`compat-names.txt`). Смысл значений не проверен: важен сам факт перемены. Только чтение.
 */
class AvasStatus {
    @Volatile private var ids: Map<String, String> = emptyMap()
    private val last = java.util.TreeMap<String, String>()

    /** Имена прошивки `ID → имя` → номера, которые добавить в поток. */
    fun use(names: Map<String, String>): List<String> {
        val found = names.entries.filter { it.value in NAMES }.associate { it.key.lowercase() to it.value }
        ids = found
        synchronized(last) { last.clear() }
        return found.keys.sorted()
    }

    /** Строка потока `… 0xID=значение …` → «ИМЯ было→стало», если что-то сменилось; первое значение — не перемена. */
    fun feed(line: String): String? {
        val want = ids
        if (want.isEmpty()) return null
        var changed: String? = null
        for ((id, name) in want) {
            val i = line.indexOf(" $id=")
            if (i < 0) continue
            val from = i + id.length + 2
            val v = line.substring(from, line.indexOf(' ', from).let { if (it < 0) line.length else it })
            if (v == "ERR" || v.isEmpty()) continue
            val old = synchronized(last) { last.put(name, v) }
            if (old != null && old != v) changed = listOfNotNull(changed, "$name=$old-$v").joinToString(",")
        }
        return changed
    }

    /** Последние значения для журнала; пусто — машина их не отдаёт. */
    fun describe(): String = synchronized(last) { last.entries.joinToString(" ") { "${it.key}=${it.value}" } }

    companion object {
        val NAMES = setOf("LSPM_LOWSPEEDWARNSTATE", "EPA_PED_ALARM_STATUS", "IVI_LOWSPEEDWARN")
    }
}
